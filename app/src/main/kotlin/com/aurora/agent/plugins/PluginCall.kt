package com.aurora.agent.plugins

import android.content.Context
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import com.aurora.agent.safety.CheckpointScripts
import com.aurora.agent.safety.ScriptRunner
import com.aurora.agent.safety.TermuxScriptRunner
import com.aurora.agent.tools.Gate
import com.aurora.agent.tools.GateDecision
import com.aurora.agent.tools.ToolKind
import com.aurora.agent.tools.gateFor

/**
 * One plugin tool about to run, and everything that is true about it: which plugin, which tool.
 * The chat (via [PluginTools]), the quick-action chips, the page buttons and the observing hooks
 * all come through here, so the safety story is written once:
 *
 *  - [blockedReason] is the same for every caller: boot grace, safe mode and disabled plugins stop
 *    a call whatever started it.
 *  - [firstRun] is the floor: an AI-authored plugin's code runs only after the user has approved it
 *    once (or marked the read-only plugin "always allow").
 *  - [run] wraps write-capable plugins in a real checkpoint, exactly like `run_command` does.
 */
class PluginCall(
    private val app: Context,
    private val registry: PluginRegistry,
    private val store: PluginStore,
    private val workspacePath: () -> String?,
    private val runner: ScriptRunner = TermuxScriptRunner,
) {

    private val pluginRunner = PluginRunner(runner)

    data class Target(val plugin: PluginRegistry.PluginInfo, val tool: PluginTool)

    /** What the user's own action (a chip or a page button) does with a target. */
    sealed interface Decision {
        data object Run : Decision
        data class Ask(val reason: String) : Decision
        data class Blocked(val reason: String) : Decision
    }

    fun find(pluginId: String, toolName: String): Target? {
        val p = registry.plugins.value.find { it.manifest.id == pluginId } ?: return null
        val t = p.manifest.contributes.tools.find { it.name == toolName } ?: return null
        return Target(p, t)
    }

    fun blockedReason(t: Target?): String? = when {
        t == null -> "no such plugin tool"
        registry.bootGrace.value > 0 -> "Plugins are still starting (${registry.bootGrace.value} s left); nothing plugin-related runs yet."
        registry.safeMode.value -> "Safe mode is on: every plugin is disabled until it is turned off."
        !t.plugin.enabled -> "The plugin \"${t.plugin.manifest.name}\" is disabled."
        else -> null
    }

    /** The user sees and approves an AI-authored plugin's code before it ever runs. */
    fun firstRun(t: Target): Boolean =
        t.plugin.manifest.author == "ai" &&
            !store.isApproved(t.plugin.manifest.id) &&
            !store.alwaysAllow(t.plugin.manifest.id)

    /** The decision for a call the user started themselves (quick action, page button). */
    fun decide(t: Target?): Decision {
        blockedReason(t)?.let { return Decision.Blocked(it) }
        val target = t ?: return Decision.Blocked("no such plugin tool")
        if (firstRun(target)) return Decision.Ask("First run of the plugin \"${target.plugin.manifest.name}\"")
        return Decision.Run
    }

    /** The gate the chat path applies on top: the same floor, then the kind's permission matrix. */
    fun chatGate(t: Target?, mode: PermissionMode): GateDecision {
        blockedReason(t)?.let { return GateDecision(Gate.BLOCK, it) }
        val target = t ?: return GateDecision(Gate.BLOCK, "no such plugin tool")
        if (firstRun(target)) return GateDecision(Gate.ASK, "First run of the plugin \"${target.plugin.manifest.name}\"")
        val kind = runCatching { ToolKind.valueOf(target.tool.kind) }.getOrDefault(ToolKind.READ)
        return GateDecision(gateFor(kind, mode))
    }

    fun runningSummary(t: Target): String = "Running ${t.plugin.manifest.id}.${t.tool.name}"

    /** The approval card's contents: plugin, tool, script head, permissions, arguments. */
    suspend fun preview(t: Target, argsJson: String): List<DiffLine> {
        val out = ArrayList<DiffLine>()
        out += DiffLine(DiffLine.Kind.GAP, "Plugin: ${t.plugin.manifest.name} (${t.plugin.manifest.id}) by ${t.plugin.manifest.author}")
        out += DiffLine(DiffLine.Kind.GAP, "Tool: ${t.tool.name} (${t.tool.kind}) → ${t.tool.run.runtime} ${t.tool.run.entry}, limit ${t.tool.run.timeoutSec} s")
        out += DiffLine(DiffLine.Kind.GAP, "Permissions: ${t.plugin.manifest.permissions.joinToString(", ").ifEmpty { "none" }}")
        val script = store.readFile(t.plugin.manifest.id, t.tool.run.entry)
        if (script != null) {
            out += DiffLine(DiffLine.Kind.GAP, "Script head:")
            String(script, Charsets.UTF_8).lineSequence().take(12).forEach { out += DiffLine(DiffLine.Kind.GAP, "  $it") }
        }
        out += DiffLine(DiffLine.Kind.GAP, "Arguments: ${argsJson.take(600)}")
        return out
    }

    /**
     * Runs the tool through the script protocol, with a checkpoint around a write-capable plugin's
     * run. Never throws: failures become an error result.
     */
    suspend fun run(t: Target, argsJson: String): ToolResult {
        val wantsCheckpoint = PluginPermissions.WRITE_WORKSPACE in t.plugin.manifest.permissions
        val root = workspacePath()
        var checkpointId: String? = null
        var checkpointNote = ""
        if (wantsCheckpoint && root != null) {
            val id = CheckpointScripts.newId()
            val r = runner.run(app, CheckpointScripts.snapshot(id, listOf(root), null, "plugin ${t.plugin.manifest.id}.${t.tool.name}", mode = CheckpointScripts.Mode.FULL), null, 240)
            val reply = CheckpointScripts.parse(r.stdout)
            if (reply.ok) {
                checkpointId = id
            } else {
                checkpointNote = "WARNING: no checkpoint could be saved (${reply.error ?: "too large"}), so this run's changes cannot be undone.\n"
            }
        }

        val outcome = try {
            pluginRunner.run(
                app, t.plugin.manifest.id, t.tool, store.readAllFiles(t.plugin.manifest.id),
                argsJson, root, store.readSettings(t.plugin.manifest.id).toString(),
            )
        } finally {
            if (checkpointId != null) {
                val r = runner.run(app, CheckpointScripts.seal(checkpointId), null, 180)
                val reply = CheckpointScripts.parse(r.stdout)
                if (reply.unchanged) {
                    checkpointId = null
                    checkpointNote += "No files in the saved places changed."
                } else {
                    checkpointNote += "Checkpoint kept; Undo restores the saved places."
                }
            }
        }

        val sb = StringBuilder()
        if (outcome.ok) sb.append(outcome.output) else sb.append(outcome.error ?: "The plugin's script failed.")
        if (outcome.files.isNotEmpty()) sb.append("\nfiles: ").append(outcome.files.joinToString(", "))
        if (checkpointNote.isNotBlank()) sb.append("\n[checkpoint] ").append(checkpointNote)
        if (checkpointId != null) sb.append("\n[checkpoint id: ").append(checkpointId).append(" — the user can undo this]")
        return ToolResult(
            output = sb.toString().ifEmpty { "(no output)" },
            isError = !outcome.ok,
            summary = if (outcome.ok) "${t.plugin.manifest.id}.${t.tool.name}" else "${t.plugin.manifest.id}.${t.tool.name} failed",
            undoId = checkpointId,
        )
    }
}
