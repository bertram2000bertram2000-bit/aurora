package com.aurora.agent.safety

import android.content.Context
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.service.TermuxResult
import com.aurora.agent.service.TermuxRunner
import com.aurora.agent.tools.Gate
import com.aurora.agent.tools.GateDecision
import com.aurora.agent.tools.ToolError
import com.aurora.agent.tools.prop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** How a script reaches Termux. A seam, so the checkpoint logic can be tested against a real shell on a computer. */
interface ScriptRunner {
    suspend fun run(context: Context, script: String, workdir: String?, timeoutSec: Int): TermuxResult
}

object TermuxScriptRunner : ScriptRunner {
    override suspend fun run(context: Context, script: String, workdir: String?, timeoutSec: Int): TermuxResult =
        TermuxRunner.run(context, script, workdir, timeoutSec)
}

/**
 * Makes terminal commands safe to hand to a model without taking away what they can do:
 *  1. [CommandGuard] reads the command (and the script it runs). Some things never run; some always ask.
 *  2. Before a command that changes files, the places it may change are saved as a checkpoint
 *     (in Termux, see [CheckpointScripts]). After it, an unchanged checkpoint is dropped.
 *  3. The tool result carries the checkpoint's id as its undo id, so the Undo card, "Revert to here"
 *     and the checkpoint tool all restore the same state.
 * If a checkpoint can't be made the command does not run, unless the user approves running it
 * without one.
 *
 * read_only: the AI may say a command only reads, so that a big folder is not copied first. The decision is per command; read-only work never walks or snapshots the workspace.
 */
class ExecSafety(
    context: Context,
    /** Retained for durable-job and caller compatibility; no chat-wide read-only penalty. */
    private val chatId: String = "",
    private val runner: ScriptRunner = TermuxScriptRunner,
) {
    private val app = context.applicationContext

    /** [acknowledge]: the AUR-A codes the AI says it has read and still wants to go ahead with; [reason] is its why. */
    class Opts(
        val backup: List<String>,
        val acknowledge: List<String>,
        val reason: String,
        val allowUnrevertible: Boolean,
        /** The AI says the command only reads. Aurora checks that (see [Kind]) before relying on it. */
        val readOnly: Boolean = false,
    )

    /**
     * [readOnly]: the command's read_only claim is being checked after the run, so [finish] must look for changes.
     * [watching]: no copy was made, because the folder is big; changes can be found afterwards but not undone.
     */
    class Prepared(
        val assessment: Assessment,
        val checkpointId: String?,
        val note: String,
        val readOnly: Boolean = false,
        val watching: Boolean = false,
    )

    /** [violation]: a command run as read_only changed files. */
    class Finished(val undoId: String?, val note: String, val violation: Boolean = false)

    fun opts(a: JSONObject): Opts {
        val arr = a.optJSONArray("backup_paths")
        val list = if (arr == null) emptyList() else List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
        val ack = a.optJSONArray("acknowledge")
        val codes = if (ack == null) emptyList() else List(ack.length()) { ack.optString(it).trim().uppercase() }.filter { it.isNotBlank() }
        return Opts(list, codes, a.optString("reason").trim(), a.optBoolean("allow_unrevertible", false), a.optBoolean("read_only", false))
    }

    /** Reading a command is cheap, but gate, preview and prepare all do it for the same command: only the first one pays. */
    fun assess(command: String, cwd: String?, o: Opts): Assessment = memoAssess(command, cwd, o.backup)

    /** The same for Android's shell (run_system_command), where ending a process by PID can hit any app. */
    fun assessSystem(command: String, cwd: String?, o: Opts): Assessment = memoAssess(command, cwd, o.backup, android = true)

    /** Explicit writes still get Undo. An opaque read-only claim skips checkpoint IO, not risk checks. */
    private enum class Kind { NORMAL, READS, CONTRADICTED, CLAIMED }

    private fun kindOf(a: Assessment, o: Opts): Kind = when {
        !a.mutating -> Kind.READS
        !o.readOnly -> Kind.NORMAL
        a.writer -> Kind.CONTRADICTED
        else -> Kind.CLAIMED
    }

    private fun env(cwd: String?) = GuardEnv(TermuxRunner.HOME, cwd ?: TermuxRunner.HOME)

    /**
     * The permission decision for a command, or null to let the permission mode decide.
     *  - Forbidden (AUR-B): blocked, with the code.
     *  - Risky (AUR-A) and not yet acknowledged: no prompt; [prepare] refuses with a coded notice, so the AI
     *    must say it really wants this. A prompt would only ask the user about something that then doesn't run.
     *  - Risky and acknowledged: always asks the user, even in Full auto, showing the codes and the AI's reason.
     */
    fun gate(command: String, cwd: String?, o: Opts, mode: PermissionMode): GateDecision? {
        if (mode == PermissionMode.READ_ONLY) return null
        val a = assess(command, cwd, o)
        return when {
            a.verdict == Verdict.BLOCK -> GateDecision(Gate.BLOCK, a.reasonText() + ". Aurora never runs this, in any mode")
            a.askCodes.any { it !in o.acknowledge } -> GateDecision(Gate.ALLOW)
            a.askCodes.isNotEmpty() || o.acknowledge.isNotEmpty() || o.allowUnrevertible -> GateDecision(Gate.ASK)
            // Auto-edit: an ordinary command the guard finds no risk in runs without asking. It is checkpointed first,
            // so Undo and "revert" still work.
            mode == PermissionMode.AUTO_EDIT && a.verdict == Verdict.ALLOW -> GateDecision(Gate.ALLOW)
            else -> null
        }
    }

    /** The AUR-A codes of [a] that need an acknowledgement. AUR-A119 (cannot be restored) is moot when the AI supplied its own undo. */
    fun codesToAsk(a: Assessment, hasUndo: Boolean): List<String> =
        a.askCodes.filter { !(hasUndo && it == "AUR-A119") }

    /** Unacknowledged risky findings of [a], as (code, text) pairs. */
    fun pending(a: Assessment, o: Opts, hasUndo: Boolean = false): List<Pair<String, String>> {
        val ask = codesToAsk(a, hasUndo)
        return a.lines().filter { it.first in ask && it.first !in o.acknowledge }
    }

    /**
     * The same decision for Android shell commands (run_system_command). Those run through Shizuku, outside Termux, so
     * there is no file checkpoint: only the guard applies. Null means the caller's own rules decide.
     */
    fun gateSystem(command: String, cwd: String?, o: Opts, hasUndo: Boolean, mode: PermissionMode): GateDecision? {
        if (mode == PermissionMode.READ_ONLY) return null
        val a = assessSystem(command, cwd, o)
        val codes = codesToAsk(a, hasUndo)
        return when {
            a.verdict == Verdict.BLOCK -> GateDecision(Gate.BLOCK, a.reasonText() + ". Aurora never runs this, in any mode")
            codes.any { it !in o.acknowledge } -> GateDecision(Gate.ALLOW)
            codes.isNotEmpty() || o.acknowledge.isNotEmpty() -> GateDecision(Gate.ASK)
            // Auto-edit: commands that only read (dumpsys, pm list, getprop…) need no approval. Changes still ask.
            mode == PermissionMode.AUTO_EDIT && a.verdict == Verdict.ALLOW && !a.mutating -> GateDecision(Gate.ALLOW)
            else -> null
        }
    }

    /** Throws the coded refusal when an Android shell command is forbidden or still unacknowledged. */
    fun checkSystem(command: String, cwd: String?, o: Opts, hasUndo: Boolean) {
        val a = assessSystem(command, cwd, o)
        if (a.blocked) throw ToolError("Blocked, ${a.reasonText()}. Aurora never runs this, in any mode. Do not retry or work around it; tell the user if it matters.")
        pending(a, o, hasUndo).takeIf { it.isNotEmpty() }?.let { throw ToolError(notice(it)) }
    }

    /** [precheck] for Android's shell: the refusal message, or null when the command may go ahead. */
    fun precheckSystem(command: String, cwd: String?, o: Opts, hasUndo: Boolean): String? = try {
        checkSystem(command, cwd, o, hasUndo)
        null
    } catch (e: ToolError) {
        e.message
    }

    /** The message the AI gets when it asks for something risky without having acknowledged it. */
    fun notice(findings: List<Pair<String, String>>, what: String = "This command"): String = buildString {
        findings.forEach { (code, text) ->
            append("NOTICE ").append(code).append(": ").append(what).append(' ').append(text).append(".\n")
            HINTS[code]?.let { append("  Safer way: ").append(it).append('\n') }
        }
        append("Not run. This is a risky action, not a forbidden one. If you really need it: tell the user what it does and why, ")
        append("then call the tool again with acknowledge=[").append(findings.joinToString(", ") { "\"${it.first}\"" })
        append("] and reason=\"<why this is needed>\". The user will then be asked to approve it explicitly, even in Full auto. ")
        append("If there is a safer way to reach the goal, prefer it.")
    }

    /** Lines for the approval card. */
    fun previewLines(command: String, cwd: String?, o: Opts, checkpoints: Boolean = true, hasUndo: Boolean = false): List<DiffLine> {
        // checkpoints=false is run_system_command: Android's shell.
        val a = if (checkpoints) assess(command, cwd, o) else assessSystem(command, cwd, o)
        val out = ArrayList<DiffLine>()
        // Written by Aurora from the command itself, not by the AI, so it can't be talked around.
        val risky = a.askCodes.isNotEmpty() || o.acknowledge.isNotEmpty() || o.allowUnrevertible
        val what = runCatching { CommandGuard.explain(command, env(cwd)) }.getOrDefault(emptyList())
        if (what.isNotEmpty() && (risky || a.mutating)) {
            out += DiffLine(DiffLine.Kind.GAP, "What it does:")
            what.take(12).forEach { out += DiffLine(DiffLine.Kind.GAP, "  • $it") }
            if (what.size > 12) out += DiffLine(DiffLine.Kind.GAP, "  • …and ${what.size - 12} more steps")
        }
        val shown = codesToAsk(a, hasUndo)
        if (shown.isNotEmpty()) out += DiffLine(DiffLine.Kind.GAP, "Risky, and approved by you every time: " + a.lines().filter { it.first in shown }.joinToString("; ") { it.first + " " + it.second })
        if (o.acknowledge.isNotEmpty() || o.allowUnrevertible) {
            out += DiffLine(DiffLine.Kind.GAP, "The AI acknowledged " + (o.acknowledge.ifEmpty { listOf("AUR-E201") }).joinToString(", ") +
                " and says: " + o.reason.ifBlank { "(no reason given)" })
        }
        if (o.allowUnrevertible) out += DiffLine(DiffLine.Kind.GAP, "Runs WITHOUT a checkpoint: this change cannot be undone.")
        val kind = if (checkpoints) kindOf(a, o) else Kind.NORMAL
        if (!checkpoints) {
            out += DiffLine(DiffLine.Kind.GAP, if (hasUndo) "Undo uses the command the AI supplied (best effort); Aurora cannot snapshot the system." else "No automatic undo. This command may have permanent effects.")
        } else if (!a.mutating) {
            out += DiffLine(DiffLine.Kind.GAP, "Only reads: nothing to undo.")
        } else if (kind == Kind.CONTRADICTED) {
            out += DiffLine(DiffLine.Kind.GAP, "The AI says this only reads, but the command writes files, so that is ignored. Saved first, so Undo can restore: " + placesText(a.roots))
        } else if (kind == Kind.CLAIMED) {
            out += DiffLine(DiffLine.Kind.GAP, "Read-only command: no checkpoint or workspace scan. This declaration is not a filesystem sandbox.")
        } else if (a.roots.isNotEmpty()) {
            out += DiffLine(DiffLine.Kind.GAP, "Saved first, so Undo can restore: " + placesText(a.roots))
        }
        if (checkpoints && a.opaque && kind != Kind.CLAIMED) out += DiffLine(DiffLine.Kind.GAP, "Runs a program: files it changes outside the saved places can't be restored.")
        return out
    }

    private fun placesText(roots: List<String>): String = roots.take(5).joinToString(", ").ifBlank { "nothing named" } + if (roots.size > 5) ", …" else ""

    /** Runs CPU work on a background thread: the chat's tool calls start on the main thread, and a big script takes a moment to read. */
    private suspend fun <T> cpu(block: () -> T): T = withContext(Dispatchers.Default) { block() }

    /**
     * Checks the command again (blocked ones never run), reads the script it runs, and saves a checkpoint.
     * Throws [ToolError] with what to do next when it must not run.
     */
    /** The command and the scripts it runs, read and checked: what [precheck] and [prepare] share. */
    private class Checked(val a: Assessment, val scriptRoots: List<String>, val scriptWrites: Boolean)

    /**
     * Reads the command and up to three scripts it runs, and throws the coded refusal when anything in them is forbidden
     * or risky and not acknowledged. The notice names what set each finding off (see Assessment.evidence).
     */
    /** The last few passed checks, so [prepare] right after [precheck] doesn't read the same scripts again. */
    private val passed = object : LinkedHashMap<String, Pair<Long, Checked>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Checked>>?): Boolean = size > 8
    }

    private suspend fun check(command: String, cwd: String?, o: Opts): Checked {
        val key = listOf(cwd.orEmpty(), command, o.acknowledge.joinToString(","), o.backup.joinToString("\u0001"), o.readOnly.toString()).joinToString("\u0000")
        synchronized(passed) { passed[key] }?.let { (at, c) -> if (System.currentTimeMillis() - at < 20_000) return c }
        val c = checkNow(command, cwd, o)
        synchronized(passed) { passed[key] = System.currentTimeMillis() to c }
        return c
    }

    private suspend fun checkNow(command: String, cwd: String?, o: Opts): Checked {
        val a = cpu { assess(command, cwd, o) }
        if (a.blocked) throw ToolError("Blocked, ${a.reasonText()}. Aurora never runs this, in any mode. Do not retry or work around it; tell the user if it matters.")
        a.lines().filter { it.first in a.askCodes && it.first !in o.acknowledge }.takeIf { it.isNotEmpty() }?.let { throw ToolError(notice(it)) }

        // The script a command runs can do more than the command line shows: read it too.
        val roots = ArrayList<String>()
        var scriptWrites = false
        val scripts = a.scripts.take(3)
        // All scripts in one Termux call: every call is a round trip.
        val heads: List<String> = if (scripts.isEmpty()) emptyList() else {
            val r = runner.run(app, CheckpointScripts.readHeads(scripts), null, 20)
            if (r.error != null) throw ToolError(r.error)
            CheckpointScripts.parseHeads(r.stdout, scripts.size)
        }
        for ((i, script) in scripts.withIndex()) {
            val text = heads[i]
            if (text.isBlank()) continue
            val sa = cpu { CommandGuard.assessScript(text, GuardEnv(TermuxRunner.HOME, script.substringBeforeLast('/', TermuxRunner.HOME)), script, a.scriptRunners[script]) }
            val name = script.substringAfterLast('/')
            if (sa.verdict == Verdict.BLOCK) throw ToolError("Blocked, the script $name: ${sa.reasonText()}. Aurora never runs this, in any mode. Do not retry or work around it.")
            sa.lines().filter { it.first in sa.askCodes && it.first !in o.acknowledge }.takeIf { it.isNotEmpty() }?.let { throw ToolError(notice(it, "The script $name")) }
            if (!o.readOnly || sa.writer) roots += sa.roots
            scriptWrites = scriptWrites || sa.writer
        }
        return Checked(a, roots, scriptWrites)
    }

    /**
     * The safety check on its own, before anything else happens to the call: before the approval card (so you are never
     * asked to approve something the guard then refuses) and before a call goes to the background (so a refusal comes
     * back at once as the call's result, not later as a failed job). Null when the command may go ahead.
     */
    suspend fun precheck(command: String, cwd: String?, o: Opts): String? = try {
        check(command, cwd, o)
        null
    } catch (e: ToolError) {
        e.message
    }

    suspend fun prepare(command: String, cwd: String?, o: Opts): Prepared {
        val checked = check(command, cwd, o)
        var a = checked.a
        val extra = ArrayList(o.backup)
        extra += checked.scriptRoots
        val scriptWrites = checked.scriptWrites
        if (extra.size > o.backup.size) a = cpu { memoAssess(command, cwd, extra) }
        if (a.blocked) throw ToolError("Blocked, ${a.reasonText()}.")
        a.lines().filter { it.first in a.askCodes && it.first !in o.acknowledge }.takeIf { it.isNotEmpty() }?.let { throw ToolError(notice(it)) }

        if (scriptWrites) a = a.copy(writer = true, mutating = true)
        val kind = kindOf(a, o)
        val advice = when (kind) {
            Kind.CONTRADICTED -> {
                "NOTE: read_only was ignored, because the command itself writes " + (a.explicitRoots.take(3).joinToString(", ").ifBlank { "files" }) +
                    ". It was saved first. Later commands are assessed independently."
            }
            else -> ""
        }
        if (kind == Kind.CLAIMED) return Prepared(a, null,
            "Read-only: checkpoint and workspace scan skipped.")
        val roots = if (kind == Kind.READS) emptyList() else a.roots
        if (!a.mutating || roots.isEmpty()) {
            return Prepared(a, null, join(if (a.mutating) "No known files to checkpoint." else "", advice))
        }

        val id = CheckpointScripts.newId()
        val reply = snapshot(id, roots, cwd, command, CheckpointScripts.Mode.FULL)
        if (reply.ok) return Prepared(a, id, advice)
        val why = reply.tooBig?.let { "too large to save: $it" } ?: reply.error ?: "the checkpoint script gave no answer"
        if (o.allowUnrevertible) return Prepared(a, null, join("WARNING: no checkpoint ($why). This change cannot be undone.", advice))
        throw ToolError(
            "NOTICE AUR-E201: no checkpoint could be made ($why), so this change could not be undone. Not run. " +
                "Narrow the command to a smaller folder or file. If it must run, tell the user plainly that it can't be undone, then call the tool again " +
                "with allow_unrevertible=true and reason=\"<why>\". The user will be asked to approve it explicitly.",
        )
    }

    private suspend fun snapshot(id: String, roots: List<String>, cwd: String?, command: String, mode: CheckpointScripts.Mode): CheckpointScripts.Reply {
        val r = HEAVY.withPermit { runner.run(app, CheckpointScripts.snapshot(id, roots, cwd, command, mode = mode), null, 240) }
        r.error?.let { throw ToolError(it) }
        return CheckpointScripts.parse(r.stdout)
    }

    private fun join(vararg parts: String): String = parts.filter { it.isNotBlank() }.joinToString(" ")

    /** After the command: seals the checkpoint. The id is the undo id, or null if nothing changed. */
    suspend fun finish(p: Prepared): Finished = finishId(p.checkpointId, p.note, p.readOnly)

    /**
     * Same as [finish], from the saved id and note (a background job finishing after Aurora was restarted).
     * [readOnly]: the command was run on a read_only claim, for a legacy 1.12.4 job: report changes without penalizing later commands.
     */
    suspend fun finishId(checkpointId: String?, note: String, readOnly: Boolean = false): Finished {
        val id = checkpointId ?: return Finished(null, note)
        val r = withContext(NonCancellable) { HEAVY.withPermit { runner.run(app, CheckpointScripts.seal(id), null, 180) } }
        val reply = CheckpointScripts.parse(r.stdout)
        fun say(s: String) = join(s, note)
        return when {
            reply.unchanged -> Finished(null, say(if (readOnly) "Checked after the run: no file changed." else "No files in the saved places changed."))
            reply.violation -> {
                Finished(null, say(violation(reply, restorable = false)), violation = true)
            }
            reply.unverified -> Finished(null, say("Could not check afterwards: the folder is too large to scan in time, so read_only was not verified."))
            reply.changedRoots.isNotEmpty() && readOnly -> {
                Finished(id, say(violation(reply, restorable = true)), violation = true)
            }
            reply.changedRoots.isNotEmpty() -> Finished(id, say("Changed: " + reply.changedRoots.take(4).joinToString(", ") + ". Undo restores them."))
            reply.lines.isEmpty() && readOnly -> Finished(null, say("Could not check afterwards: Termux did not answer, so read_only was not verified."))
            else -> Finished(id, say("Checkpoint kept; Undo restores the saved places."))
        }
    }

    private fun violation(reply: CheckpointScripts.Reply, restorable: Boolean): String {
        val names = if (restorable) reply.changedRoots else reply.touched
        val count = if (restorable) reply.changedRoots.size else reply.touchedCount
        val shown = names.take(4)
        return "WARNING: this command was run with read_only=true but it changed files: " + shown.joinToString(", ") +
            (if (count > shown.size) " (and ${count - shown.size} more)" else "") + ". " +
            (if (restorable) "The folder was saved first, so Undo restores it. " else "Its folder is too large to save first, so Aurora cannot undo this. ") +
            "Later commands are assessed independently."
    }

    /** Puts a checkpoint's places back. Refuses to overwrite later changes unless [force]. */
    suspend fun revert(id: String, force: Boolean): String {
        if (!CheckpointScripts.validId(id)) throw ToolError("\"$id\" is not a checkpoint id.")
        val r = withContext(NonCancellable) { runner.run(app, CheckpointScripts.revert(id, force), null, 600) }
        r.error?.let { throw ToolError(it) }
        val reply = CheckpointScripts.parse(r.stdout)
        return when {
            reply.missing -> throw ToolError("That checkpoint no longer exists (the oldest ones are removed to save space).")
            reply.already -> "Already restored."
            reply.later.isNotEmpty() -> throw ToolError(
                "Changed again after that command: ${reply.later.take(4).joinToString(", ")}. Restoring would overwrite those newer changes. " +
                    "Restore the newer checkpoints first, or restore this one with force.",
            )
            !reply.ok -> throw ToolError("Restore incomplete: " + reply.lines.joinToString("; ") { it.removePrefix("AURORA:") }.take(600))
            else -> buildString {
                append("Restored ${reply.restored.size} place${if (reply.restored.size == 1) "" else "s"}")
                append(if (reply.exact) " exactly as they were." else ". Some details (such as permissions) may differ: ${reply.diffs.take(3).joinToString(", ")}.")
                if (reply.kept.isNotEmpty()) append(" What was replaced is kept at: ${reply.kept.take(3).joinToString(", ")}.")
            }
        }
    }

    suspend fun list(): List<CheckpointScripts.Entry> {
        val r = runner.run(app, CheckpointScripts.list(), null, 60)
        r.error?.let { throw ToolError(it) }
        return CheckpointScripts.parseList(r.stdout)
    }

    /** Saves [paths] on request (before a risky multi-step job). Returns the id and a message. */
    suspend fun manual(paths: List<String>, label: String, cwd: String?): Pair<String, String> {
        val a = CommandGuard.assess("true", env(cwd), paths)
        if (a.roots.isEmpty()) throw ToolError("None of those paths can be saved." + if (a.uncovered.isNotEmpty()) " Not coverable: ${a.uncovered.joinToString(", ")}." else "")
        val id = CheckpointScripts.newId()
        val r = HEAVY.withPermit { runner.run(app, CheckpointScripts.snapshot(id, a.roots, cwd, "manual: $label"), null, 240) }
        r.error?.let { throw ToolError(it) }
        val reply = CheckpointScripts.parse(r.stdout)
        if (!reply.ok) throw ToolError("Could not save: " + (reply.tooBig?.let { "too large ($it)" } ?: reply.error ?: "no answer"))
        return id to "Saved ${a.roots.size} place${if (a.roots.size == 1) "" else "s"} as $id: ${a.roots.take(4).joinToString(", ")}"
    }

    companion object {
        /**
         * Saving and checking a folder walks or copies many files. Only one runs at a time: when the AI starts several
         * commands together, running all their scripts at once only makes the phone hot and the screen stutter.
         */
        private val HEAVY = Semaphore(1)

        private val memo = object : LinkedHashMap<String, Assessment>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Assessment>?): Boolean = size > 48
        }

        /** [CommandGuard.assess] for a command in Termux, remembered for the last few commands. */
        internal fun memoAssess(command: String, cwd: String?, extra: List<String>, android: Boolean = false): Assessment {
            val key = (if (android) "A" else "T") + (cwd ?: "\u0002") + "\u0000" + extra.joinToString("\u0001") + "\u0000" + command
            synchronized(memo) { memo[key] }?.let { return it }
            val a = CommandGuard.assess(command, GuardEnv(TermuxRunner.HOME, cwd ?: TermuxRunner.HOME, androidShell = android), extra)
            synchronized(memo) { memo[key] = a }
            return a
        }

        /** For tests. */
        internal fun resetCaches() { synchronized(memo) { memo.clear() } }

        /** What usually reaches the same goal without the risk, per notice code. Shown under the notice. */
        val HINTS = mapOf(
            "AUR-A101" to "if it only needs to read, use a GET (no request body); a request to this phone (localhost, 127.0.0.1) or the home network doesn't count",
            "AUR-A102" to "download the script to a file first, read it, then run the file",
            "AUR-A103" to "if the code only talks to a server on this phone or the home network, name that address (http://127.0.0.1:PORT) in the code",
            "AUR-A106" to "give the folder as a literal path, or set the variable in the same command or script (DIR=build; rm -rf \"\$DIR\"), or use \${DIR:?} so an empty variable stops the script",
            "AUR-A108" to "Termux has no sudo; Android system commands go through run_system_command",
            "AUR-A109" to "use run_in_background instead of nohup, setsid or &: the job can then be checked and stopped",
            "AUR-A112" to "end one process by its PID (kill 1234, kill \$!, kill \$(cat server.pid)) or by its script (pkill -f server.py)",
            "AUR-A113" to "use system_setting, which records the old value so it can be undone",
            "AUR-A119" to "list the places in backup_paths if they can be saved, or pass undo_command (run_system_command)",
        )

        /** read_only, backup_paths and the acknowledgement arguments of run_command. */
        fun extraProps(): Array<Pair<String, JSONObject>> = arrayOf(
            "read_only" to prop(
                "boolean",
                "Set true for commands that only read or analyze and print. Skips ALL checkpoint measurement, copying, " +
                    "and after-run workspace scans. Applies to this command only. Explicit writes in the command or inspected script " +
                    "still get a checkpoint. Not a filesystem sandbox: never set for writes, installs or deletes. " +
                    "Existing risk checks and approvals still apply.",
            ),
            "backup_paths" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put(
                "description",
                "Files or folders OUTSIDE the working folder that the command or script may change (absolute or ~ paths). " +
                    "Aurora saves them before the command runs, so the user can undo it. List everything a script writes to.",
            ),
            "acknowledge" to ackProp(),
            "reason" to prop("string", "With acknowledge or allow_unrevertible: why this is needed. The user sees it on the approval card."),
            "allow_unrevertible" to prop("boolean", "Only after notice AUR-E201 (no checkpoint could be made): run anyway, if the user approves, knowing it cannot be undone."),
        )

        fun ackProp(): JSONObject = JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put(
            "description",
            "Codes (AUR-A…) from a NOTICE that refused this action as risky. Pass them, with reason, only if you really need it; the user is then asked to approve.",
        )

        /** A recursive grep or a find that ran at least this long (ms) on shared storage is worth a hint. */
        const val SLOW_SEARCH_MS = 10_000L

        private val SPLIT_COMMANDS = Regex("""[;&|\n(){}]+""")
        private val WORDS = Regex("""\s+""")
        /** Words that only change how the next program runs (the program is what counts). */
        private val PASS_THROUGH = setOf("time", "command", "exec", "stdbuf", "env")
        private val FIND_ACTIONS = setOf("-exec", "-execdir", "-ok", "-okdir", "-delete", "-fprint", "-fprint0", "-fprintf", "-fls")

        /** The program of one command of a list or pipeline, with its words, after VAR=value, time, nice, timeout and the like. */
        private fun programWords(segment: String): List<String> {
            var w = segment.trim().split(WORDS).filter { it.isNotEmpty() }
            while (w.isNotEmpty()) {
                val first = w.first()
                w = when {
                    first.contains('=') && !first.startsWith("-") -> w.drop(1)
                    first in PASS_THROUGH -> w.drop(1)
                    first == "nice" -> w.drop(1).dropWhile { it.startsWith("-") || it.all(Char::isDigit) }
                    first == "timeout" -> w.drop(1).dropWhile { it.startsWith("-") }.drop(1)
                    else -> return w
                }
            }
            return w
        }

        private fun isRecursiveGrep(w: List<String>): Boolean {
            if (w.firstOrNull() !in setOf("grep", "egrep", "fgrep")) return false
            return w.drop(1).any { a ->
                a == "--recursive" || a == "--dereference-recursive" ||
                    (a.length > 1 && a[0] == '-' && a[1] != '-' && a.drop(1).all(Char::isLetter) && ('r' in a || 'R' in a))
            }
        }

        private fun isFileListing(w: List<String>): Boolean = w.firstOrNull() == "find" && w.none { it in FIND_ACTIONS }

        /**
         * After a slow recursive grep or a find (not a find that runs something or deletes): the same search with rg or fd runs in
         * parallel and follows the pacing Aurora chose. Advice only: the command is never rewritten, because rg skips hidden and
         * .gitignore'd files and grep does not, so a silent swap could change the answer. Null for anything else, or a fast run.
         */
        fun searchHint(command: String, ranMs: Long): String? {
            if (ranMs < SLOW_SEARCH_MS) return null
            val programs = command.split(SPLIT_COMMANDS).map(::programWords)
            val grep = programs.any(::isRecursiveGrep)
            val find = programs.any(::isFileListing)
            if (!grep && !find) return null
            val what = when { grep && find -> "grep -r and find"; grep -> "grep -r"; else -> "find" }
            val secs = String.format(java.util.Locale.US, "%.0f s", ranMs / 1000.0)
            return "[tip: that took $secs. $what read one file or entry at a time, which is slow on shared storage. rg (ripgrep) and fd do the same " +
                "search in parallel and follow AURORA_JOBS; on a 19,000-file folder on this phone rg took about 4-5 s where grep -r took 27 s, and " +
                "grep slows down when the phone is busy while rg barely does. rg skips hidden and .gitignore'd files unless you add --hidden --no-ignore. " +
                "Install once: pkg install -y ripgrep fd]"
        }

        /** Where the time went, when saving or checking the folder (not the command) was the slow part. Null when it was not. */
        fun timeHint(preparedMs: Long, ranMs: Long, sealedMs: Long, readOnly: Boolean): String? {
            val overhead = preparedMs + sealedMs
            if (overhead < 2_000 || overhead <= ranMs) return null
            fun secs(ms: Long) = String.format(java.util.Locale.US, "%.1f s", ms / 1000.0)
            return "[time: ${secs(preparedMs)} preparing (saving or measuring the working folder), the command ${secs(ranMs)}, ${secs(sealedMs)} checking afterwards. " +
                (if (readOnly) "Use a smaller cwd to make this faster.]" else "If the command only reads, pass read_only=true; or use a smaller cwd.]")
        }
    }
}
