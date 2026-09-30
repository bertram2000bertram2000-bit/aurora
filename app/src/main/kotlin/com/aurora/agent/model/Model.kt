package com.aurora.agent.model

import java.util.UUID

fun newId(): String = UUID.randomUUID().toString().take(8)

enum class Role { USER, ASSISTANT }

enum class PermissionMode(val label: String, val blurb: String) {
    READ_ONLY("Read-only", "Reads only. Every change is blocked."),
    ASK("Ask", "Reads run freely. Edits and deletes ask first."),
    AUTO_EDIT("Auto-edit", "Edits run freely. Deletes and moves ask."),
    FULL_AUTO("Full auto", "Nothing asks. Still limited to the workspace.")
}

enum class ToolStatus { RUNNING, AWAITING_APPROVAL, DONE, ERROR, DENIED }

data class DiffLine(val kind: Kind, val text: String) {
    enum class Kind { ADD, REMOVE, CONTEXT }
}

/** One renderable piece of an assistant message. */
sealed interface Block {
    val id: String
}

data class ThinkingBlock(
    override val id: String,
    val text: String = "",
    val streaming: Boolean = true,
    val startedAt: Long,
    val durationMs: Long? = null,
) : Block

data class TextBlock(
    override val id: String,
    val text: String = "",
) : Block

data class ToolBlock(
    override val id: String,
    val name: String,
    val args: String,
    /** Tool calls from the same model response share a batch and render as one group. */
    val batch: Int,
    val status: ToolStatus = ToolStatus.RUNNING,
    val summary: String = "",
    val output: String = "",
    val diff: List<DiffLine> = emptyList(),
    val startedAt: Long,
    val durationMs: Long? = null,
) : Block

data class ChatMessage(
    val id: String,
    val role: Role,
    val blocks: List<Block> = emptyList(),
    /** User messages only. */
    val text: String = "",
    val attachments: List<Attachment> = emptyList(),
    /** True when this user message was injected mid-run as a steer. */
    val steer: Boolean = false,
)

data class QueuedSteer(
    val id: String,
    val text: String,
    val attachments: List<Attachment> = emptyList(),
)

data class ChatUiState(
    val messages: List<ChatMessage> = emptyList(),
    val running: Boolean = false,
    val queue: List<QueuedSteer> = emptyList(),
    val mode: PermissionMode = PermissionMode.ASK,
    val workspace: String = "demo-workspace",
    val model: ModelInfo = Catalog.default,
    /** Files attached to the message being written. */
    val draftAttachments: List<Attachment> = emptyList(),
    /** Bumped on every change so the list can follow streaming output. */
    val revision: Int = 0,
)

/** What a provider streams back for one model request. */
sealed interface ModelEvent {
    data class Thinking(val delta: String) : ModelEvent
    data class Text(val delta: String) : ModelEvent
    data class ToolCall(val id: String, val name: String, val args: String) : ModelEvent
}

data class ToolResult(
    val output: String,
    val isError: Boolean = false,
    val summary: String,
    val diff: List<DiffLine> = emptyList(),
)
