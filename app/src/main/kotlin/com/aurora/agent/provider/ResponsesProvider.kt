package com.aurora.agent.provider

import com.aurora.agent.data.Settings
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.ProviderPreset
import com.aurora.agent.model.ReasoningLevel
import com.aurora.agent.model.Usage
import com.aurora.agent.model.modelKeyOf
import com.aurora.agent.tools.ToolSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject

/**
 * OpenAI Responses API (POST /responses), which OpenCode uses for GPT, Grok and Muse models.
 * Stateless (store=false): the whole conversation is sent each time, which keeps the prefix
 * identical between requests so it stays cacheable. Reasoning summaries stream as thinking.
 */
class ResponsesProvider(
    private val preset: ProviderPreset,
    private val baseUrl: String,
    private val apiKey: String?,
    private val model: ModelInfo,
    private val settings: Settings,
    private val encoder: AttachmentEncoder,
) : Provider {

    override val name: String = preset.name

    override fun stream(history: List<ChatMessage>, systemPrompt: String, tools: List<ToolSpec>, sessionId: String): Flow<ModelEvent> = flow {
        val blobs = LinkedHashMap<String, Blob>()
        val input = JSONArray()
        for (entry in toEntries(history, modelKeyOf(model), withTools = tools.isNotEmpty(), imageInput = acceptsImages(model), pdfInput = acceptsPdf(model))) {
            when (entry) {
                is Entry.User -> input.put(JSONObject().put("role", "user").put("content", userContent(entry.parts, blobs)))
                is Entry.Assistant -> {
                    if (entry.text.isNotEmpty()) {
                        input.put(
                            JSONObject().put("role", "assistant").put(
                                "content",
                                JSONArray().put(JSONObject().put("type", "output_text").put("text", entry.text)),
                            ),
                        )
                    }
                    entry.toolCalls.forEach { c ->
                        input.put(
                            JSONObject().put("type", "function_call").put("call_id", c.id)
                                .put("name", c.name).put("arguments", c.args.ifBlank { "{}" }),
                        )
                    }
                }
                is Entry.ToolResults -> entry.results.forEach { r ->
                    input.put(
                        JSONObject().put("type", "function_call_output").put("call_id", r.id)
                            .put("output", toolResultText(r).first),
                    )
                }
            }
        }

        val body = JSONObject()
            .put("model", model.id)
            .put("stream", true)
            .put("store", false)
            .put("input", input)
        if (systemPrompt.isNotBlank()) body.put("instructions", systemPrompt)
        if (tools.isNotEmpty()) {
            val arr = JSONArray()
            tools.forEach { t ->
                arr.put(
                    JSONObject().put("type", "function").put("name", t.name)
                        .put("description", t.description).put("parameters", t.schema),
                )
            }
            body.put("tools", arr)
        }
        // Reasoning level (Settings, or the chip above the message box). Auto sends what it always did: the summary request only.
        val settledKey = Reasoning.settledKey(sessionId, preset.id, model.id, settings.reasoning)
        var reasoningPlan = Reasoning.recall(settledKey, Reasoning.responses(settings.reasoning, model, settings.showThinking))
        fun applyReasoning(plan: Reasoning.ResponsesPlan) {
            body.remove("reasoning")
            if (plan.summary || plan.effort != null) {
                val r = JSONObject()
                if (plan.summary) r.put("summary", "auto")
                plan.effort?.let { r.put("effort", it) }
                body.put("reasoning", r)
            }
        }
        applyReasoning(reasoningPlan)
        if (preset.id == "openai") body.put("prompt_cache_key", "aurora-$sessionId")

        val headers = HashMap<String, String>()
        if (!apiKey.isNullOrBlank()) headers["Authorization"] = "Bearer $apiKey"
        headers.putAll(gatewayHeaders(preset.id, sessionId))
        var truncated = false

        var usage: Usage? = null
        withReasoningFallback(
            open = { Http.postSse("$baseUrl/responses", headers, JsonBody(body.toString(), blobs), "${preset.name} · ${model.id}") },
            refused = { settings.reasoning != ReasoningLevel.AUTO && it is ApiException && Reasoning.refusesReasoning(it.code, it.message.orEmpty()) },
            lower = {
                val next = Reasoning.lowerResponses(reasoningPlan)
                if (next != null) {
                    DebugLog.warn("reasoning", "Reasoning level refused · ${preset.name} · ${model.id}", listOf("sent" to reasoningPlan.toString(), "retry" to next.toString()))
                    reasoningPlan = next
                    Reasoning.settle(settledKey, next)
                    applyReasoning(next)
                }
                next != null
            },
        ).collect { line ->
            val data = sseData(line) ?: return@collect
            if (data.isEmpty() || data == "[DONE]") return@collect
            val obj = runCatching { JSONObject(data) }.getOrNull() ?: return@collect
            when (obj.str("type")) {
                "response.output_text.delta" ->
                    obj.str("delta")?.takeIf { it.isNotEmpty() }?.let { emit(ModelEvent.Text(it)) }
                "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
                    obj.str("delta")?.takeIf { it.isNotEmpty() && settings.showThinking }?.let { emit(ModelEvent.Thinking(it)) }
                "response.output_item.done" -> {
                    val item = obj.optJSONObject("item")
                    if (item != null && item.str("type") == "function_call") {
                        val callId = item.str("call_id") ?: item.str("id") ?: "call_" + com.aurora.agent.model.newId()
                        emit(ModelEvent.ToolCall(callId, item.str("name").orEmpty(), item.str("arguments")?.ifBlank { "{}" } ?: "{}"))
                    }
                }
                "response.completed", "response.incomplete" -> {
                    if (obj.optJSONObject("response")?.optJSONObject("incomplete_details")?.str("reason") == "max_output_tokens") {
                        truncated = true
                    }
                    val u = obj.optJSONObject("response")?.optJSONObject("usage")
                    if (u != null) {
                        usage = Usage(
                            input = u.optInt("input_tokens", 0),
                            cached = u.optJSONObject("input_tokens_details")?.optInt("cached_tokens", 0) ?: 0,
                            cacheWrite = 0,
                            output = u.optInt("output_tokens", 0),
                        )
                    }
                }
                "response.failed" -> {
                    val err = obj.optJSONObject("response")?.optJSONObject("error")
                    val code = when (err?.str("code")) {
                        "rate_limit_exceeded" -> 429
                        "server_error" -> 500
                        else -> null
                    }
                    throw streamError("${preset.name} · ${model.id}", obj, code)
                }
                "error" -> throw streamError("${preset.name} · ${model.id}", obj, null)
                else -> Unit
            }
        }
        emit(ModelEvent.ReasoningSent(reasoningPlan.toString()))
        usage?.let { emit(ModelEvent.Usage(it)) }
        if (truncated) emit(ModelEvent.Truncated)
    }.flowOn(Dispatchers.IO)

    private fun userContent(parts: List<Part>, blobs: MutableMap<String, Blob>): JSONArray {
        val arr = JSONArray()
        for (p in parts) {
            when (p) {
                is Part.Text -> arr.put(inputText(p.text))
                is Part.File -> {
                    val a = p.attachment
                    val id = "b${blobs.size}"
                    when (a.kind) {
                        AttachmentKind.TEXT -> arr.put(inputText(encoder.fileAsText(a)))
                        AttachmentKind.IMAGE -> {
                            val img = encoder.image(a)
                            blobs[id] = Blob("data:${img.mime};base64,", img.source)
                            arr.put(JSONObject().put("type", "input_image").put("image_url", JsonBody.token(id)))
                        }
                        AttachmentKind.PDF -> {
                            blobs[id] = Blob("data:application/pdf;base64,", encoder.raw(a))
                            arr.put(JSONObject().put("type", "input_file").put("filename", a.name).put("file_data", JsonBody.token(id)))
                        }
                        AttachmentKind.AUDIO, AttachmentKind.VIDEO, AttachmentKind.OTHER ->
                            arr.put(inputText("[${a.name} was attached but this API can't take ${a.kind.name.lowercase()} files.]"))
                    }
                }
            }
        }
        return arr
    }

    private fun inputText(text: String): JSONObject = JSONObject().put("type", "input_text").put("text", text)
}
