package com.aurora.agent.provider

import com.aurora.agent.model.Attachment
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.Modality
import com.aurora.agent.model.Role
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.ToolStatus
import com.aurora.agent.model.formatBytes

sealed interface Part {
    data class Text(val text: String) : Part
    data class File(val attachment: Attachment) : Part
}

/** Provider-neutral conversation, already shaped the way every API requires. */
sealed interface Entry {
    data class User(val parts: List<Part>) : Entry

    data class Assistant(
        val text: String,
        /** Signed thinking to replay; only kept for the same model, and only before tool calls. */
        val thinking: List<ThinkingBlock>,
        val toolCalls: List<ToolBlock>,
        val reasoningDetails: String?,
        /** Plain `reasoning_content` to replay (Chat Completions); only for the same model, on every reply. */
        val reasoningContent: String? = null,
    ) : Entry

    /** Always directly follows the Assistant entry whose calls it answers. */
    data class ToolResults(val results: List<ToolBlock>) : Entry
}

private const val MAX_RESULT_CHARS = 60_000

/**
 * Converts the chat into alternating user/assistant entries: consecutive user messages are merged
 * (a steer right after tool results joins them), empty messages are dropped, the conversation starts
 * with the user, and every tool call gets exactly one result. When the request carries no tools,
 * earlier tool activity is folded into plain text, because APIs reject tool history without tools.
 */
fun toEntries(
    history: List<ChatMessage>,
    modelKey: String,
    withTools: Boolean,
    imageInput: Boolean = true,
    pdfInput: Boolean = true,
): List<Entry> {
    val out = mutableListOf<Entry>()
    // After /compact the model gets the handover summary in place of everything before it.
    val from = com.aurora.agent.model.lastCompactIndex(history)
    for ((index, m) in history.withIndex()) {
        if (index < from) continue
        if (m.compact != null) {
            out += Entry.User(listOf(Part.Text(com.aurora.agent.model.compactIntro(m.compact))))
            continue
        }
        if (m.role == Role.USER) {
            val parts = mutableListOf<Part>()
            m.note?.let { parts += Part.Text(it) }
            m.attachments.forEach { parts += attachmentPart(it, pdfInput, withTools) }
            if (m.text.isNotBlank()) parts += Part.Text(m.text)
            if (parts.isEmpty()) continue
            val last = out.lastOrNull()
            if (last is Entry.User) out[out.lastIndex] = Entry.User(last.parts + parts) else out += Entry.User(parts)
            continue
        }

        val sameModel = m.modelKey == modelKey
        var text = m.blocks.filterIsInstance<TextBlock>().joinToString("\n\n") { it.text.trim() }.trim()
        val calls = m.blocks.filterIsInstance<ToolBlock>()
        if (!withTools && calls.isNotEmpty()) {
            val log = calls.joinToString("\n") { "[${it.name}: ${it.summary}]" }
            text = if (text.isEmpty()) log else "$text\n\n$log"
        }
        val toolCalls = if (withTools) calls else emptyList()
        if (text.isEmpty() && toolCalls.isEmpty()) continue
        val thinking = if (sameModel && toolCalls.isNotEmpty()) {
            m.blocks.filterIsInstance<ThinkingBlock>().filter { it.signature != null || it.redacted != null }
        } else {
            emptyList()
        }
        val entry = Entry.Assistant(
            text, thinking, toolCalls,
            if (sameModel && toolCalls.isNotEmpty()) m.reasoningDetails else null,
            // DeepSeek: "the reasoning_content must be fully passed back in all subsequent requests", replies without tool calls included.
            if (sameModel) m.reasoningContent?.takeIf { it.isNotEmpty() } else null,
        )

        val last = out.lastOrNull()
        if (last is Entry.Assistant && last.toolCalls.isEmpty()) {
            val merged = listOf(last.text, entry.text).filter { it.isNotEmpty() }.joinToString("\n\n")
            val reasoning = listOfNotNull(last.reasoningContent, entry.reasoningContent).joinToString("\n\n").ifEmpty { null }
            out[out.lastIndex] = entry.copy(text = merged, reasoningContent = reasoning)
        } else {
            out += entry
        }
        if (toolCalls.isNotEmpty()) {
            out += Entry.ToolResults(toolCalls)
            // Tool results are text in every API, so pictures a tool produced follow as a user turn
            // (Anthropic merges it into the same turn as the results). Never changes afterwards, so
            // the prefix stays cacheable. Models without image input get a note instead.
            val pictured = toolCalls.filter { it.status == ToolStatus.DONE }
                .map { b -> b.copy(images = b.images.filter { imageExists(it) }) }
                .filter { it.images.isNotEmpty() }
            if (pictured.isNotEmpty()) {
                val parts = ArrayList<Part>()
                pictured.forEach { b ->
                    if (imageInput) {
                        parts += Part.Text("[Images from ${b.name} (${b.summary}), in order: " + b.images.joinToString { it.name } + "]")
                        b.images.forEach { parts += Part.File(it) }
                    } else {
                        parts += Part.Text("[${b.name} produced ${b.images.size} image(s), but this model can't see images.]")
                    }
                }
                out += Entry.User(parts)
            }
        }
    }
    while (out.isNotEmpty() && out.first() !is Entry.User) out.removeAt(0)
    return out
}

/** What the model is told a tool call produced, and whether it failed. */
fun toolResultText(b: ToolBlock): Pair<String, Boolean> {
    val (text, isError) = when (b.status) {
        ToolStatus.DONE -> b.output.ifBlank { b.summary.ifBlank { "Done." } } to false
        ToolStatus.DENIED -> b.output.ifBlank { "The user denied this action." } to true
        ToolStatus.ERROR -> b.output.ifBlank { b.summary.ifBlank { "Failed." } } to true
        ToolStatus.BACKGROUND -> b.output to false
        ToolStatus.RUNNING, ToolStatus.AWAITING_APPROVAL -> "Cancelled by the user." to true
    }
    // Never changes after the call finishes (an undo is reported in the next user turn instead),
    // so the conversation prefix stays byte-identical and cacheable.
    val clipped = if (text.length > MAX_RESULT_CHARS) text.take(MAX_RESULT_CHARS) + "\n… output truncated" else text
    val trailer = b.trailer
    return (if (trailer.isNullOrBlank()) clipped else clipped + "\n\n" + trailer) to isError
}

/** Emit a ToolCallProgress roughly every this many characters of streamed arguments. */
internal const val PROGRESS_STEP = 1536

/** True when [model] accepts images (unknown capabilities count as yes, as for attachments). */
fun acceptsImages(model: com.aurora.agent.model.ModelInfo): Boolean =
    model.inputs?.contains(com.aurora.agent.model.Modality.IMAGE) ?: true

/** True when [model] reads PDF files natively (unknown capabilities count as yes, as for images). */
fun acceptsPdf(model: com.aurora.agent.model.ModelInfo): Boolean =
    model.inputs?.contains(Modality.PDF) ?: true

/**
 * What the model is sent for an attached file. A file the model reads natively goes as it is: text, pictures, and PDFs when
 * the model takes them. Anything else (archives, documents, unknown types, PDFs for a model without PDF input) is named in a
 * line that points to read_attachment, which opens it with the app's own readers. So no file type is a dead end for any model.
 */
internal fun attachmentPart(a: Attachment, pdfInput: Boolean, withTools: Boolean): Part {
    val native = when (a.kind) {
        AttachmentKind.OTHER -> false
        AttachmentKind.PDF -> pdfInput
        else -> true
    }
    if (native) return Part.File(a)
    val size = formatBytes(a.sizeBytes)
    if (!withTools) {
        return Part.Text("[Attached file: ${a.name} (${a.mime}, $size). This model can't read the file directly, and tools are off here, so its contents aren't available.]")
    }
    return Part.Text(
        "[Attached file: ${a.name} (${a.mime}, $size). This model can't read the file directly. Call read_attachment with name " +
            "\"${a.name}\" to open it: archives list their entries, documents come out as text, PDFs come out as page pictures.]",
    )
}

/** A tool image whose file was deleted is left out rather than failing the whole request. */
private fun imageExists(a: Attachment): Boolean {
    if (!a.uri.startsWith("file:")) return true
    val path = android.net.Uri.parse(a.uri).path ?: return false
    return java.io.File(path).exists()
}
