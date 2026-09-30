package com.aurora.agent.tools

import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import org.json.JSONObject

enum class ToolKind { READ, WRITE, DESTRUCTIVE }

enum class Gate { ALLOW, ASK, BLOCK }

/** A tool as described to the model. [schema] is a JSON Schema object. */
data class ToolSpec(val name: String, val description: String, val schema: JSONObject)

/** A tool failure the model should see and can recover from. */
class ToolError(message: String) : Exception(message)

object ToolCatalog {
    fun kind(name: String): ToolKind = when (name) {
        "edit_file", "write_file" -> ToolKind.WRITE
        "delete_file", "move_file" -> ToolKind.DESTRUCTIVE
        else -> ToolKind.READ
    }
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
