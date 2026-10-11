package com.aurora.agent.model

/** A folder the user picked. The agent is sandboxed to it. */
data class Workspace(
    val id: String,
    val name: String,
    /** Storage Access Framework tree URI with a persisted read/write grant. */
    val treeUri: String,
    val mode: PermissionMode = PermissionMode.ASK,
    val createdAt: Long = System.currentTimeMillis(),
)

/** Saved chat, shown in the history list. */
data class ChatSummary(
    val id: String,
    val title: String,
    val workspaceId: String?,
    val updatedAt: Long,
    val messageCount: Int,
    val projectId: String? = null,
    /** The lead chat, for a subagent's chat. */
    val parentId: String? = null,
)

/** One line of a workspace's activity log. */
data class AuditEntry(
    val time: Long,
    val tool: String,
    val args: String,
    val status: String,
    val summary: String,
)
