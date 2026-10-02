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
import java.util.concurrent.ConcurrentHashMap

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
 * read_only: the AI may say a command only reads, so that a big folder is not copied first. That claim is checked, not
 * believed (see [Kind] and [ReadOnlyTrust]).
 */
class ExecSafety(
    context: Context,
    /** The chat these commands belong to; a chat whose read_only claim was wrong once is not believed again. */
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

    /**
     * What a read_only claim means for one command.
     *  - NORMAL: no claim.
     *  - READS: every part of the command is known to only read. Nothing to save, nothing to check.
     *  - CONTRADICTED: the command itself writes files (a redirect, rm, mv, sed -i, tar x…). The claim is false: ignored,
     *    the command is saved first like any other, and the chat loses the right to use read_only.
     *  - DISTRUSTED: an earlier claim in this chat was wrong. Ignored.
     *  - CHECKED: a program or script, whose effect the command line does not show. A small folder is saved first (so a
     *    wrong claim can be undone) and a big one is watched (so a wrong claim is noticed).
     */
    private enum class Kind { NORMAL, READS, CONTRADICTED, DISTRUSTED, CHECKED }

    private fun kindOf(a: Assessment, o: Opts): Kind = when {
        !o.readOnly -> Kind.NORMAL
        !a.mutating -> Kind.READS
        ReadOnlyTrust.distrusted(chatId) -> Kind.DISTRUSTED
        a.writer -> Kind.CONTRADICTED
        else -> Kind.CHECKED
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
        val a = assess(command, cwd, o)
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
        val a = assess(command, cwd, o)
        if (a.blocked) throw ToolError("Blocked, ${a.reasonText()}. Aurora never runs this, in any mode. Do not retry or work around it; tell the user if it matters.")
        pending(a, o, hasUndo).takeIf { it.isNotEmpty() }?.let { throw ToolError(notice(it)) }
    }

    /** The message the AI gets when it asks for something risky without having acknowledged it. */
    fun notice(findings: List<Pair<String, String>>, what: String = "This command"): String = buildString {
        findings.forEach { (code, text) -> append("NOTICE ").append(code).append(": ").append(what).append(' ').append(text).append(".\n") }
        append("Not run. This is a risky action, not a forbidden one. If you really need it: tell the user what it does and why, ")
        append("then call the tool again with acknowledge=[").append(findings.joinToString(", ") { "\"${it.first}\"" })
        append("] and reason=\"<why this is needed>\". The user will then be asked to approve it explicitly, even in Full auto. ")
        append("If there is a safer way to reach the goal, prefer it.")
    }

    /** Lines for the approval card. */
    fun previewLines(command: String, cwd: String?, o: Opts, checkpoints: Boolean = true, hasUndo: Boolean = false): List<DiffLine> {
        val a = assess(command, cwd, o)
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
        } else if (kind == Kind.CHECKED) {
            out += DiffLine(DiffLine.Kind.GAP, "The AI says this only reads. Aurora can't tell from the command, so it checks: a small folder is saved first, " +
                "and for a big one it looks afterwards for anything that changed (it can report that, not undo it). Checked: " + placesText(a.roots))
        } else if (a.roots.isNotEmpty()) {
            out += DiffLine(DiffLine.Kind.GAP, "Saved first, so Undo can restore: " + placesText(a.roots))
        }
        if (checkpoints && a.opaque && kind != Kind.CHECKED) out += DiffLine(DiffLine.Kind.GAP, "Runs a program: files it changes outside the saved places can't be restored.")
        return out
    }

    private fun placesText(roots: List<String>): String = roots.take(5).joinToString(", ").ifBlank { "nothing named" } + if (roots.size > 5) ", …" else ""

    /** Runs CPU work on a background thread: the chat's tool calls start on the main thread, and a big script takes a moment to read. */
    private suspend fun <T> cpu(block: () -> T): T = withContext(Dispatchers.Default) { block() }

    /**
     * Checks the command again (blocked ones never run), reads the script it runs, and saves a checkpoint.
     * Throws [ToolError] with what to do next when it must not run.
     */
    suspend fun prepare(command: String, cwd: String?, o: Opts): Prepared {
        var a = cpu { assess(command, cwd, o) }
        if (a.blocked) throw ToolError("Blocked, ${a.reasonText()}. Aurora never runs this, in any mode. Do not retry or work around it; tell the user if it matters.")
        a.lines().filter { it.first in a.askCodes && it.first !in o.acknowledge }.takeIf { it.isNotEmpty() }?.let { throw ToolError(notice(it)) }

        // The script a command runs can do more than the command line shows: read it too.
        val extra = ArrayList(o.backup)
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
            val sa = cpu { CommandGuard.assessScript(text, GuardEnv(TermuxRunner.HOME, script.substringBeforeLast('/', TermuxRunner.HOME))) }
            val name = script.substringAfterLast('/')
            if (sa.verdict == Verdict.BLOCK) throw ToolError("Blocked, the script $name: ${sa.reasonText()}. Aurora never runs this, in any mode. Do not retry or work around it.")
            sa.lines().filter { it.first in sa.askCodes && it.first !in o.acknowledge }.takeIf { it.isNotEmpty() }?.let { throw ToolError(notice(it, "The script $name")) }
            extra += sa.roots
        }
        if (extra.size > o.backup.size) a = cpu { memoAssess(command, cwd, extra) }
        if (a.blocked) throw ToolError("Blocked, ${a.reasonText()}.")
        a.lines().filter { it.first in a.askCodes && it.first !in o.acknowledge }.takeIf { it.isNotEmpty() }?.let { throw ToolError(notice(it)) }

        val kind = kindOf(a, o)
        val advice = when (kind) {
            Kind.CONTRADICTED -> {
                ReadOnlyTrust.strike(chatId)
                "NOTE: read_only was ignored, because the command itself writes " + (a.explicitRoots.take(3).joinToString(", ").ifBlank { "files" }) +
                    ". It was saved first like any other command. Do not pass read_only for commands that write; Aurora now ignores read_only in this chat."
            }
            Kind.DISTRUSTED -> "NOTE: read_only was ignored, because an earlier read_only command in this chat changed files. This command was saved first."
            else -> ""
        }
        val roots = if (kind == Kind.READS) emptyList() else a.roots
        if (!a.mutating || roots.isEmpty()) {
            return Prepared(a, null, join(if (a.mutating) "No known files to checkpoint." else "", advice))
        }
        if (kind == Kind.CHECKED) return check(a, roots, command, cwd, advice)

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

    /**
     * A program whose effect the command line does not show, run with read_only. A small folder is saved (a wrong claim can be
     * undone); a big one is only watched. A folder that cannot be saved for any other reason (no space) is watched too, rather
     * than refusing a command that says it only reads.
     */
    private suspend fun check(a: Assessment, roots: List<String>, command: String, cwd: String?, advice: String): Prepared {
        val id = CheckpointScripts.newId()
        var mode = if (knownBig(roots)) CheckpointScripts.Mode.WATCH else CheckpointScripts.Mode.AUTO
        var reply = snapshot(id, roots, cwd, command, mode)
        if (!reply.ok && !reply.watching && mode == CheckpointScripts.Mode.AUTO) {
            mode = CheckpointScripts.Mode.WATCH
            reply = snapshot(id, roots, cwd, command, mode)
        }
        if (reply.watching) {
            rememberBig(roots)
            return Prepared(a, id, advice, readOnly = true, watching = true)
        }
        if (reply.ok) return Prepared(a, id, advice, readOnly = true)
        throw ToolError("Could not prepare the command: " + (reply.error ?: "the checkpoint script gave no answer") + ". Nothing was run.")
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
     * [readOnly]: the command was run on a read_only claim, so a change is a wrong claim: it is reported, and the chat stops being believed.
     */
    suspend fun finishId(checkpointId: String?, note: String, readOnly: Boolean = false): Finished {
        val id = checkpointId ?: return Finished(null, note)
        val r = withContext(NonCancellable) { HEAVY.withPermit { runner.run(app, CheckpointScripts.seal(id), null, 180) } }
        val reply = CheckpointScripts.parse(r.stdout)
        fun say(s: String) = join(s, note)
        return when {
            reply.unchanged -> Finished(null, say(if (readOnly) "Checked after the run: no file changed." else "No files in the saved places changed."))
            reply.violation -> {
                ReadOnlyTrust.strike(chatId)
                Finished(null, say(violation(reply, restorable = false)), violation = true)
            }
            reply.unverified -> Finished(null, say("Could not check afterwards: the folder is too large to scan in time, so read_only was not verified."))
            reply.changedRoots.isNotEmpty() && readOnly -> {
                ReadOnlyTrust.strike(chatId)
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
            "Aurora now ignores read_only in this chat and saves before every command that may write."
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
         * Saving and checking a folder walks or copies many files. Two at a time is plenty: when the AI starts several
         * commands together, running all their scripts at once only makes the phone hot and the screen stutter.
         */
        private val HEAVY = Semaphore(2)

        private val memo = object : LinkedHashMap<String, Assessment>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Assessment>?): Boolean = size > 48
        }

        /** [CommandGuard.assess] for a command in Termux, remembered for the last few commands. */
        internal fun memoAssess(command: String, cwd: String?, extra: List<String>): Assessment {
            val key = (cwd ?: "\u0002") + "\u0000" + extra.joinToString("\u0001") + "\u0000" + command
            synchronized(memo) { memo[key] }?.let { return it }
            val a = CommandGuard.assess(command, GuardEnv(TermuxRunner.HOME, cwd ?: TermuxRunner.HOME), extra)
            synchronized(memo) { memo[key] = a }
            return a
        }

        /** Folders that were too big to save, for a while: the size check (cut off after 3 s) is not repeated for them. */
        private val bigRoots = ConcurrentHashMap<String, Long>()
        private const val BIG_FOR_MS = 10 * 60_000L

        private fun rootsKey(roots: List<String>) = roots.sorted().joinToString("\u0000")

        internal fun knownBig(roots: List<String>): Boolean {
            val key = rootsKey(roots)
            val until = bigRoots[key] ?: return false
            if (System.currentTimeMillis() > until) { bigRoots.remove(key); return false }
            return true
        }

        internal fun rememberBig(roots: List<String>) {
            if (bigRoots.size > 200) bigRoots.clear()
            bigRoots[rootsKey(roots)] = System.currentTimeMillis() + BIG_FOR_MS
        }

        /** For tests. */
        internal fun resetCaches() {
            synchronized(memo) { memo.clear() }
            bigRoots.clear()
        }

        /** read_only, backup_paths and the acknowledgement arguments of run_command. */
        fun extraProps(): Array<Pair<String, JSONObject>> = arrayOf(
            "read_only" to prop(
                "boolean",
                "Set true when the command only READS (grep, rg, cat, find, ls, strings, a script that analyzes and prints). Saving the " +
                    "working folder first is the slow part of running a program, so Aurora skips it and checks afterwards what changed. " +
                    "Aurora also reads the command: if it plainly writes (a > redirect into a file, rm, mv, cp, sed -i, tar x, curl -o…), " +
                    "read_only is ignored and the folder is saved first as usual. If a read_only command does change files you get a " +
                    "warning, files in a big folder cannot be restored, and read_only is ignored for the rest of the chat. " +
                    "Never set it for anything that writes, installs or deletes.",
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
