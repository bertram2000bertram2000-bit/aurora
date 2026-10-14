package com.aurora.agent.session

import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ErrorBlock
import com.aurora.agent.model.Role
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.model.ToolBlock

/**
 * A fingerprint of one model request: what a provider's prompt cache keys on. Two requests share a cached
 * prefix only if everything before the new part is byte-identical, so comparing the fingerprint of a request
 * that missed the cache with the one before it says *why* it missed: a changed system prompt, a changed tool
 * list, an earlier message that changed after it was sent, a model switch, a retry that left out reasoning,
 * or simply time (the provider's cache expired). If none of those changed, the miss was on the provider's
 * side (another server, eviction).
 *
 * Pure Kotlin: no Android types, so the host tests run it as is.
 */
data class RequestPrint(
    /** When the request was sent (ms since epoch). */
    val at: Long,
    val modelKey: String,
    val system: Long,
    val tools: Long,
    /** One hash per message of the conversation as sent, in order. */
    val messages: List<Long>,
    /** Short label per message, for the explanation ("your message", "tool result of edit_file", …). */
    val labels: List<String>,
    /** The request left out replayed reasoning (a retry after the provider refused it). */
    val compat: Boolean,
    /** How long the provider keeps the cache, in ms (5 min, or 1 h with the long lifetime on). */
    val ttlMs: Long,
    /**
     * The reasoning setting the request really went out with (the provider reports it after any refusal lowered it), or
     * null when unknown. Thinking on and off are different requests to the provider, even with the same messages.
     */
    val reasoning: String? = null,
    /** What the answering server looked like (see ModelEvent.Route), or null when unknown. */
    val route: String? = null,
    /**
     * Rough size of each part as sent, in characters: the system prompt and tools first, then one entry per message (a picture
     * counts as [PICTURE_CHARS]). Used to say where in the request the provider's cache stopped. Empty when unknown.
     */
    val sizes: List<Long> = emptyList(),
    /** The newest message is pictures a tool produced (sent to the model as a user turn of their own). */
    val endsWithPictures: Boolean = false,
)

/** Why a request read less from cache than the one before it. [kind] is stable for tests and logs. */
data class CacheMiss(val kind: String, val text: String, val at: Long)

object CachePrint {

    /** Below this many input tokens a miss is not worth explaining (some providers don't cache small prompts). */
    const val MIN_INPUT = 4_096

    /** What one picture weighs in [RequestPrint.sizes]: about 1,000 tokens, the most DeepSeek and most others charge for one. */
    const val PICTURE_CHARS = 4_000L

    fun of(
        history: List<ChatMessage>,
        systemPrompt: String,
        toolSignature: String,
        modelKey: String,
        at: Long,
        compat: Boolean,
        ttlMs: Long,
        memo: MutableMap<ChatMessage, Long>? = null,
    ): RequestPrint {
        val hashes = ArrayList<Long>(history.size)
        val labels = ArrayList<String>(history.size)
        val sizes = ArrayList<Long>(history.size + 1)
        sizes += (systemPrompt.length + toolSignature.length).toLong()
        for (m in history) {
            // Messages are immutable: one already hashed (same object) keeps its hash, so a long chat costs only its new part.
            hashes += if (memo != null && !compat) memo.getOrPut(m) { messageHash(m, false) } else messageHash(m, compat)
            labels += label(m)
            sizes += size(m)
        }
        if (memo != null && memo.size > history.size * 2 + 64) {
            val live = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ChatMessage, Boolean>()).apply { addAll(history) }
            memo.keys.retainAll(live)
        }
        val last = history.lastOrNull()
        val pictures = last != null && last.role == Role.ASSISTANT && last.blocks.any { it is ToolBlock && it.images.isNotEmpty() }
        return RequestPrint(at, modelKey, fnv(systemPrompt), fnv(toolSignature), hashes, labels, compat, ttlMs, sizes = sizes, endsWithPictures = pictures)
    }

    private val ID_PREFIX = Regex("^[A-Za-z]{1,16}[-_]")
    private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    /**
     * The form of a reply id without its unique part: "chatcmpl-" + 24 characters, a bare UUID, and so on. Two replies of the
     * same server must give the same shape, so only a leading word and its separator count as prefix. The random part after
     * it often starts with letters of its own ("chatcmpl-RG…", "chatcmpl-RN…"); counting those as prefix made every pair of
     * replies look like two different servers and blamed the gateway for misses it had not caused.
     */
    fun idShape(id: String): String {
        if (UUID.matches(id)) return "uuid"
        val prefix = ID_PREFIX.find(id)?.value.orEmpty()
        val rest = id.substring(prefix.length)
        return prefix + if (UUID.matches(rest)) "uuid" else "#${rest.length}"
    }

    /** About how many characters [m] adds to a request. */
    private fun size(m: ChatMessage): Long {
        var n = m.text.length.toLong() + (m.note?.length ?: 0) + (m.compact?.length ?: 0) + (m.reasoningContent?.length ?: 0)
        n += m.attachments.size * PICTURE_CHARS
        for (b in m.blocks) {
            n += when (b) {
                is TextBlock -> b.text.length.toLong()
                is ToolBlock -> b.args.length.toLong() + minOf(b.output.length, 60_000) + (b.trailer?.length ?: 0) + b.images.size * PICTURE_CHARS
                else -> 0L
            }
        }
        return n
    }

    /**
     * Where the provider's cache stopped, from the share of the input it read: "inside the system prompt and tools", or the
     * message it fell in. Null when the sizes are unknown.
     */
    fun stopPoint(p: RequestPrint, input: Int, cached: Int): String? {
        if (p.sizes.isEmpty() || input <= 0) return null
        val total = p.sizes.sum().toDouble()
        val target = total * cached / input
        var sum = 0.0
        for ((i, s) in p.sizes.withIndex()) {
            sum += s
            if (sum >= target) {
                return if (i == 0) "inside the system prompt and tools, before your first message"
                else "at about message $i of ${p.sizes.size - 1} (${p.labels.getOrNull(i - 1) ?: "a message"})"
            }
        }
        return null
    }

    /**
     * Everything about a message that reaches the model. Display-only fields (durations, diffs, job state, the
     * undo flag) are left out on purpose: they may change without the request changing.
     */
    fun messageHash(m: ChatMessage, compat: Boolean = false): Long {
        val sb = StringBuilder()
        sb.append(m.role.name).append('\u0001').append(m.text).append('\u0001').append(m.note.orEmpty())
        m.compact?.let { sb.append("\u0005").append(it) }
        m.attachments.forEach { sb.append('\u0002').append(it.uri).append('|').append(it.name).append('|').append(it.kind.name) }
        if (!compat) sb.append('\u0003').append(m.reasoningDetails.orEmpty()).append('\u0006').append(m.reasoningContent.orEmpty())
        for (b in m.blocks) {
            if (compat && b is ThinkingBlock) continue
            sb.append('\u0004')
            when (b) {
                is TextBlock -> sb.append("T:").append(b.text.trim())
                is ThinkingBlock -> sb.append("R:").append(b.text).append('|').append(b.signature.orEmpty()).append('|').append(b.redacted.orEmpty())
                is ToolBlock -> {
                    sb.append("C:").append(b.id).append('|').append(b.name).append('|').append(b.args)
                        .append('|').append(b.status.name).append('|').append(b.output).append('|').append(b.trailer.orEmpty())
                    if (b.output.isBlank()) sb.append('|').append(b.summary)
                    b.images.forEach { sb.append("|I:").append(it.uri) }
                }
                is ErrorBlock -> Unit
            }
        }
        return fnv(sb)
    }

    private fun label(m: ChatMessage): String = when {
        m.compact != null -> "the compaction summary"
        m.role == Role.USER && m.text.isBlank() && m.attachments.isEmpty() -> "a note from Aurora"
        m.role == Role.USER -> "your message"
        else -> {
            val tools = m.blocks.filterIsInstance<ToolBlock>().map { it.name }.distinct()
            if (tools.isEmpty()) "a reply" else "the reply with " + tools.take(3).joinToString(", ") + (if (tools.size > 3) "…" else "") + " (and its results)"
        }
    }

    /**
     * Explains a cache miss of [now] against the request before it, or returns null when there is nothing to
     * explain: the first request of a chat, a small prompt, or a request that read most of its input from cache.
     * [prevCachedOrWritten] says whether the previous request read from or wrote to the cache at all (a provider
     * that never caches has no misses to explain).
     */
    fun diagnose(
        prev: RequestPrint?,
        prevCachedOrWritten: Boolean,
        now: RequestPrint,
        input: Int,
        cached: Int,
    ): CacheMiss? {
        val miss = cause(prev, prevCachedOrWritten, now, input, cached) ?: return null
        // Where the cache stopped and whether new tool pictures led into the request: what the next diagnosis needs.
        val where = stopPoint(now, input, cached)?.let { " The cache stopped $it." } ?: ""
        val pics = if (now.endsWithPictures) " This request ended with new pictures from a tool." else ""
        return if (miss.kind in setOf("route", "provider", "expired")) miss.copy(text = miss.text + where + pics) else miss
    }

    private fun cause(
        prev: RequestPrint?,
        prevCachedOrWritten: Boolean,
        now: RequestPrint,
        input: Int,
        cached: Int,
    ): CacheMiss? {
        if (prev == null || !prevCachedOrWritten) return null
        if (input < MIN_INPUT) return null
        if (cached * 2 >= input) return null
        val at = now.at

        if (prev.modelKey != now.modelKey) {
            return CacheMiss("model", "The model changed (${prev.modelKey} → ${now.modelKey}). Every model has its own cache.", at)
        }
        if (prev.system != now.system) {
            return CacheMiss(
                "system",
                "The system prompt changed since the last request (your prompt, project instructions, AGENTS.md, plugins or connectors). " +
                    "It comes first in every request, so nothing after it could be read from cache.",
                at,
            )
        }
        if (prev.tools != now.tools) {
            return CacheMiss(
                "tools",
                "The list of tools changed since the last request (a plugin, connector or setting added or removed one). " +
                    "Tools come first in the request, so nothing after them could be read from cache.",
                at,
            )
        }
        if (prev.compat != now.compat) {
            return CacheMiss(
                "compat",
                "This request was a retry without the model's earlier reasoning (the provider refused it the first time), so it differs from the cached one.",
                at,
            )
        }
        if (prev.reasoning != null && now.reasoning != null && prev.reasoning != now.reasoning) {
            return CacheMiss(
                "reasoning",
                "The request went out with a different reasoning setting than the one before (${prev.reasoning} → ${now.reasoning}). " +
                    "The provider refused the level on one of them and Aurora retried it lower; thinking on and off are different " +
                    "requests, so they don't share a cache. Aurora now keeps the lowered level for the rest of the chat.",
                at,
            )
        }
        val shared = minOf(prev.messages.size, now.messages.size)
        for (i in 0 until shared) {
            if (prev.messages[i] != now.messages[i]) {
                val what = now.labels.getOrNull(i) ?: "a message"
                return CacheMiss(
                    "message",
                    "Message ${i + 1} of ${now.messages.size} ($what) changed after it had been sent, so the cache could only be used up to it. " +
                        "This is a bug in Aurora; the Debug log has the details.",
                    at,
                )
            }
        }
        if (now.messages.size < prev.messages.size) {
            return CacheMiss("rewind", "The chat was rewound or a reply was retried, so the request is shorter than the cached one.", at)
        }
        if (prev.route != null && now.route != null && prev.route != now.route) {
            return CacheMiss(
                "route",
                "This request was answered by a different upstream server than the one before: its reply looks different " +
                    "(${prev.route} → ${now.route}). That server didn't have this chat in its cache. Gateways such as OpenCode Go " +
                    "spread one model over several upstream providers with separate caches; Aurora sends the session header that " +
                    "asks the gateway to stay on one, but the gateway decides. Nothing in Aurora's request changed.",
                at,
            )
        }
        val gap = now.at - prev.at
        if (gap > now.ttlMs) {
            return CacheMiss(
                "expired",
                "${minutes(gap)} passed since the previous request, and the provider keeps its cache for about ${minutes(now.ttlMs)}. " +
                    "Long approvals, long tool runs and pauses let it expire.",
                at,
            )
        }
        return CacheMiss(
            "provider",
            "Aurora's request is identical up to the new part (model, reasoning setting, system prompt, tools and every earlier message " +
                "were compared), so this miss is on the provider's side: the request was probably served by another server, or the cache " +
                "was evicted early. Aurora pins the chat to one route where the provider allows it, but a gateway decides in the end.",
            at,
        )
    }

    private fun minutes(ms: Long): String {
        val m = ms / 60_000.0
        return when {
            m < 1.0 -> "${ms / 1000} s"
            m < 90.0 -> "${"%.0f".format(m)} min"
            else -> "${"%.1f".format(m / 60.0)} h"
        }
    }

    /** 64-bit FNV-1a: fast, stable across runs and devices, and plenty for telling two prompts apart. */
    fun fnv(s: CharSequence): Long {
        var h = -0x340d631b7bdddcdbL
        for (i in 0 until s.length) {
            val c = s[i].code
            h = h xor (c and 0xff).toLong()
            h *= 0x100000001b3L
            h = h xor (c ushr 8).toLong()
            h *= 0x100000001b3L
        }
        return h
    }
}
