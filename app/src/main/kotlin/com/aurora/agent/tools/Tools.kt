package com.aurora.agent.tools

import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult

enum class ToolKind { READ, WRITE, DESTRUCTIVE }

enum class Gate { ALLOW, ASK, BLOCK }

object ToolCatalog {
    fun kind(name: String): ToolKind = when (name) {
        "edit_file", "write_file" -> ToolKind.WRITE
        "delete_file", "move_file" -> ToolKind.DESTRUCTIVE
        else -> ToolKind.READ
    }
}

/** The permission matrix. Mirrors the table in the plan; milestone 4 builds on this. */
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
    /** Short line shown on the card while the call is running. */
    fun runningSummary(call: ModelEvent.ToolCall): String

    /** Diff shown on the approval card before a write runs. */
    fun preview(call: ModelEvent.ToolCall): List<DiffLine>

    suspend fun execute(call: ModelEvent.ToolCall): ToolResult
}

/** Pulls a string value out of the small JSON objects used for tool arguments. */
fun argOf(args: String, key: String): String? {
    val m = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(args) ?: return null
    return m.groupValues[1]
        .replace("\\n", "\n")
        .replace("\\\"", "\"")
        .replace("\\\\", "\\")
}
