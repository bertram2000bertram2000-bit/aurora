package com.aurora.agent.provider

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** One limit a provider reported: how much of something is left, out of how much, until when. */
data class LimitEntry(val kind: String, val limit: Long?, val remaining: Long?, val reset: String?)

/** The rate-limit state a provider reported with its latest response. */
data class LimitSnapshot(val time: Long, val entries: List<LimitEntry>, val raw: Map<String, String>) {
    /** "52/60 req · 79K/80K tok", or null when the provider sends no limits. */
    fun summary(): String? {
        val parts = entries.filter { it.remaining != null }.map { e ->
            val left = compact(e.remaining!!)
            val of = e.limit?.let { "/" + compact(it) } ?: ""
            "$left$of ${e.kind}"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun compact(n: Long): String = when {
        n >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0).replace(".0M", "M")
        n >= 10_000 -> "${n / 1000}K"
        else -> n.toString()
    }
}

/**
 * Rate limits from response headers, per provider host. OpenAI-style (x-ratelimit-*), Anthropic
 * (anthropic-ratelimit-*) and OpenRouter-style headers are understood; anything else that looks like
 * a limit is kept raw so the usage screen can still show it.
 */
object RateLimits {
    private val byHost = ConcurrentHashMap<String, LimitSnapshot>()

    fun latest(host: String?): LimitSnapshot? = host?.let { byHost[it] }

    fun all(): Map<String, LimitSnapshot> = HashMap(byHost)

    fun hostOf(url: String): String? = runCatching { URL(url).host }.getOrNull()

    /** Reads the limit headers of a response. */
    fun record(url: String, conn: HttpURLConnection) {
        val host = hostOf(url) ?: return
        val raw = LinkedHashMap<String, String>()
        conn.headerFields?.forEach { (k, v) ->
            val key = k?.lowercase() ?: return@forEach
            if ((key.contains("ratelimit") || key.contains("rate-limit") || key.contains("quota") || key == "retry-after") && !v.isNullOrEmpty()) {
                raw[key] = v.first()
            }
        }
        if (raw.isEmpty()) return
        byHost[host] = parse(raw)
    }

    internal fun parse(raw: Map<String, String>, time: Long = System.currentTimeMillis()): LimitSnapshot {
        fun num(k: String) = raw[k]?.trim()?.toDoubleOrNull()?.toLong()
        val entries = ArrayList<LimitEntry>()
        // OpenAI and most OpenAI-compatible servers
        for ((kind, suffix) in listOf("req" to "requests", "tok" to "tokens")) {
            val limit = num("x-ratelimit-limit-$suffix")
            val rem = num("x-ratelimit-remaining-$suffix")
            if (limit != null || rem != null) entries += LimitEntry(kind, limit, rem, raw["x-ratelimit-reset-$suffix"])
        }
        // Anthropic (also used by Anthropic-format gateways)
        for ((kind, part) in listOf("req" to "requests", "tok" to "tokens", "in tok" to "input-tokens", "out tok" to "output-tokens")) {
            val limit = num("anthropic-ratelimit-$part-limit")
            val rem = num("anthropic-ratelimit-$part-remaining")
            if (limit != null || rem != null) entries += LimitEntry(kind, limit, rem, raw["anthropic-ratelimit-$part-reset"])
        }
        // OpenRouter and generic single-bucket limits
        if (entries.isEmpty()) {
            val limit = num("x-ratelimit-limit")
            val rem = num("x-ratelimit-remaining")
            if (limit != null || rem != null) entries += LimitEntry("req", limit, rem, raw["x-ratelimit-reset"])
        }
        return LimitSnapshot(time, entries, raw)
    }
}
