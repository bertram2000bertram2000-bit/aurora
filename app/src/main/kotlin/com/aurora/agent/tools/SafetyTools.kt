package com.aurora.agent.tools

import android.content.Context
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import com.aurora.agent.safety.ExecSafety
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The checkpoint tool: list, create and restore the checkpoints that terminal commands make.
 * This is how "revert", "undo that" and "go back to before X" are carried out. Restoring is
 * itself reversible: what it replaces is kept aside, never deleted.
 */
class SafetyTools(context: Context, private val cwd: () -> String?) : ToolRuntime {
    private val safety = ExecSafety(context)

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "checkpoint",
            "Checkpoints are the safety net under run_command: before a command that changes files, Aurora saves the " +
                "places it may change. Actions: list (default; newest first, with when, the command and whether it was " +
                "already restored), create (save the given paths now, before a long multi-step job; needs paths), " +
                "restore (put a checkpoint's places back exactly as they were; id from list, or omit for the newest " +
                "active one). To undo several commands, restore the newest first and go back to the one the user means. " +
                "Restore refuses to overwrite changes made after the command unless force is true; what it replaces is kept aside. " +
                "Checkpoints cover files and folders only: not messages sent, uploads, installed or removed apps, or settings.",
            schema(
                "action" to prop("string", "list, create or restore. Default list."),
                "id" to prop("string", "Checkpoint id for restore (from list)."),
                "paths" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string"))
                    .put("description", "For create: files or folders to save (absolute or ~)."),
                "label" to prop("string", "For create: what the checkpoint is for."),
                "force" to prop("boolean", "For restore: overwrite changes made after the command. Only when the user agrees."),
                required = emptyList(),
            ),
        ),
    )

    override fun gate(call: ModelEvent.ToolCall, mode: PermissionMode): GateDecision? {
        if (call.name != "checkpoint") return null
        return when (args(call).optString("action", "list")) {
            "restore" -> GateDecision(gateFor(ToolKind.EXEC, mode))
            else -> GateDecision(Gate.ALLOW)
        }
    }

    override fun runningSummary(call: ModelEvent.ToolCall): String = when (args(call).optString("action", "list")) {
        "restore" -> "Restoring checkpoint"
        "create" -> "Saving a checkpoint"
        else -> "Listing checkpoints"
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> {
        val a = args(call)
        return if (a.optString("action") == "restore") {
            listOf(
                DiffLine(DiffLine.Kind.GAP, "Puts the saved files back as they were before " + a.optString("id").ifBlank { "the newest command" } + "."),
                DiffLine(DiffLine.Kind.GAP, if (a.optBoolean("force")) "Overwrites changes made since." else "Stops instead of overwriting later changes."),
                DiffLine(DiffLine.Kind.GAP, "What it replaces is kept aside, so this can be taken back."),
            )
        } else emptyList()
    }

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult = try {
        val a = args(call)
        when (a.optString("action", "list")) {
            "list" -> list()
            "create" -> {
                val arr = a.optJSONArray("paths") ?: throw ToolError("paths is required.")
                val paths = List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
                if (paths.isEmpty()) throw ToolError("paths is required.")
                val (id, msg) = safety.manual(paths, a.optString("label").ifBlank { "manual" }, cwd())
                ToolResult(output = "$msg\nRestore it with checkpoint restore id=$id.", summary = "Saved checkpoint")
            }
            "restore" -> {
                val id = a.optString("id").trim().let { given ->
                    if (given.isNotBlank() && given != "last") given
                    else safety.list().firstOrNull { it.state == "active" }?.id ?: throw ToolError("There is no active checkpoint to restore.")
                }
                val msg = safety.revert(id, a.optBoolean("force", false))
                ToolResult(output = "$msg\n(checkpoint $id)", summary = "Restored checkpoint")
            }
            else -> throw ToolError("action must be list, create or restore.")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ToolError) {
        ToolResult(output = "Error: ${e.message}", isError = true, summary = e.message?.take(80) ?: "Failed")
    } catch (e: Exception) {
        ToolResult(output = "Error: ${e.message ?: e.javaClass.simpleName}", isError = true, summary = "Failed")
    }

    private suspend fun list(): ToolResult {
        val all = safety.list()
        if (all.isEmpty()) return ToolResult(output = "No checkpoints yet. They are made automatically before commands that change files.", summary = "No checkpoints")
        val fmt = SimpleDateFormat("d MMM HH:mm:ss", Locale.getDefault())
        val text = all.joinToString("\n") { e ->
            "${e.id} · ${fmt.format(Date(e.time * 1000))} · ${e.roots} place${if (e.roots == 1) "" else "s"} · ${e.state} · ${e.command.take(120)}"
        }
        return ToolResult(output = text, summary = "${all.size} checkpoints")
    }

    /** Called by Undo cards and "Revert to here" with the checkpoint id a command returned. */
    override suspend fun undo(undoId: String): String = safety.revert(undoId, false)

    private fun args(call: ModelEvent.ToolCall): JSONObject = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrDefault(JSONObject())
}
