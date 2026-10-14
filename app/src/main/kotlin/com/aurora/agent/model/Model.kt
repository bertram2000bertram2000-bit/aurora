package com.aurora.agent.model

import java.util.UUID

fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(10)

enum class Role { USER, ASSISTANT }

enum class PermissionMode(val label: String, val blurb: String) {
    READ_ONLY("Read-only", "Reads only. Every change is blocked."),
    ASK("Ask", "Reads run freely. Edits and deletes ask first."),
    AUTO_EDIT("Auto-edit", "Edits and ordinary commands run freely. Deletes, moves and risky commands ask."),
    FULL_AUTO("Full auto", "Nothing asks. Still limited to the workspace.")
}

enum class ToolStatus { RUNNING, AWAITING_APPROVAL, DONE, ERROR, DENIED, BACKGROUND }

data class DiffLine(val kind: Kind, val text: String) {
    enum class Kind { ADD, REMOVE, CONTEXT, GAP }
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
    /** Anthropic signature; required to send the block back during tool use. */
    val signature: String? = null,
    /** Anthropic redacted_thinking payload (encrypted, not displayable). */
    val redacted: String? = null,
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
    /** Set when the change can be reverted from the card. */
    val undoId: String? = null,
    val undone: Boolean = false,
    /** Gemini thought signature, which must be sent back with the call. */
    val signature: String? = null,
    /** Background job this call became, if any. Display only; the model's result never changes. */
    val jobId: String? = null,
    /** "running", "done", "failed" or "stopped" for background jobs. */
    val jobState: String? = null,
    /** True for a command running detached in Termux: it survives Aurora being closed and is picked up again on reopening. */
    val durable: Boolean = false,
    /** Final output of the background job, shown on the card. */
    val jobOutput: String? = null,
    /** Chat id of the subagent this call started, so it can be opened. */
    val agentChatId: String? = null,
    /** "artifactId@version" for artifact calls, so the card can show what was made. */
    val artifactRef: String? = null,
    /** A [GeoMap] as JSON, for location tools: shown as a map in the chat. */
    val map: String? = null,
    /** Pictures the call produced (satellite views, street photos…): shown on the card and given to vision models. */
    val images: List<Attachment> = emptyList(),
    /** Files the call shared with the user (show_file): shown as embeds under the card. */
    val files: List<Attachment> = emptyList(),
    /**
     * Notes from Aurora that arrived while this call ran (a background job finished), sent to the model after the
     * call's result. Riding inside the tool result keeps the next turn a pure tool-result turn: a separate text
     * message there would make Anthropic drop the earlier reasoning and miss the cache. Not shown on the card.
     */
    val trailer: String? = null,
) : Block

/** A request that failed: bad key, network error, rejected file. Shown as a red card. */
data class ErrorBlock(
    override val id: String,
    val message: String,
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
    /** Assistant messages: "provider|model" that produced it. Thinking is only replayed to the same model. */
    val modelKey: String? = null,
    /** Assistant messages from OpenRouter: raw reasoning_details, replayed during tool use. */
    val reasoningDetails: String? = null,
    /**
     * Assistant messages from Chat Completions servers that stream `reasoning_content` (DeepSeek and others): the model's
     * reasoning exactly as it arrived, kept even when thinking is hidden. Sent back on later requests to the same model:
     * DeepSeek's thinking mode with tools requires it, and refuses (or rebuilds) a history that leaves it out, which
     * changes the request every other step and loses the prompt cache.
     */
    val reasoningContent: String? = null,
    /** User messages: context for the model that isn't shown in the bubble (e.g. "the user undid X"). */
    val note: String? = null,
    /** Assistant messages: token usage of the request that produced it. */
    val usage: Usage? = null,
    /**
     * Set on the marker /compact leaves: the handover summary of everything before it. From here on the model gets this
     * summary instead of the earlier messages (they stay visible in the chat, but are no longer sent).
     */
    val compact: String? = null,
)

/** How the handover summary reaches the model after /compact. Fixed text around the summary, so it stays cacheable. */
fun compactIntro(summary: String): String =
    "[Note from Aurora: the earlier part of this conversation was compacted to free up context. Below is the handover " +
        "summary you wrote of everything before this point; the original messages are no longer available to you. " +
        "Continue the work from it. If something you need is missing, ask the user or look it up again (files, " +
        "search_chats) rather than guessing.]\n\n" + summary.trim()

/** Index of the newest compaction marker in [messages], or -1. */
fun lastCompactIndex(messages: List<ChatMessage>): Int = messages.indexOfLast { it.compact != null }

/** Token counts for one model request. [input] includes cached tokens. */
data class Usage(
    val input: Int,
    val cached: Int,
    val cacheWrite: Int,
    val output: Int,
    /** US dollars. Reported by the provider when it can (OpenRouter), otherwise estimated from list prices. */
    val cost: Double? = null,
    val costEstimated: Boolean = false,
    /** Covered by a flat subscription (ClinePass): no per-token charge. */
    val subscription: Boolean = false,
    /** What the provider said was left right after this request, e.g. "52/60 req · 79K/80K tok". */
    val limits: String? = null,
) {
    /** Input tokens billed at the full rate. */
    val uncached: Int get() = (input - cached - cacheWrite).coerceAtLeast(0)

    val cachedPercent: Int get() = if (input <= 0) 0 else (cached * 100L / input).toInt()
}

data class QueuedSteer(
    val id: String,
    val text: String,
    val attachments: List<Attachment> = emptyList(),
)

data class ChatUiState(
    val chatId: String = newId(),
    /** Parent chat when this chat is a subagent's. */
    val parentChatId: String? = null,
    /** Project this chat belongs to: its folder, prompts, model and subagent rules apply. */
    val projectId: String? = null,
    /** Workspace this chat is sandboxed to; null for a plain chat. */
    val workspaceId: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val running: Boolean = false,
    val queue: List<QueuedSteer> = emptyList(),
    /** Files attached to the message being written. */
    val draftAttachments: List<Attachment> = emptyList(),
    /** Shown above the composer while a failed request is being retried, e.g. "Rate limited · retrying in 5 s (1/3)". */
    val retryStatus: String? = null,
    /** Model this chat uses instead of the app-wide selection (subagents, or picked in a subagent chat). */
    val modelOverride: ModelInfo? = null,
    /** Permission mode this chat uses instead of its workspace's; the mode chip sets it for this chat only. */
    val permissionMode: PermissionMode? = null,
    /** Reasoning level this chat uses instead of the app-wide default; the chip sets it for this chat only. */
    val reasoningOverride: ReasoningLevel? = null,
    /** One-off message from the app shown above the composer (e.g. what a rewind restored). */
    val notice: String? = null,
    /** Why the last request read much less from the prompt cache than the one before it (see CachePrint), if it did. */
    val cacheNote: String? = null,
    val cacheNoteAt: Long = 0L,
    /** Bumped on every change so the list can follow streaming output. */
    val revision: Int = 0,
)

/** What a provider streams back for one model request. */
sealed interface ModelEvent {
    data class Thinking(val delta: String) : ModelEvent
    data class ThinkingSignature(val signature: String) : ModelEvent
    data class RedactedThinking(val data: String) : ModelEvent
    data class ReasoningDetails(val json: String) : ModelEvent
    /** The whole `reasoning_content` of the reply, emitted once at the end (see [ChatMessage.reasoningContent]). */
    data class ReasoningContent(val text: String) : ModelEvent
    /**
     * The reasoning setting the request actually went out with, after any refusal lowered it. Emitted before [Usage], so the
     * cache check compares what was really sent: a lowered level changes the request the provider caches.
     */
    data class ReasoningSent(val plan: String) : ModelEvent
    /**
     * What the answering server looks like from outside (the shape of its usage report, its model name, the form of its reply
     * id). Gateways spread a model over several upstream servers with separate caches; a change here says the request went to
     * another one. Emitted before [Usage].
     */
    data class Route(val signature: String) : ModelEvent
    data class Text(val delta: String) : ModelEvent
    data class ToolCall(val id: String, val name: String, val args: String, val signature: String? = null) : ModelEvent
    data class Usage(val usage: com.aurora.agent.model.Usage) : ModelEvent
    /** A tool call's arguments are still streaming in (large ones, like an artifact, take a while). */
    data class ToolCallProgress(val index: Int, val name: String, val chars: Int) : ModelEvent
    /** The reply stopped because it hit the output token limit. */
    data object Truncated : ModelEvent
}

data class ToolResult(
    val output: String,
    val isError: Boolean = false,
    val summary: String,
    val diff: List<DiffLine> = emptyList(),
    val undoId: String? = null,
    /** "artifactId@version" when the call created or changed an artifact. */
    val artifactRef: String? = null,
    /** A [GeoMap] as JSON when the call has something to show on a map. */
    val map: String? = null,
    /** Pictures for the model to look at (sent as images when the model reads images). */
    val images: List<Attachment> = emptyList(),
    /** Files to show the user as embeds in the chat (any type; pictures show as previews). */
    val files: List<Attachment> = emptyList(),
)

fun modelKeyOf(m: ModelInfo): String = m.providerId + "|" + m.id
