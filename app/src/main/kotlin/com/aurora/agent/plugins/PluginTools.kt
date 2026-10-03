package com.aurora.agent.plugins

import android.content.Context
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import com.aurora.agent.safety.ScriptRunner
import com.aurora.agent.safety.TermuxScriptRunner
import com.aurora.agent.tools.GateDecision
import com.aurora.agent.tools.ToolRuntime
import com.aurora.agent.tools.ToolSpec
import com.aurora.agent.tools.argOf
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
 *
 * The decisions and the run itself live in [PluginCall], shared with the quick-action chips, page
 * buttons and observing hooks so every caller gets the same floor.
 */
class PluginTools(
    private val app: Context,
    private val registry: PluginRegistry,
    private val store: PluginStore,
    private val workspacePath: () -> String?,
    runner: ScriptRunner = TermuxScriptRunner,
) : ToolRuntime {

    private val calls = PluginCall(app, registry, store, workspacePath, runner)

    companion object {
        const val CALL = "plugin_call"
        const val TEST = "plugin_test"

        /** What the model sees. Capped so `plug__<32>__<24>` stays within provider name limits. */
        fun wireName(id: String, tool: String) = "plug__${id}__${tool}"

        fun isPluginToolName(name: String) = name.startsWith("plug__")
    }

    /** A resolved call: the plugin tool and the arguments for it. */
    private data class Target(val target: PluginCall.Target, val args: String)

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
            return Target(PluginCall.Target(p, t), inner)
        }
        if (!isPluginToolName(call.name)) return null
        val rest = call.name.removePrefix("plug__")
        val id = rest.substringBefore("__", "")
        val name = rest.substringAfter("__", "")
        val p = plugins.find { it.manifest.id == id } ?: return null
        val t = p.manifest.contributes.tools.find { it.name == name } ?: return null
        return Target(PluginCall.Target(p, t), call.args.ifBlank { "{}" })
    }

    override fun gate(call: ModelEvent.ToolCall, mode: PermissionMode): GateDecision =
        calls.chatGate(resolve(call)?.target, mode)

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> {
        val t = resolve(call) ?: return listOf(DiffLine(DiffLine.Kind.GAP, "Unknown plugin tool ${call.name}."))
        return calls.preview(t.target, t.args)
    }

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val t = resolve(call) ?: return "Running ${call.name}"
        return calls.runningSummary(t.target)
    }

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult {
        val t = resolve(call)
        val blocked = calls.blockedReason(t?.target)
        if (t == null || blocked != null) {
            return ToolResult(output = "Error: ${blocked ?: "no such plugin tool"}.", isError = true, summary = "Plugin tool")
        }
        // The gate approved this plugin's code (the first-run floor passed), so it is trusted to run again.
        store.setApproved(t.target.plugin.manifest.id)
        return calls.run(t.target, t.args)
    }

    override suspend fun undo(undoId: String): String = "Nothing to undo."
}
