package com.aurora.agent.safety

import android.content.Context
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.service.TermuxRunner
import com.aurora.agent.tools.Gate
import com.aurora.agent.tools.GateDecision
import com.aurora.agent.tools.ToolError
import com.aurora.agent.tools.prop
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Makes terminal commands safe to hand to a model without taking away what they can do:
 *  1. [CommandGuard] reads the command (and the script it runs). Some things never run; some always ask.
 *  2. Before a command that changes files, the places it may change are saved as a checkpoint
 *     (in Termux, see [CheckpointScripts]). After it, an unchanged checkpoint is dropped.
 *  3. The tool result carries the checkpoint's id as its undo id, so the Undo card, "Revert to here"
 *     and the checkpoint tool all restore the same state.
 * If a checkpoint can't be made the command does not run, unless the user approves running it
 * without one.
 */
class ExecSafety(context: Context) {
    private val app = context.applicationContext

    /** [acknowledge]: the AUR-A codes the AI says it has read and still wants to go ahead with; [reason] is its why. */
    class Opts(val backup: List<String>, val acknowledge: List<String>, val reason: String, val allowUnrevertible: Boolean)

    class Prepared(val assessment: Assessment, val checkpointId: String?, val note: String)

    class Finished(val undoId: String?, val note: String)

    fun opts(a: JSONObject): Opts {
        val arr = a.optJSONArray("backup_paths")
        val list = if (arr == null) emptyList() else List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
        val ack = a.optJSONArray("acknowledge")
        val codes = if (ack == null) emptyList() else List(ack.length()) { ack.optString(it).trim().uppercase() }.filter { it.isNotBlank() }
        return Opts(list, codes, a.optString("reason").trim(), a.optBoolean("allow_unrevertible", false))
    }

    private fun env(cwd: String?) = GuardEnv(TermuxRunner.HOME, cwd ?: TermuxRunner.HOME)

    fun assess(command: String, cwd: String?, o: Opts): Assessment = CommandGuard.assess(command, env(cwd), o.backup)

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
        if (!checkpoints) {
            out += DiffLine(DiffLine.Kind.GAP, if (hasUndo) "Undo uses the command the AI supplied (best effort); Aurora cannot snapshot the system." else "No automatic undo. This command may have permanent effects.")
        } else if (a.mutating && a.roots.isNotEmpty()) {
            out += DiffLine(DiffLine.Kind.GAP, "Saved first, so Undo can restore: " + a.roots.take(5).joinToString(", ") + if (a.roots.size > 5) ", …" else "")
        } else if (!a.mutating) {
            out += DiffLine(DiffLine.Kind.GAP, "Only reads: nothing to undo.")
        }
        if (checkpoints && a.opaque) out += DiffLine(DiffLine.Kind.GAP, "Runs a program: files it changes outside the saved places can't be restored.")
        return out
    }

    /**
     * Checks the command again (blocked ones never run), reads the script it runs, and saves a checkpoint.
     * Throws [ToolError] with what to do next when it must not run.
     */
    suspend fun prepare(command: String, cwd: String?, o: Opts): Prepared {
        var a = assess(command, cwd, o)
        if (a.blocked) throw ToolError("Blocked, ${a.reasonText()}. Aurora never runs this, in any mode. Do not retry or work around it; tell the user if it matters.")
        a.lines().filter { it.first in a.askCodes && it.first !in o.acknowledge }.takeIf { it.isNotEmpty() }?.let { throw ToolError(notice(it)) }

        // The script a command runs can do more than the command line shows: read it too.
        val extra = ArrayList(o.backup)
        for (script in a.scripts.take(3)) {
            val r = TermuxRunner.run(app, CheckpointScripts.readHead(script), null, 20)
            if (r.error != null) throw ToolError(r.error)
            if (r.exitCode != 0 || r.stdout.isBlank()) continue
            val sa = CommandGuard.assessScript(r.stdout, GuardEnv(TermuxRunner.HOME, script.substringBeforeLast('/', TermuxRunner.HOME)))
            val name = script.substringAfterLast('/')
            if (sa.verdict == Verdict.BLOCK) throw ToolError("Blocked, the script $name: ${sa.reasonText()}. Aurora never runs this, in any mode. Do not retry or work around it.")
            sa.lines().filter { it.first in sa.askCodes && it.first !in o.acknowledge }.takeIf { it.isNotEmpty() }?.let { throw ToolError(notice(it, "The script $name")) }
            extra += sa.roots
        }
        if (extra.size > o.backup.size) a = CommandGuard.assess(command, env(cwd), extra)
        if (a.blocked) throw ToolError("Blocked, ${a.reasonText()}.")
        a.lines().filter { it.first in a.askCodes && it.first !in o.acknowledge }.takeIf { it.isNotEmpty() }?.let { throw ToolError(notice(it)) }

        if (!a.mutating || a.roots.isEmpty()) {
            return Prepared(a, null, if (a.mutating) "No known files to checkpoint." else "")
        }
        val id = CheckpointScripts.newId()
        val r = TermuxRunner.run(app, CheckpointScripts.snapshot(id, a.roots, cwd, command), null, 240)
        r.error?.let { throw ToolError(it) }
        val reply = CheckpointScripts.parse(r.stdout)
        if (reply.ok) return Prepared(a, id, "Checkpoint saved before running (${a.roots.size} place${if (a.roots.size == 1) "" else "s"}).")
        val why = reply.tooBig?.let { "too large to save: $it" } ?: reply.error ?: "the checkpoint script gave no answer"
        if (o.allowUnrevertible) return Prepared(a, null, "WARNING: no checkpoint ($why). This change cannot be undone.")
        throw ToolError(
            "NOTICE AUR-E201: no checkpoint could be made ($why), so this change could not be undone. Not run. " +
                "Narrow the command to a smaller folder or file. If it must run, tell the user plainly that it can't be undone, then call the tool again " +
                "with allow_unrevertible=true and reason=\"<why>\". The user will be asked to approve it explicitly.",
        )
    }

    /** After the command: seals the checkpoint. The id is the undo id, or null if nothing changed. */
    suspend fun finish(p: Prepared): Finished = finishId(p.checkpointId, p.note)

    /** Same as [finish], from the saved id and note (a background job finishing after Aurora was restarted). */
    suspend fun finishId(checkpointId: String?, note: String): Finished {
        val id = checkpointId ?: return Finished(null, note)
        val r = withContext(NonCancellable) { TermuxRunner.run(app, CheckpointScripts.seal(id), null, 180) }
        val reply = CheckpointScripts.parse(r.stdout)
        return when {
            reply.unchanged -> Finished(null, "No files in the saved places changed.")
            reply.changedRoots.isNotEmpty() -> Finished(id, "Changed: " + reply.changedRoots.take(4).joinToString(", ") + ". Undo restores them.")
            else -> Finished(id, "Checkpoint kept; Undo restores the saved places.")
        }
    }

    /** Puts a checkpoint's places back. Refuses to overwrite later changes unless [force]. */
    suspend fun revert(id: String, force: Boolean): String {
        if (!CheckpointScripts.validId(id)) throw ToolError("\"$id\" is not a checkpoint id.")
        val r = withContext(NonCancellable) { TermuxRunner.run(app, CheckpointScripts.revert(id, force), null, 600) }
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
        val r = TermuxRunner.run(app, CheckpointScripts.list(), null, 60)
        r.error?.let { throw ToolError(it) }
        return CheckpointScripts.parseList(r.stdout)
    }

    /** Saves [paths] on request (before a risky multi-step job). Returns the id and a message. */
    suspend fun manual(paths: List<String>, label: String, cwd: String?): Pair<String, String> {
        val a = CommandGuard.assess("true", env(cwd), paths)
        if (a.roots.isEmpty()) throw ToolError("None of those paths can be saved." + if (a.uncovered.isNotEmpty()) " Not coverable: ${a.uncovered.joinToString(", ")}." else "")
        val id = CheckpointScripts.newId()
        val r = TermuxRunner.run(app, CheckpointScripts.snapshot(id, a.roots, cwd, "manual: $label"), null, 240)
        r.error?.let { throw ToolError(it) }
        val reply = CheckpointScripts.parse(r.stdout)
        if (!reply.ok) throw ToolError("Could not save: " + (reply.tooBig?.let { "too large ($it)" } ?: reply.error ?: "no answer"))
        return id to "Saved ${a.roots.size} place${if (a.roots.size == 1) "" else "s"} as $id: ${a.roots.take(4).joinToString(", ")}"
    }

    companion object {
        /** Extra arguments of run_command: what the checkpoint should also save, and how to go ahead with a risky command. */
        fun extraProps(): Array<Pair<String, JSONObject>> = arrayOf(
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
    }
}
