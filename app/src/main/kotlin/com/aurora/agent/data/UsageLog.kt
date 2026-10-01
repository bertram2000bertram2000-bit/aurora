package com.aurora.agent.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

/** One model request, as shown in the usage dashboard. */
data class UsageRecord(
    val time: Long,
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val modelName: String,
    val input: Int,
    val cached: Int,
    val cacheWrite: Int,
    val output: Int,
    val costUsd: Double?,
    val costEstimated: Boolean,
    val chatId: String,
    /** Provider limits reported with this request, e.g. "52/60 req · 79K/80K tok". */
    val limits: String? = null,
    val subscription: Boolean = false,
) {
    val uncached: Int get() = (input - cached - cacheWrite).coerceAtLeast(0)
    val totalTokens: Long get() = input.toLong() + output.toLong()
}

/** Every request's tokens and cost, append-only in app storage. Blocking IO; call off the main thread. */
class UsageLog(context: Context) {
    private val file = File(context.applicationContext.filesDir, "usage.jsonl")
    private val _records = MutableStateFlow<List<UsageRecord>>(emptyList())
    val records: StateFlow<List<UsageRecord>> = _records.asStateFlow()

    @Volatile private var loaded = false

    @Synchronized
    fun load() {
        if (loaded) return
        val list = if (file.exists()) {
            file.readLines().mapNotNull { line -> runCatching { fromJson(JSONObject(line)) }.getOrNull() }
        } else {
            emptyList()
        }
        _records.value = list
        loaded = true
    }

    @Synchronized
    fun append(r: UsageRecord) {
        load()
        file.appendText(toJson(r).toString() + "\n")
        _records.value = _records.value + r
    }

    @Synchronized
    fun clear() {
        file.delete()
        _records.value = emptyList()
        loaded = true
    }

    private fun toJson(r: UsageRecord): JSONObject {
        val o = JSONObject()
            .put("t", r.time).put("p", r.providerId).put("pn", r.providerName)
            .put("m", r.modelId).put("mn", r.modelName)
            .put("in", r.input).put("c", r.cached).put("w", r.cacheWrite).put("o", r.output)
            .put("est", r.costEstimated).put("chat", r.chatId)
        r.costUsd?.let { o.put("usd", it) }
        r.limits?.let { o.put("lim", it) }
        if (r.subscription) o.put("sub", true)
        return o
    }

    private fun fromJson(o: JSONObject) = UsageRecord(
        time = o.getLong("t"),
        providerId = o.optString("p", ""),
        providerName = o.optString("pn", ""),
        modelId = o.optString("m", ""),
        modelName = o.optString("mn", ""),
        input = o.optInt("in", 0),
        cached = o.optInt("c", 0),
        cacheWrite = o.optInt("w", 0),
        output = o.optInt("o", 0),
        costUsd = if (o.has("usd")) o.getDouble("usd") else null,
        costEstimated = o.optBoolean("est", false),
        chatId = o.optString("chat", ""),
        limits = if (o.has("lim")) o.getString("lim") else null,
        subscription = o.optBoolean("sub", false),
    )
}
