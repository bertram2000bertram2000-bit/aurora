package com.aurora.agent.data

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// ------------------------------------------------------------------ aggregation

enum class Period(val label: String, val buckets: Int, val previousLabel: String) {
    DAY("Today", 24, "yesterday"),
    WEEK("7 days", 7, "previous 7 days"),
    MONTH("30 days", 30, "previous 30 days"),
}

private const val DAY_MS = 86_400_000L

/** Local midnight at the start of the period. */
fun periodStart(p: Period, now: Long = System.currentTimeMillis()): Long {
    val c = Calendar.getInstance()
    c.timeInMillis = now
    c.set(Calendar.HOUR_OF_DAY, 0)
    c.set(Calendar.MINUTE, 0)
    c.set(Calendar.SECOND, 0)
    c.set(Calendar.MILLISECOND, 0)
    when (p) {
        Period.DAY -> Unit
        Period.WEEK -> c.add(Calendar.DAY_OF_YEAR, -6)
        Period.MONTH -> c.add(Calendar.DAY_OF_YEAR, -29)
    }
    return c.timeInMillis
}

data class ProviderShare(val providerId: String, val name: String, val cost: Double, val tokens: Long, val requests: Int, val models: Int)

data class ModelShare(val name: String, val provider: String, val providerId: String, val cost: Double, val tokens: Long, val requests: Int)

data class Summary(
    val records: List<UsageRecord>,
    val cost: Double,
    val anyEstimated: Boolean,
    val requests: Int,
    val input: Long,
    val cached: Long,
    val cacheWrite: Long,
    val uncached: Long,
    val output: Long,
    val costBuckets: List<Double>,
    val tokenBuckets: List<Double>,
    val labels: List<String>,
    val byModel: List<ModelShare>,
    val previousCost: Double,
    val byProvider: List<ProviderShare> = emptyList(),
) {
    val tokens: Long get() = input + output
    val cacheHitPercent: Int get() = if (input <= 0) 0 else (cached * 100 / input).toInt()
}

fun summarize(all: List<UsageRecord>, p: Period): Summary {
    val start = periodStart(p)
    val span = if (p == Period.DAY) DAY_MS else p.buckets * DAY_MS
    val inPeriod = all.filter { it.time >= start }.sortedByDescending { it.time }
    val previous = all.filter { it.time >= start - span && it.time < start }

    val cost = DoubleArray(p.buckets)
    val tok = DoubleArray(p.buckets)
    val cal = Calendar.getInstance()
    for (r in inPeriod) {
        cal.timeInMillis = r.time
        val raw = if (p == Period.DAY) cal.get(Calendar.HOUR_OF_DAY) else ((r.time - start) / DAY_MS).toInt()
        val idx = raw.coerceIn(0, p.buckets - 1)
        cost[idx] += r.costUsd ?: 0.0
        tok[idx] += r.totalTokens.toDouble()
    }

    val labels = List(p.buckets) { i ->
        if (p == Period.DAY) {
            String.format(Locale.US, "%02d:00", i)
        } else {
            SimpleDateFormat(if (p == Period.WEEK) "EEE" else "d MMM", Locale.getDefault()).format(Date(start + i * DAY_MS + DAY_MS / 2))
        }
    }

    val byModel = inPeriod.groupBy { it.providerId + "|" + it.modelId }.values.map { rs ->
        val f = rs.first()
        ModelShare(
            name = f.modelName.ifBlank { f.modelId },
            provider = f.providerName,
            providerId = f.providerId,
            cost = rs.sumOf { it.costUsd ?: 0.0 },
            tokens = rs.sumOf { it.totalTokens },
            requests = rs.size,
        )
    }.sortedWith(compareByDescending<ModelShare> { it.cost }.thenByDescending { it.tokens })

    return Summary(
        records = inPeriod,
        cost = inPeriod.sumOf { it.costUsd ?: 0.0 },
        anyEstimated = inPeriod.any { it.costEstimated || it.costUsd == null },
        requests = inPeriod.size,
        input = inPeriod.sumOf { it.input.toLong() },
        cached = inPeriod.sumOf { it.cached.toLong() },
        cacheWrite = inPeriod.sumOf { it.cacheWrite.toLong() },
        uncached = inPeriod.sumOf { it.uncached.toLong() },
        output = inPeriod.sumOf { it.output.toLong() },
        costBuckets = cost.toList(),
        tokenBuckets = tok.toList(),
        labels = labels,
        byModel = byModel,
        previousCost = previous.sumOf { it.costUsd ?: 0.0 },
        byProvider = inPeriod.groupBy { it.providerId }.map { (pid, rs) ->
            ProviderShare(
                providerId = pid,
                name = rs.first().providerName.ifBlank { pid },
                cost = rs.sumOf { it.costUsd ?: 0.0 },
                tokens = rs.sumOf { it.totalTokens },
                requests = rs.size,
                models = rs.map { it.modelId }.distinct().size,
            )
        }.sortedWith(compareByDescending<ProviderShare> { it.cost }.thenByDescending { it.tokens }),
    )
}



/**
 * ClinePass requests were logged at $0.00 (the plan is flat). For display, they get the cost the same tokens would have
 * at the model's pay-per-token list price, when the model list knows one. Nothing is written back to the log.
 */
fun repriceSubscription(all: List<UsageRecord>, lists: Map<String, com.aurora.agent.data.ModelListState>): List<UsageRecord> {
    if (all.none { it.subscription && (it.costUsd ?: 0.0) == 0.0 }) return all
    val found = HashMap<String, com.aurora.agent.model.ModelInfo?>()
    return all.map { r ->
        if (!r.subscription || (r.costUsd ?: 0.0) > 0.0) {
            r
        } else {
            val m = found.getOrPut(r.providerId + "|" + r.modelId) { lists[r.providerId]?.models?.firstOrNull { it.id == r.modelId } }
            val inP = m?.refInputPerM
            val outP = m?.refOutputPerM
            if (m == null || inP == null || outP == null || !com.aurora.agent.provider.UsageMath.hasListPrice(inP, outP)) {
                r
            } else {
                r.copy(
                    costUsd = com.aurora.agent.provider.UsageMath.estimateUsd(
                        r.uncached, r.cached, r.cacheWrite, r.output, inP, outP,
                        m.refCacheReadPerM ?: (inP * 0.1), m.refCacheWritePerM ?: (inP * 1.25),
                    ),
                    costEstimated = true,
                )
            }
        }
    }
}
