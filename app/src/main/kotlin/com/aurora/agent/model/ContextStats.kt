package com.aurora.agent.model


/** How full the context ring is: green-blue while there is room, amber when it is getting full, red when nearly out. */
enum class ContextLevel { OK, WARM, HOT }

/** One model request of a chat, as listed in the context sheet. */
data class RequestLine(
    val input: Int,
    val cached: Int,
    val cacheWrite: Int,
    val output: Int,
    val cost: Double?,
    val costEstimated: Boolean,
    /** Model id without its vendor prefix, for chats where the model changed along the way. */
    val model: String?,
) {
    val cachedPercent: Int get() = if (input <= 0) 0 else (cached * 100L / input).toInt()
}

/**
 * What the context ring and its sheet show for one chat: how much of the model's context window is in use and what the
 * chat has cost so far. Plain Kotlin on purpose, so it is tested on a computer (backend-tests/context).
 *
 * The fill is not guessed from the text. A provider reports the size of every request it receives, so the last request's
 * input plus the reply it produced is exactly what the next request starts from. After a rewind the last remaining
 * reply decides, so the ring goes back down with the chat.
 */
data class ContextStats(
    /** The model's context size in tokens; null when the provider did not report one. */
    val window: Int?,
    /** Tokens the next request starts from: the last request's input plus the reply it produced. */
    val used: Int,
    val lastInput: Int,
    val lastCached: Int,
    val lastCacheWrite: Int,
    val lastOutput: Int,
    val requests: Int,
    val inputTotal: Long,
    val cachedTotal: Long,
    val cacheWriteTotal: Long,
    val outputTotal: Long,
    /** Sum of the requests that have a cost; null when none has one. */
    val cost: Double?,
    /** True when any priced request was estimated from list prices instead of reported by the provider. */
    val costEstimated: Boolean,
    /** True when a request ran on a flat subscription, so [cost] is what the tokens would have cost per token. */
    val subscription: Boolean,
    /** What the cache saved against paying full input price, at the current model's prices; null without a price. */
    val savedUsd: Double?,
    /** Newest first. */
    val recent: List<RequestLine>,
) {
    /** True once a request has reported its input size. Without it there is nothing to show. */
    val known: Boolean get() = lastInput > 0

    /** Used share of the window, 0..1; null when the window or the usage is unknown. */
    val fraction: Double?
        get() {
            val w = window
            return if (w == null || w <= 0 || !known) null else (used.toDouble() / w).coerceIn(0.0, 1.0)
        }

    val free: Int? get() = window?.let { (it - used).coerceAtLeast(0) }

    val level: ContextLevel
        get() {
            val f = fraction ?: return ContextLevel.OK
            return when {
                f >= HOT_AT -> ContextLevel.HOT
                f >= WARM_AT -> ContextLevel.WARM
                else -> ContextLevel.OK
            }
        }

    /** Input tokens of the last request that were billed at the full rate. */
    val lastUncached: Int get() = (lastInput - lastCached - lastCacheWrite).coerceAtLeast(0)

    /** Share of all input tokens in this chat that came from the provider's cache. */
    val cacheHitPercent: Int get() = if (inputTotal <= 0) 0 else (cachedTotal * 100 / inputTotal).toInt()

    val lastCachePercent: Int get() = if (lastInput <= 0) 0 else (lastCached * 100L / lastInput).toInt()

    /** True when the recent requests came from more than one model. */
    val mixedModels: Boolean get() = recent.mapNotNull { it.model }.distinct().size > 1

    companion object {
        const val WARM_AT = 0.60
        const val HOT_AT = 0.85
    }
}

/**
 * Builds the stats for a chat from its messages. [model] is the model the chat uses now: it gives the window size and the
 * prices for the cache saving. Requests made by an earlier model still count in the totals.
 */
fun contextStatsOf(messages: List<ChatMessage>, model: ModelInfo?, recentLimit: Int = 12): ContextStats {
    val withUsage = messages.filter { it.role == Role.ASSISTANT && it.usage != null }
    val lastMsg = withUsage.lastOrNull()
    // Right after /compact the last request is the one that wrote the summary; the next request starts from the summary
    // instead, so the fill is its size (estimated at about 4 characters per token until the next reply reports it).
    val compacted = lastMsg?.compact
    val last = if (compacted != null) {
        val est = (compactIntro(compacted).length / 4).coerceAtLeast(1)
        Usage(input = est, cached = 0, cacheWrite = 0, output = 0)
    } else lastMsg?.usage

    var input = 0L
    var cached = 0L
    var written = 0L
    var output = 0L
    var cost = 0.0
    var anyCost = false
    var anyEstimated = false
    var subscription = false
    for (m in withUsage) {
        val u = m.usage ?: continue
        input += u.input
        cached += u.cached
        written += u.cacheWrite
        output += u.output
        if (u.cost != null) {
            cost += u.cost
            anyCost = true
            if (u.costEstimated) anyEstimated = true
        }
        if (u.subscription) subscription = true
    }

    return ContextStats(
        window = model?.contextTokens?.takeIf { it > 0 },
        used = if (last == null) 0 else last.input + last.output,
        lastInput = last?.input ?: 0,
        lastCached = last?.cached ?: 0,
        lastCacheWrite = last?.cacheWrite ?: 0,
        lastOutput = last?.output ?: 0,
        requests = withUsage.size,
        inputTotal = input,
        cachedTotal = cached,
        cacheWriteTotal = written,
        outputTotal = output,
        cost = if (anyCost) cost else null,
        costEstimated = anyEstimated,
        subscription = subscription,
        savedUsd = cacheSaving(withUsage, model),
        recent = withUsage.takeLast(recentLimit).reversed().map { m ->
            val u = m.usage!!
            RequestLine(
                input = u.input,
                cached = u.cached,
                cacheWrite = u.cacheWrite,
                output = u.output,
                cost = u.cost,
                costEstimated = u.costEstimated,
                model = m.modelKey?.substringAfter('|')?.substringAfterLast('/')?.ifBlank { null },
            )
        },
    )
}

/**
 * Dollars the cache saved: each cached token costs the cache-read price instead of the full input price. Only requests
 * made by [model] are counted, because only its prices are known. Null when the model has no price.
 */
private fun cacheSaving(messages: List<ChatMessage>, model: ModelInfo?): Double? {
    if (model == null) return null
    val subscription = isSubscriptionModel(model)
    val inP = (if (subscription) model.refInputPerM else model.inputPerM)?.takeIf { it > 0.0 } ?: return null
    val readP = (if (subscription) model.refCacheReadPerM else model.cacheReadPerM) ?: (inP * 0.1)
    val key = modelKeyOf(model)
    var cachedTokens = 0L
    for (m in messages) {
        if (m.modelKey == key) cachedTokens += m.usage?.cached ?: 0
    }
    return (cachedTokens * (inP - readP).coerceAtLeast(0.0)) / 1_000_000.0
}
