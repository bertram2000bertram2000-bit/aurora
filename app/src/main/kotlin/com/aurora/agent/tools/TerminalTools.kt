package com.aurora.agent.tools

import android.content.Context
import com.aurora.agent.data.Settings
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import com.aurora.agent.safety.CheckpointScripts
import com.aurora.agent.safety.ExecSafety
import com.aurora.agent.service.TermuxJobs
import com.aurora.agent.service.TermuxRunner
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * The Termux terminal in chats without a workspace folder (workspace chats get the same tools
 * from [WorkspaceTools], running in that folder). Commands start in the Termux home folder and
 * wait for the user's approval unless the mode is Full auto, exactly like in workspaces.
 */
class TerminalTools(
    private val appContext: Context,
    private val jobs: JobRegistry,
    private val chatId: String,
    private val settings: () -> Settings,
) : ToolRuntime {

    private val safety by lazy { ExecSafety(appContext, chatId) }
    private val durable by lazy { DurableCommand(appContext, safety) }

    override suspend fun resumeJob(callId: String): ToolResult? = durable.resume(TermuxJobs.name(chatId, callId))

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "run_command",
            "Run a shell command in the user's Termux (bash) on this phone, starting in the Termux home folder " +
                "(~ = ${TermuxRunner.HOME}; the phone's shared storage is ~/storage/shared when the user ran termux-setup-storage). " +
                "This is a full shell: Python, pip, git, curl, ffmpeg and anything installed in Termux are available; install more with " +
                "'pkg install -y' or 'pip install'. Write and run your own scripts, process data, convert files, call APIs, automate the " +
                "phone (termux-api, am, pm, settings) and combine them as creatively as the task needs. Returns the exit code, stdout and " +
                "stderr. Long tasks: set run_in_background and check with job_output. " +
                "SAFETY NET: before a command that changes files, Aurora saves the places it will change (the working folder, and any " +
                "paths in backup_paths) so the user can undo it. Some actions never run (AUR-B codes); risky ones are refused with a NOTICE " +
                "(AUR-A codes) until you acknowledge them with a reason, and then the user approves each one. " +
                "Usually waits for the user's approval.",
            schema(
                "command" to prop("string", "The bash command to run, e.g. \"python3 -c 'print(2**64)'\"."),
                "cwd" to prop("string", "Optional working folder (absolute, or relative to ~)."),
                "run_in_background" to prop("boolean", "Run as a background job and return immediately with a job id. Check it later with job_output."),
                "timeout_seconds" to prop("integer", "Time limit in seconds. Defaults come from the user's settings."),
                *ExecSafety.extraProps(),
                required = listOf("command"),
            ),
        ),
        ToolSpec(
            "job_output",
            "Check a background job: its state, and its full result once finished. Set wait_seconds to wait up to " +
                "60 seconds for it to finish instead of polling repeatedly.",
            schema(
                "job_id" to prop("string", "The job id returned when the job started."),
                "wait_seconds" to prop("integer", "Wait up to this long (max 60) for the job to finish. Default 0."),
                required = listOf("job_id"),
            ),
        ),
        ToolSpec("stop_job", "Stop a background job.", schema("job_id" to prop("string", "The job id."), required = listOf("job_id"))),
        ToolSpec("list_jobs", "List this chat's background jobs with their state.", schema(required = emptyList())),
    )

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val a = args(call)
        return when (call.name) {
            "run_command" -> "$ " + a.optString("command").lineSequence().firstOrNull().orEmpty().take(80)
            "job_output" -> "Checking job ${a.optString("job_id")}"
            "stop_job" -> "Stopping job ${a.optString("job_id")}"
            "list_jobs" -> "Listing jobs"
            else -> call.name
        }
    }

    override fun gate(call: ModelEvent.ToolCall, mode: PermissionMode): GateDecision? {
        if (call.name != "run_command") return null
        val a = args(call)
        val command = a.optString("command")
        if (command.isBlank()) return null
        return safety.gate(command, workdir(a), safety.opts(a), mode)
    }

    override suspend fun precheck(call: ModelEvent.ToolCall): String? {
        if (call.name != "run_command") return null
        val a = args(call)
        val command = a.optString("command")
        if (command.isBlank()) return null
        return safety.precheck(command, workdir(a), safety.opts(a))
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> {
        if (call.name != "run_command") return emptyList()
        val a = args(call)
        val dir = workdir(a)
        val command = a.optString("command")
        return listOf(DiffLine(DiffLine.Kind.GAP, "Runs in Termux, in " + (dir ?: TermuxRunner.HOME))) +
            command.lines().map { DiffLine(DiffLine.Kind.ADD, it) } +
            safety.previewLines(command, dir, safety.opts(a))
    }

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult {
        val a = args(call)
        return try {
            when (call.name) {
                "run_command" -> run(a, call)
                "job_output" -> jobOutput(a)
                "stop_job" -> stopJob(a)
                "list_jobs" -> listJobs()
                else -> throw ToolError("Unknown tool \"${call.name}\".")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ToolError) {
            ToolResult(output = "Error: ${e.message}", isError = true, summary = e.message?.take(80) ?: "Failed")
        } catch (e: Exception) {
            ToolResult(output = "Error: ${e.message ?: e.javaClass.simpleName}", isError = true, summary = "Failed")
        }
    }

    override suspend fun undo(undoId: String): String =
        if (CheckpointScripts.validId(undoId)) safety.revert(undoId, false) else "Nothing to undo."

    private fun workdir(a: JSONObject): String? {
        val c = a.optString("cwd").trim()
        if (c.isEmpty()) return null
        return when {
            c.startsWith("/") -> c
            c == "~" -> TermuxRunner.HOME
            c.startsWith("~/") -> TermuxRunner.HOME + c.substring(1)
            else -> TermuxRunner.HOME + "/" + c
        }
    }

    private suspend fun run(a: JSONObject, call: ModelEvent.ToolCall): ToolResult {
        val command = a.optString("command")
        if (command.isBlank()) throw ToolError("command is empty.")
        val background = a.optBoolean("run_in_background", false)
        val timeout = timeoutFor("run_command", call.args, settings(), background)
        val dir = workdir(a)
        val t0 = System.currentTimeMillis()
        val prepared = safety.prepare(command, dir, safety.opts(a))
        val tPrepared = System.currentTimeMillis()
        // Background commands run detached in Termux, so they keep going when Aurora is closed.
        if (background) return durable.run(TermuxJobs.name(chatId, call.id), command, dir, timeout, prepared, inHome = false)
        val r = try {
            TermuxRunner.run(appContext, command, dir, timeout)
        } catch (t: Throwable) {
            safety.finish(prepared) // keep the checkpoint honest even if the run was cancelled or crashed
            throw t
        }
        val tRan = System.currentTimeMillis()
        val finished = safety.finish(prepared)
        val tDone = System.currentTimeMillis()
        r.error?.let {
            if (finished.undoId == null) throw ToolError(it)
        }
        val code = r.exitCode
        val sb = StringBuilder()
        r.error?.let { sb.append("Error: ").append(it).append('\n') }
        sb.append("exit code: ").append(code?.toString() ?: "unknown").append('\n')
        if (code == 124) sb.append("The command was stopped after ${timeout}s (time limit).\n")
        if (r.stdout.isNotEmpty()) sb.append("--- stdout ---\n").append(r.stdout.trimEnd()).append('\n')
        if (r.stdoutTruncated) sb.append("… stdout was truncated; redirect to a file and read it for the full output.\n")
        if (r.stderr.isNotEmpty()) sb.append("--- stderr ---\n").append(r.stderr.trimEnd()).append('\n')
        if (r.stdout.isEmpty() && r.stderr.isEmpty()) sb.append("(no output)\n")
        if (finished.note.isNotBlank()) sb.append("[checkpoint] ").append(finished.note).append('\n')
        if (finished.undoId != null) sb.append("[checkpoint id: ").append(finished.undoId).append(" — the user can undo this, or you can restore it with the checkpoint tool]\n")
        // Say where the time went when the safety net, not the command, was the slow part.
        ExecSafety.timeHint(tPrepared - t0, tRan - tPrepared, tDone - tRan, prepared.readOnly || safety.opts(a).readOnly)?.let { sb.append(it).append('\n') }
        // A slow recursive grep or find on shared storage: say that rg and fd do the same in parallel (advice only).
        ExecSafety.searchHint(command, tRan - tPrepared)?.let { sb.append(it).append('\n') }
        return ToolResult(
            output = sb.toString().trimEnd(),
            isError = code != 0,
            summary = (if (code == 0) "✓ " else "Exit ${code ?: "?"} · ") + command.lineSequence().first().take(50) +
                (if (finished.undoId != null) " · undoable" else "") + (if (finished.violation) " · ⚠ changed files" else ""),
            undoId = finished.undoId,
        )
    }

    private suspend fun jobOutput(a: JSONObject): ToolResult {
        val id = a.optString("job_id")
        val job = jobs.get(id) ?: throw ToolError("No job \"$id\". Use list_jobs to see this chat's jobs.")
        val wait = a.optInt("wait_seconds", 0).coerceIn(0, 60)
        if (job.running && wait > 0) job.waitEnd(wait * 1000L)
        val elapsed = (System.currentTimeMillis() - job.startedAt) / 1000
        if (job.stopped) return ToolResult(output = "Job $id was stopped after ${elapsed}s.", summary = "Job $id stopped")
        if (job.running) return ToolResult(output = "Job $id (${job.toolName}) is still running after ${elapsed}s.", summary = "Job $id running")
        val r = job.result ?: runCatching { job.work.await() }.getOrNull()
            ?: return ToolResult(output = "Job $id ended without a result.", isError = true, summary = "Job $id failed")
        return ToolResult(output = "Job $id finished after ${elapsed}s.\n\n" + r.output, isError = r.isError, summary = "Job $id: ${r.summary}")
    }

    private fun stopJob(a: JSONObject): ToolResult {
        val id = a.optString("job_id")
        val job = jobs.get(id) ?: throw ToolError("No job \"$id\".")
        if (job.stopped) return ToolResult(output = "Job $id was already stopped.", summary = "Job $id already stopped")
        if (!job.running) return ToolResult(output = "Job $id had already finished.", summary = "Job $id already done")
        job.stop()
        return ToolResult(output = "Stopped job $id.", summary = "Stopped job $id")
    }

    private fun listJobs(): ToolResult {
        val all = jobs.all()
        if (all.isEmpty()) return ToolResult(output = "No background jobs in this chat.", summary = "No jobs")
        val now = System.currentTimeMillis()
        return ToolResult(output = all.joinToString("\n") { j -> "${j.id} · ${j.toolName} · ${j.state} · ${(now - j.startedAt) / 1000}s · ${j.summary}" }, summary = "${all.size} jobs")
    }

    private fun args(call: ModelEvent.ToolCall): JSONObject = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrDefault(JSONObject())
}
