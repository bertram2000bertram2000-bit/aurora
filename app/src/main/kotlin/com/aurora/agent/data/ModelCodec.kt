package com.aurora.agent.data

import com.aurora.agent.model.ApiFormat
import com.aurora.agent.model.Modality
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.ReasoningLevel
import com.aurora.agent.model.ThinkingMode
import org.json.JSONArray
import org.json.JSONObject

internal fun ModelInfo.toJson(): JSONObject {
    val o = JSONObject()
    o.put("id", id)
    o.put("name", name)
    o.put("providerId", providerId)
    contextTokens?.let { o.put("ctx", it) }
    maxOutputTokens?.let { o.put("maxOut", it) }
    inputs?.let { set -> o.put("in", JSONArray(set.map { it.name })) }
    outputs?.let { set -> o.put("out", JSONArray(set.map { it.name })) }
    inputPerM?.let { o.put("pIn", it) }
    outputPerM?.let { o.put("pOut", it) }
    cacheReadPerM?.let { o.put("pCr", it) }
    cacheWritePerM?.let { o.put("pCw", it) }
    refInputPerM?.let { o.put("pRi", it) }
    refOutputPerM?.let { o.put("pRo", it) }
    refCacheReadPerM?.let { o.put("pRcr", it) }
    refCacheWritePerM?.let { o.put("pRcw", it) }
    reasoning?.let { o.put("reasoning", it) }
    o.put("thinking", thinking.name)
    efforts?.let { set -> o.put("efforts", JSONArray(set.map { it.id })) }
    metaSource?.let { o.put("meta", it) }
    apiFormat?.let { o.put("fmt", it.name) }
    return o
}

internal fun modelFromJson(o: JSONObject): ModelInfo {
    val id = o.getString("id")
    return ModelInfo(
        id = id,
        name = o.optString("name", id),
        providerId = o.getString("providerId"),
        contextTokens = if (o.has("ctx")) o.getInt("ctx") else null,
        maxOutputTokens = if (o.has("maxOut")) o.getInt("maxOut") else null,
        inputs = o.optJSONArray("in")?.let { modalitiesOf(it) },
        outputs = o.optJSONArray("out")?.let { modalitiesOf(it) },
        inputPerM = if (o.has("pIn")) o.getDouble("pIn") else null,
        outputPerM = if (o.has("pOut")) o.getDouble("pOut") else null,
        cacheReadPerM = if (o.has("pCr")) o.getDouble("pCr") else null,
        cacheWritePerM = if (o.has("pCw")) o.getDouble("pCw") else null,
        refInputPerM = if (o.has("pRi")) o.getDouble("pRi") else null,
        refOutputPerM = if (o.has("pRo")) o.getDouble("pRo") else null,
        refCacheReadPerM = if (o.has("pRcr")) o.getDouble("pRcr") else null,
        refCacheWritePerM = if (o.has("pRcw")) o.getDouble("pRcw") else null,
        reasoning = if (o.has("reasoning")) o.getBoolean("reasoning") else null,
        thinking = runCatching { ThinkingMode.valueOf(o.optString("thinking")) }.getOrDefault(ThinkingMode.UNKNOWN),
        efforts = o.optJSONArray("efforts")?.let { effortsOf(it) },
        metaSource = if (o.has("meta")) o.getString("meta") else null,
        apiFormat = if (o.has("fmt")) runCatching { ApiFormat.valueOf(o.getString("fmt")) }.getOrNull() else null,
    )
}

private fun effortsOf(a: JSONArray): Set<ReasoningLevel> =
    (0 until a.length()).map { i -> ReasoningLevel.parse(a.getString(i)) }.filter { it.asksForThinking }.toSet()

private fun modalitiesOf(a: JSONArray): Set<Modality> =
    (0 until a.length()).mapNotNull { i -> runCatching { Modality.valueOf(a.getString(i)) }.getOrNull() }.toSet()
