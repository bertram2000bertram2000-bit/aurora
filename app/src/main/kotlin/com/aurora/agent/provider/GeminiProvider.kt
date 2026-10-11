package com.aurora.agent.provider

import com.aurora.agent.data.Settings
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.ReasoningLevel
import com.aurora.agent.model.Usage
import com.aurora.agent.model.modelKeyOf
import com.aurora.agent.model.newId
import com.aurora.agent.tools.ToolSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject

/**
 * Gemini's native streamGenerateContent API, used for Gemini models on OpenCode Zen.
 * Thought summaries stream as thinking. Gemini signs its function calls; the signature is stored
 * on the tool card and sent back, which newer Gemini models require for multi-step tool use.
 */
class GeminiProvider(
    private val providerId: String,
    private val baseUrl: String,
    private val apiKey: String?,
    private val model: ModelInfo,
    private val settings: Settings,
    private val encoder: AttachmentEncoder,
) : Provider {

    override val name: String = "Gemini"

    override fun stream(history: List<ChatMessage>, systemPrompt: String, tools: List<ToolSpec>, sessionId: String): Flow<ModelEvent> = flow {
        val blobs = LinkedHashMap<String, Blob>()
        val contents = JSONArray()
        val entries = toEntries(history, modelKeyOf(model), withTools = tools.isNotEmpty(), imageInput = acceptsImages(model), pdfInput = acceptsPdf(model))
        var i = 0
        while (i < entries.size) {
            when (val e = entries[i]) {
                is Entry.User -> contents.put(JSONObject().put("role", "user").put("parts", userParts(e.parts, blobs, JSONArray())))
                is Entry.Assistant -> {
                    val parts = JSONArray()
                    if (e.text.isNotEmpty()) parts.put(JSONObject().put("text", e.text))
                    e.toolCalls.forEach { c ->
                        val args = runCatching { JSONObject(c.args.ifBlank { "{}" }) }.getOrElse { JSONObject() }
                        val part = JSONObject().put("functionCall", JSONObject().put("name", c.name).put("args", args))
                        c.signature?.let { part.put("thoughtSignature", it) }
                        parts.put(part)
                    }
                    if (parts.length() > 0) contents.put(JSONObject().put("role", "model").put("parts", parts))
                }
                is Entry.ToolResults -> {
                    val parts = JSONArray()
                    e.results.forEach { r ->
                        val (text, isError) = toolResultText(r)
                        val response = JSONObject().put(if (isError) "error" else "result", text)
                        parts.put(JSONObject().put("functionResponse", JSONObject().put("name", r.name).put("response", response)))
                    }
                    // A steer sent during the tool calls joins the same user turn, after the results.
                    val next = entries.getOrNull(i + 1)
                    if (next is Entry.User) {
                        userParts(next.parts, blobs, parts)
                        i++
                    }
                    contents.put(JSONObject().put("role", "user").put("parts", parts))
                }
            }
            i++
        }

        val body = JSONObject().put("contents", contents)
        if (systemPrompt.isNotBlank()) {
            body.put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
        }
        if (tools.isNotEmpty()) {
            val decls = JSONArray()
            tools.forEach { t ->
                decls.put(JSONObject().put("name", t.name).put("description", t.description).put("parameters", t.schema))
            }
            body.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
        }
        // Reasoning level (Settings, or the chip above the message box). Auto sends what it always did: includeThoughts only.
        val settledKey = Reasoning.settledKey(sessionId, providerId, model.id, settings.reasoning)
        var reasoningPlan = Reasoning.recall(settledKey, Reasoning.gemini(settings.reasoning, model))
        fun applyReasoning(plan: Reasoning.GeminiPlan) {
            body.remove("generationConfig")
            val thinking = JSONObject()
            if (settings.showThinking && model.reasoning != false) thinking.put("includeThoughts", true)
            plan.level?.let { thinking.put("thinkingLevel", it) }
            plan.budget?.let { thinking.put("thinkingBudget", it) }
            if (thinking.length() > 0) body.put("generationConfig", JSONObject().put("thinkingConfig", thinking))
        }
        applyReasoning(reasoningPlan)

        val headers = HashMap<String, String>()
        if (!apiKey.isNullOrBlank()) {
            headers["x-goog-api-key"] = apiKey
            headers["Authorization"] = "Bearer $apiKey"
        }
        headers.putAll(gatewayHeaders(providerId, sessionId))
        var truncated = false

        var usage: Usage? = null
        val url = "$baseUrl/models/${model.id}:streamGenerateContent?alt=sse"
        withReasoningFallback(
            open = { Http.postSse(url, headers, JsonBody(body.toString(), blobs), "$providerId · ${model.id}") },
            refused = { settings.reasoning != ReasoningLevel.AUTO && it is ApiException && Reasoning.refusesReasoning(it.code, it.message.orEmpty()) },
            lower = {
                val next = Reasoning.lowerGemini(reasoningPlan)
                if (next != null) {
                    DebugLog.warn("reasoning", "Reasoning level refused · $providerId · ${model.id}", listOf("sent" to reasoningPlan.toString(), "retry" to next.toString()))
                    reasoningPlan = next
                    Reasoning.settle(settledKey, next)
                    applyReasoning(next)
                }
                next != null
            },
        ).collect { line ->
            val data = sseData(line) ?: return@collect
            if (data.isEmpty()) return@collect
            val obj = runCatching { JSONObject(data) }.getOrNull() ?: return@collect
            obj.optJSONObject("error")?.let { err ->
                throw streamError("$providerId · ${model.id}", obj, err.optInt("code", 0).takeIf { it > 0 })
            }
            if (obj.optJSONArray("candidates")?.optJSONObject(0)?.str("finishReason") == "MAX_TOKENS") truncated = true
            obj.optJSONObject("usageMetadata")?.let { u ->
                usage = Usage(
                    input = u.optInt("promptTokenCount", 0),
                    cached = u.optInt("cachedContentTokenCount", 0),
                    cacheWrite = 0,
                    output = u.optInt("candidatesTokenCount", 0) + u.optInt("thoughtsTokenCount", 0),
                )
            }
            val parts = obj.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                ?: return@collect
            for (k in 0 until parts.length()) {
                val part = parts.optJSONObject(k) ?: continue
                val call = part.optJSONObject("functionCall")
                if (call != null) {
                    val args = call.optJSONObject("args")?.toString() ?: "{}"
                    val id = call.str("id")?.takeIf { it.isNotEmpty() } ?: ("call_" + newId())
                    emit(ModelEvent.ToolCall(id, call.str("name").orEmpty(), args, part.str("thoughtSignature")))
                    continue
                }
                val text = part.str("text")
                if (text.isNullOrEmpty()) continue
                if (part.optBoolean("thought", false)) {
                    if (settings.showThinking) emit(ModelEvent.Thinking(text))
                } else {
                    emit(ModelEvent.Text(text))
                }
            }
        }
        emit(ModelEvent.ReasoningSent(reasoningPlan.toString()))
        usage?.let { emit(ModelEvent.Usage(it)) }
        if (truncated) emit(ModelEvent.Truncated)
    }.flowOn(Dispatchers.IO)

    /** Appends [parts] to [into] as Gemini parts; every file type goes in as inline data. */
    private fun userParts(parts: List<Part>, blobs: MutableMap<String, Blob>, into: JSONArray): JSONArray {
        for (p in parts) {
            when (p) {
                is Part.Text -> into.put(JSONObject().put("text", p.text))
                is Part.File -> {
                    val a = p.attachment
                    val id = "b${blobs.size}"
                    when (a.kind) {
                        AttachmentKind.TEXT -> into.put(JSONObject().put("text", encoder.fileAsText(a)))
                        AttachmentKind.IMAGE -> {
                            val img = encoder.image(a)
                            blobs[id] = Blob("", img.source)
                            into.put(inline(img.mime, id))
                        }
                        AttachmentKind.PDF -> {
                            blobs[id] = Blob("", encoder.raw(a))
                            into.put(inline("application/pdf", id))
                        }
                        AttachmentKind.AUDIO, AttachmentKind.VIDEO -> {
                            blobs[id] = Blob("", encoder.raw(a))
                            into.put(inline(a.mime, id))
                        }
                        AttachmentKind.OTHER -> into.put(JSONObject().put("text", "[${a.name} (${a.mime}) was attached but can't be sent.]"))
                    }
                }
            }
        }
        return into
    }

    private fun inline(mime: String, blobId: String): JSONObject =
        JSONObject().put("inlineData", JSONObject().put("mimeType", mime).put("data", JsonBody.token(blobId)))
}
