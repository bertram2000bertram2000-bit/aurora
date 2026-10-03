package com.aurora.agent.plugins

import android.content.Context
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import com.aurora.agent.safety.CheckpointScripts
import com.aurora.agent.safety.ScriptRunner
import com.aurora.agent.safety.TermuxScriptRunner
import com.aurora.agent.tools.Gate
import com.aurora.agent.tools.GateDecision
import com.aurora.agent.tools.ToolKind
import com.aurora.agent.tools.ToolRuntime
import com.aurora.agent.tools.ToolSpec
import com.aurora.agent.tools.argOf
import com.aurora.agent.tools.gateFor
import com.aurora.agent.tools.schema
import com.aurora.agent.tools.prop
import org.json.JSONObject

/**
 * The plugins' half of the tool list: one tool per enabled plugin tool, plus the generic dispatcher
 * `plugin_call` (and `plugin_test`) that can also reach a plugin created in the very same turn.
 *
 * Safety, in order of appearance:
 *  - specs only ever carry `plug__<id>__<tool>` names; the validator refuses plugin tool names that
 *    would shadow a built-in, and this part is added LAST in CompositeTools so built-ins win anyway.
 *  - [gate] returns a decision for **every** call it receives (never null): disabled plugins and safe
 *    mode block, the first run of an AI-authored plugin always asks whatever the mode, and after
 *    that the tool's declared kind goes through the same permission matrix as built-in tools.
 *  - A plugin that declares `write_workspace` gets a real checkpoint around its run (the same
 *    machinery `run_command` uses), so its changes stay undoable.
 */
class PluginTools(
    private val app: Context,
    private val registry: PluginRegistry,
    private val store: PluginStore,
    private val workspacePath: () -> String?,
    private val runner: ScriptRunner = TermuxScriptRunner,
) : ToolRuntime {

    private val pluginRunner = PluginRunner(runner)

    companion object {
        const val CALL = "plugin_call"
        const val TEST = "plugin_test"

        /** What the model sees. Capped so `plug__<32>__<24>` stays within provider name limits. */
        fun wireName(id: String, tool: String) = "plug__${id}__${tool}"

        fun isPluginToolName(name: String) = name.startsWith("plug__")
    }

    /** A resolved call: which plugin, which of its tools, and the arguments for that tool. */
    private data class Target(val plugin: PluginRegistry.PluginInfo, val tool: PluginTool, val args: String)

    override val specs: List<ToolSpec> = buildList {
        add(
            ToolSpec(
                CALL,
                "Run any enabled plugin's tool by name. Works even for a plugin created in this turn. " +
                    "Give plugin_id, tool and the tool's arguments in args.",
                schema(
                    "plugin_id" to prop("string", "The plugin's id."),
                    "tool" to prop("string", "The tool's name inside the plugin."),
                    "args" to prop("object", "Arguments for that tool."),
                    required = listOf("plugin_id", "tool"),
                ),
            )
        )
        add(
            ToolSpec(
                TEST,
                "Run a plugin tool with sample arguments to check that it works. The first run of a plugin always needs the user's approval.",
                schema(
                    "plugin_id" to prop("string", "The plugin's id."),
                    "tool" to prop("string", "The tool's name inside the plugin."),
                    "args" to prop("object", "Sample arguments for that tool."),
                    required = listOf("plugin_id", "tool"),
                ),
            )
        )
        for (p in registry.enabled()) {
            for (t in p.manifest.contributes.tools) {
                add(ToolSpec(wireName(p.manifest.id, t.name), "${p.manifest.name}: ${t.description}", t.schema))
            }
        }
    }

    private fun resolve(call: ModelEvent.ToolCall): Target? {
        val plugins = registry.plugins.value
        if (call.name == CALL || call.name == TEST) {
            val id = argOf(call.args, "plugin_id") ?: return null
            val name = argOf(call.args, "tool") ?: return null
            val p = plugins.find { it.manifest.id == id } ?: return null
            val t = p.manifest.contributes.tools.find { it.name == name } ?: return null
            val inner = runCatching { JSONObject(call.args) }.getOrNull()?.optJSONObject("args")?.toString() ?: "{}"
            return Target(p, t, inner)
        }
        if (!isPluginToolName(call.name)) return null
        val rest = call.name.removePrefix("plug__")
        val id = rest.substringBefore("__", "")
        val name = rest.substringAfter("__", "")
        val p = plugins.find { it.manifest.id == id } ?: return null
        val t = p.manifest.contributes.tools.find { it.name == name } ?: return null
        return Target(p, t, call.args.ifBlank { "{}" })
    }

    private fun blockedReason(t: Target?): String? = when {
        t == null -> "no such plugin tool"
        registry.bootGrace.value > 0 -> "Plugins are still starting (${registry.bootGrace.value} s left); nothing plugin-related runs yet."
        registry.safeMode.value -> "Safe mode is on: every plugin is disabled until it is turned off."
        !t.plugin.enabled -> "The plugin \"${t.plugin.manifest.name}\" is disabled."
        else -> null
    }

    override fun gate(call: ModelEvent.ToolCall, mode: PermissionMode): GateDecision {
        val t = resolve(call)
        blockedReason(t)?.let { return GateDecision(Gate.BLOCK, it) }
        val target = t!!
        // The floor: the user sees what an AI-authored plugin's code does before it ever runs.
        val firstRun = target.plugin.manifest.author == "ai" &&
            !store.isApproved(target.plugin.manifest.id) &&
            !store.alwaysAllow(target.plugin.manifest.id)
        if (firstRun) {
            return GateDecision(Gate.ASK, "First run of the plugin \"${target.plugin.manifest.name}\"")
        }
        val kind = runCatching { ToolKind.valueOf(target.tool.kind) }.getOrDefault(ToolKind.READ)
        return GateDecision(gateFor(kind, mode))
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> {
        val t = resolve(call) ?: return listOf(DiffLine(DiffLine.Kind.GAP, "Unknown plugin tool ${call.name}."))
        val out = ArrayList<DiffLine>()
        out += DiffLine(DiffLine.Kind.GAP, "Plugin: ${t.plugin.manifest.name} (${t.plugin.manifest.id}) by ${t.plugin.manifest.author}")
        out += DiffLine(DiffLine.Kind.GAP, "Tool: ${t.tool.name} (${t.tool.kind}) → ${t.tool.run.runtime} ${t.tool.run.entry}, limit ${t.tool.run.timeoutSec} s")
        out += DiffLine(DiffLine.Kind.GAP, "Permissions: ${t.plugin.manifest.permissions.joinToString(", ").ifEmpty { "none" }}")
        val script = store.readFile(t.plugin.manifest.id, t.tool.run.entry)
        if (script != null) {
            out += DiffLine(DiffLine.Kind.GAP, "Script head:")
            String(script, Charsets.UTF_8).lineSequence().take(12).forEach { out += DiffLine(DiffLine.Kind.GAP, "  $it") }
        }
        out += DiffLine(DiffLine.Kind.GAP, "Arguments: ${t.args.take(600)}")
        return out
    }

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val t = resolve(call)
        return if (t == null) "Running ${call.name}" else "Running ${t.plugin.manifest.id}.${t.tool.name}"
    }

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult {
        val t = resolve(call)
        val blocked = blockedReason(t)
        if (t == null || blocked != null) {
            return ToolResult(output = "Error: ${blocked ?: "no such plugin tool"}.", isError = true, summary = "Plugin tool")
        }
        // The gate approved this plugin's code (the first-run floor passed), so it is trusted to run again.
        store.setApproved(t.plugin.manifest.id)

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
                t.args, root, store.readSettings(t.plugin.manifest.id).toString(),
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

    override suspend fun undo(undoId: String): String = "Nothing to undo."
}
