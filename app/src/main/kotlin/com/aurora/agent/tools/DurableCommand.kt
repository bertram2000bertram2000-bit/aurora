package com.aurora.agent.tools

import android.content.Context
import com.aurora.agent.model.ToolResult
import com.aurora.agent.safety.ExecSafety
import com.aurora.agent.service.TermuxJobs
import com.aurora.agent.service.TermuxResult
import com.aurora.agent.service.TermuxRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * A run_command started with run_in_background. It runs detached inside Termux (see [TermuxJobs]),
 * so closing Aurora does not stop it. While Aurora is open this class waits for it; if Aurora was
 * closed or killed meanwhile, [resume] picks the same job up again from its folder and returns the
 * same kind of result.
 */
class DurableCommand(private val app: Context, private val safety: ExecSafety) {

    private class Meta(
        val command: String,
        val timeout: Int,
        val checkpoint: String?,
        val note: String,
        val inHome: Boolean,
        /** The command was run on a read_only claim, so what changed while it ran is checked when it ends. */
        val readOnly: Boolean = false,
    ) {
        fun toJson(): String = JSONObject().put("command", command).put("timeout", timeout)
            .put("checkpoint", checkpoint ?: JSONObject.NULL).put("note", note).put("home", inHome).put("ro", readOnly).toString()

        companion object {
            fun parse(text: String): Meta {
                val o = runCatching { JSONObject(text.trim()) }.getOrNull() ?: return Meta("(unknown command)", 0, null, "", false)
                return Meta(
                    command = o.optString("command", "(unknown command)"),
                    timeout = o.optInt("timeout", 0),
                    checkpoint = if (o.isNull("checkpoint")) null else o.optString("checkpoint").ifBlank { null },
                    note = o.optString("note", ""),
                    inHome = o.optBoolean("home", false),
                    readOnly = o.optBoolean("ro", false),
                )
            }
        }
    }

    /**
     * Starts [command] detached and waits for it. [prepared] is the checkpoint made just before;
     * it is sealed when the job ends. Throws [ToolError] when the job could not be started.
     */
    suspend fun run(
        name: String,
        command: String,
        dir: String?,
        timeoutSec: Int,
        prepared: ExecSafety.Prepared,
        inHome: Boolean,
    ): ToolResult {
        val meta = Meta(command, timeoutSec, prepared.checkpointId, prepared.note, inHome, prepared.readOnly)
        val started = try {
            TermuxRunner.control(app, TermuxJobs.launch(name, command, dir ?: TermuxRunner.HOME, timeoutSec, meta.toJson()), null, 30)
        } catch (t: Throwable) {
            withContext(NonCancellable) { safety.finish(prepared) }
            throw t
        }
        val ok = started.error == null && TermuxJobs.parseStatus(started.stdout) == TermuxJobs.Status.STARTED
        if (!ok) {
            withContext(NonCancellable) { safety.finish(prepared) }
            throw ToolError(started.error ?: "Termux could not start the background command (${started.stderr.trim().take(200).ifBlank { "no details" }}).")
        }
        return await(name, meta)
    }

    /** Waits for a job that was started earlier (before Aurora was restarted). */
    suspend fun resume(name: String): ToolResult {
        val meta = Meta.parse(TermuxRunner.control(app, TermuxJobs.meta(name), null, 20).stdout)
        return await(name, meta)
    }

    private suspend fun await(name: String, meta: Meta): ToolResult {
        var trouble = 0
        try {
            while (true) {
                val r = TermuxRunner.control(app, TermuxJobs.check(name, CHECK_SECONDS), null, CHECK_SECONDS + 20)
                val status = if (r.error == null) TermuxJobs.parseStatus(r.stdout) else null
                when (status) {
                    TermuxJobs.Status.RUNNING -> trouble = 0
                    TermuxJobs.Status.DONE, TermuxJobs.Status.GONE -> return collect(name, meta, ended = status == TermuxJobs.Status.DONE)
                    TermuxJobs.Status.MISSING -> return ToolResult(
                        output = "Error: this background job's files are gone from Termux (cleared, or Termux data was reset), so its result can't be read.",
                        isError = true, summary = "Job result lost",
                    )
                    else -> {
                        // Termux is not answering (closed, asleep). The command itself is not affected; keep trying for a while.
                        trouble++
                        if (trouble > MAX_TROUBLE) {
                            return ToolResult(
                                output = "Error: lost contact with Termux for ${MAX_TROUBLE * RETRY_MS / 60_000} minutes (${r.error ?: "no answer"}). " +
                                    "The command may still be running or may have finished; its files are in ~/.aurora/jobs/$name.",
                                isError = true, summary = "Lost contact with Termux",
                            )
                        }
                        delay(RETRY_MS)
                    }
                }
            }
        } catch (e: CancellationException) {
            // Stop (or deleting the chat): end the command too, and seal what it changed so Undo still works.
            withContext(NonCancellable) {
                runCatching { TermuxRunner.control(app, TermuxJobs.stop(name), null, 40) }
                runCatching { safety.finishId(meta.checkpoint, meta.note, meta.readOnly) }
                runCatching { TermuxRunner.control(app, TermuxJobs.cleanup(name), null, 20) }
            }
            throw e
        }
    }

    private suspend fun collect(name: String, meta: Meta, ended: Boolean): ToolResult {
        val r: TermuxResult = withContext(NonCancellable) { TermuxRunner.control(app, TermuxJobs.read(name), null, 60) }
        val stopped = ended && (r.exitCode ?: -1) in STOP_CODES &&
            TermuxJobs.parseStatus(withContext(NonCancellable) { TermuxRunner.control(app, TermuxJobs.wasStopped(name), null, 20) }.stdout) == TermuxJobs.Status.STOPPED
        val finished = withContext(NonCancellable) { safety.finishId(meta.checkpoint, meta.note, meta.readOnly) }
        withContext(NonCancellable) { runCatching { TermuxRunner.control(app, TermuxJobs.cleanup(name), null, 20) } }

        val code = if (ended) r.exitCode else null
        val sb = StringBuilder()
        r.error?.let { sb.append("Error: ").append(it).append('\n') }
        if (meta.inHome) sb.append("(The workspace isn't on local storage, so this ran in the Termux home folder.)\n")
        sb.append("exit code: ").append(code?.toString() ?: "unknown").append('\n')
        if (!ended) sb.append("The command ended without reporting an exit code (Termux or Android probably ended it). Output up to that point:\n")
        if (code == 124 && meta.timeout > 0) sb.append("The command was stopped after ${meta.timeout}s (time limit).\n")
        if (stopped) sb.append("The command was stopped before it finished.\n")
        if (r.stdout.isNotEmpty()) sb.append("--- stdout ---\n").append(r.stdout.trimEnd()).append('\n')
        if (r.stderr.isNotEmpty()) sb.append("--- stderr ---\n").append(r.stderr.trimEnd()).append('\n')
        if (r.stdout.isEmpty() && r.stderr.isEmpty()) sb.append("(no output)\n")
        if (finished.note.isNotBlank()) sb.append("[checkpoint] ").append(finished.note).append('\n')
        if (finished.undoId != null) sb.append("[checkpoint id: ").append(finished.undoId).append(" — the user can undo this, or you can restore it with the checkpoint tool]\n")
        val first = meta.command.lineSequence().first().take(50)
        val ok = ended && code == 0
        return ToolResult(
            output = sb.toString().trimEnd(),
            isError = !ok,
            summary = (if (ok) "✓ " else if (stopped) "Stopped · " else "Exit ${code ?: "?"} · ") + first +
                (if (finished.undoId != null) " · undoable" else "") + (if (finished.violation) " · ⚠ changed files" else ""),
            undoId = finished.undoId,
        )
    }

    private companion object {
        /** One wait in Termux; short enough that a stuck request is noticed, long enough to cost almost nothing. */
        const val CHECK_SECONDS = 25
        const val RETRY_MS = 15_000L
        const val MAX_TROUBLE = 20
        val STOP_CODES = setOf(130, 137, 143)
    }
}
