package com.aurora.agent.tools

import com.aurora.agent.data.Settings
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import org.json.JSONObject

/**
 * READ: looks at files. WRITE: creates or changes files. DESTRUCTIVE: moves or deletes.
 * NETWORK: talks to the internet (could leak data, so it's gated). EXEC: runs programs in Termux,
 * which is not limited to the workspace, so it always asks unless the mode is Full auto.
 * STRICT: changes files outside the workspace; always asks, even in Full auto.
 * LOCATION: reveals where the user is; always asks, in every mode.
 */
enum class ToolKind { READ, WRITE, DESTRUCTIVE, NETWORK, EXEC, STRICT, LOCATION }

/**
 * ALLOW: run it. ASK: show the approval card. BLOCK: refuse it (a permission decision).
 * INVALID: the call itself is malformed or fails its own validation; it is never run and the
 * model is told exactly why so it can fix the call instead of retrying it as it stands.
 */
enum class Gate { ALLOW, ASK, BLOCK, INVALID }

/** A tool's own permission decision; [reason] is shown when it blocks. */
class GateDecision(val gate: Gate, val reason: String? = null)

/** A tool as described to the model. [schema] is a JSON Schema object. */
data class ToolSpec(val name: String, val description: String, val schema: JSONObject)

/** A tool failure the model should see and can recover from. */
class ToolError(message: String) : Exception(message)

object ToolCatalog {
    fun kind(name: String): ToolKind = when (name) {
        "edit_file", "write_file" -> ToolKind.WRITE
        "delete_file", "move_file" -> ToolKind.DESTRUCTIVE
        "web_fetch", "web_search" -> ToolKind.NETWORK
        "run_command", "run_system_command", "system_setting", "system_recovery", "system_screenshot", "screen_ui", "device_control", "background_display", "ensure_tools" -> ToolKind.EXEC
        "device_write", "device_edit", "device_delete" -> ToolKind.STRICT
        "get_location", "find_places", "show_route" -> ToolKind.LOCATION
        "source_status", "source_read", "source_search", "source_diff" -> ToolKind.READ
        "source_write", "source_edit" -> ToolKind.WRITE
        "source_revert" -> ToolKind.DESTRUCTIVE
        "source_test" -> ToolKind.EXEC
        "source_build" -> ToolKind.STRICT
        else -> ToolKind.READ
    }

    /** Tools whose calls may run as background jobs. */
    val BACKGROUNDABLE = setOf(
        "run_command", "run_system_command", "search_files", "device_search", "web_fetch", "web_search", "spawn_agent", "ask_user",
        "connector_call", "connector_request", "source_test", "source_build", "background_display",
    )

    /** How long the user gets to answer ask_user unless the agent sets timeout_seconds. */
    const val ASK_DEFAULT_TIMEOUT_SEC = 600
}

/** The permission matrix: what each mode does with each kind of tool. */
fun gateFor(kind: ToolKind, mode: PermissionMode): Gate = when (kind) {
    ToolKind.READ -> Gate.ALLOW
    ToolKind.WRITE -> when (mode) {
        PermissionMode.READ_ONLY -> Gate.BLOCK
        PermissionMode.ASK -> Gate.ASK
        PermissionMode.AUTO_EDIT, PermissionMode.FULL_AUTO -> Gate.ALLOW
    }
    ToolKind.DESTRUCTIVE -> when (mode) {
        PermissionMode.READ_ONLY -> Gate.BLOCK
        PermissionMode.ASK, PermissionMode.AUTO_EDIT -> Gate.ASK
        PermissionMode.FULL_AUTO -> Gate.ALLOW
    }
    ToolKind.NETWORK -> when (mode) {
        PermissionMode.READ_ONLY, PermissionMode.ASK -> Gate.ASK
        PermissionMode.AUTO_EDIT, PermissionMode.FULL_AUTO -> Gate.ALLOW
    }
    ToolKind.STRICT -> if (mode == PermissionMode.READ_ONLY) Gate.BLOCK else Gate.ASK
    ToolKind.LOCATION -> Gate.ASK
    ToolKind.EXEC -> when (mode) {
        PermissionMode.READ_ONLY -> Gate.BLOCK
        PermissionMode.ASK, PermissionMode.AUTO_EDIT -> Gate.ASK
        PermissionMode.FULL_AUTO -> Gate.ALLOW
    }
}

interface ToolRuntime {
    /** Tools offered to the model. Empty means the request is sent without tools. */
    val specs: List<ToolSpec>

    /** Short line shown on the card while the call is running. */
    fun runningSummary(call: ModelEvent.ToolCall): String

    /** What a change would do, shown on the approval card before it runs. */
    suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine>

    suspend fun execute(call: ModelEvent.ToolCall): ToolResult

    /** Reverts a change made by [execute]. Returns a message for the user. */
    suspend fun undo(undoId: String): String

    /**
     * A decision that depends on the call's arguments (connectors: which action, which policy).
     * Null means the usual matrix of [ToolCatalog.kind] and the permission mode decides.
     */
    fun gate(call: ModelEvent.ToolCall, mode: PermissionMode): GateDecision? = null

    /**
     * The safety guard's verdict before anything else happens to the call: before the approval card and before it can go
     * to the background. A message means the guard refuses it as it stands (the message says what flagged it and how to
     * go ahead); null lets the call continue. Only commands have one.
     */
    suspend fun precheck(call: ModelEvent.ToolCall): String? = null

    /**
     * Waits for a detached background job that was started by call [callId] before Aurora was
     * restarted, and returns what the call would have returned. Null when this runtime has no such job.
     */
    suspend fun resumeJob(callId: String): ToolResult? = null
}

/** Pulls a string value out of the small JSON objects used for mock tool arguments. */
fun argOf(args: String, key: String): String? =
    runCatching { JSONObject(args) }.getOrNull()?.let { if (it.isNull(key)) null else it.optString(key) }

fun schema(vararg props: Pair<String, JSONObject>, required: List<String>): JSONObject {
    val p = JSONObject()
    props.forEach { (k, v) -> p.put(k, v) }
    val req = org.json.JSONArray()
    required.forEach { req.put(it) }
    return JSONObject().put("type", "object").put("properties", p).put("required", req)
}

fun prop(type: String, description: String): JSONObject =
    JSONObject().put("type", type).put("description", description)

/**
 * Shows the agent's questions to the user and waits for the answer. Returns the answer as text,
 * or null if the time ran out.
 */
interface UserAsker {
    suspend fun askUser(chatId: String, toolCallId: String, timeoutSec: Int): AskOutcome
}

sealed interface AskOutcome {
    data class Answered(val text: String) : AskOutcome
    data object Skipped : AskOutcome
    data object TimedOut : AskOutcome
}

/** Starts subagents on behalf of a chat's spawn_agent tool. */
interface SubagentLauncher {
    suspend fun runSubagent(parentChatId: String, toolCallId: String, task: String, modelHint: String?): ToolResult
}

private fun argsJson(args: String): JSONObject? = runCatching { JSONObject(args.ifBlank { "{}" }) }.getOrNull()

/** True when the model asked for this call to run as a background job. */
fun wantsBackground(name: String, args: String): Boolean =
    name in ToolCatalog.BACKGROUNDABLE && argsJson(args)?.optBoolean("run_in_background", false) == true

/**
 * Time limit for one call, in seconds. The model may ask for its own via timeout_seconds, capped at
 * the maximum in Settings. Background jobs and subagents get the maximum.
 */
fun timeoutFor(name: String, args: String, s: Settings, background: Boolean): Int {
    val max = s.maxTimeoutSec
    if (background && name != "ask_user" && name != "connector_install") return max
    val default = when (name) {
        "run_command", "run_system_command", "system_setting", "system_recovery" -> s.commandTimeoutSec
        "spawn_agent" -> max
        "ask_user", "connector_install" -> ToolCatalog.ASK_DEFAULT_TIMEOUT_SEC
        "connector_call", "connector_request" -> maxOf(s.toolTimeoutSec, 120)
        "web_search" -> maxOf(s.toolTimeoutSec, 150)
        "screen_ui" -> maxOf(s.toolTimeoutSec, 60)
        // Launching waits for the app's first frames; a fuzz run is as long as its events (count × throttle) plus checks.
        "background_display" -> argsJson(args)?.let { o ->
            when (o.optString("action")) {
                "fuzz" -> maxOf(s.toolTimeoutSec, 60 + o.optInt("count", 80).coerceIn(1, 2000) * (o.optInt("throttle_ms", 150).coerceIn(30, 2000) + 250) / 1000)
                "launch", "start" -> maxOf(s.toolTimeoutSec, if (o.optString("apk").isNotBlank()) 300 else 90)
                else -> maxOf(s.toolTimeoutSec, 60)
            }
        } ?: maxOf(s.toolTimeoutSec, 60)
        "ensure_tools" -> maxOf(s.commandTimeoutSec, 600)
        "job_output" -> maxOf(s.toolTimeoutSec, 75)
        "source_test" -> maxOf(s.toolTimeoutSec, 900)
        "source_build" -> max
        else -> s.toolTimeoutSec
    }
    val requested = argsJson(args)?.let { o -> if (o.has("timeout_seconds")) o.optInt("timeout_seconds", 0) else 0 } ?: 0
    return (if (requested > 0) requested else default).coerceIn(1, max)
}
