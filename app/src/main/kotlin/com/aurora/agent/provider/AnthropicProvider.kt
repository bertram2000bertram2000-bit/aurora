package com.aurora.agent.provider

import com.aurora.agent.data.Settings
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.ReasoningLevel
import com.aurora.agent.model.ProviderPreset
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
 * Anthropic Messages API streaming with tool use. Thinking follows what the models endpoint reports:
 * adaptive thinking for models that support it, a token budget for older ones, nothing when
 * unsupported or turned off. Signed thinking is sent back with tool results, as the API requires.
 */
class AnthropicProvider(
    private val preset: ProviderPreset,
    private val baseUrl: String,
    private val apiKey: String?,
    private val model: ModelInfo,
    private val settings: Settings,
    private val encoder: AttachmentEncoder,
) : Provider {

    override val name: String = preset.name

    private class PendingTool(val id: String, val name: String) {
        val json = StringBuilder()
        var reported = 0
    }

    private fun cacheControl(): JSONObject {
        val cc = JSONObject().put("type", "ephemeral")
        // The 1-hour lifetime is a Claude feature; Anthropic-compatible APIs of other models may reject it.
        if (settings.cacheLongTtl && model.id.lowercase().contains("claude")) cc.put("ttl", "1h")
        return cc
    }

    override fun stream(history: List<ChatMessage>, systemPrompt: String, tools: List<ToolSpec>, sessionId: String): Flow<ModelEvent> = flow {
        val blobs = LinkedHashMap<String, Blob>()
        val messages = JSONArray()
        val entries = toEntries(history, modelKeyOf(model), withTools = tools.isNotEmpty(), imageInput = acceptsImages(model), pdfInput = acceptsPdf(model))
        var i = 0
        while (i < entries.size) {
            when (val e = entries[i]) {
                is Entry.User -> messages.put(JSONObject().put("role", "user").put("content", userBlocks(e.parts, blobs, JSONArray())))
                is Entry.Assistant -> messages.put(JSONObject().put("role", "assistant").put("content", assistantBlocks(e)))
                is Entry.ToolResults -> {
                    val content = JSONArray()
                    e.results.forEach { r ->
                        val (text, isError) = toolResultText(r)
                        content.put(
                            JSONObject().put("type", "tool_result").put("tool_use_id", r.id)
                                .put("content", text).put("is_error", isError),
                        )
                    }
                    // A steer sent during the tool calls rides along in the same user turn, after the results.
                    val next = entries.getOrNull(i + 1)
                    if (next is Entry.User) {
                        userBlocks(next.parts, blobs, content)
                        i++
                    }
                    messages.put(JSONObject().put("role", "user").put("content", content))
                }
            }
            i++
        }

        val maxTokens = (model.maxOutputTokens?.let { minOf(it, settings.maxOutputTokens) } ?: settings.maxOutputTokens)
            .coerceAtLeast(1024)
        val body = JSONObject()
            .put("model", model.id)
            .put("max_tokens", maxTokens)
            .put("stream", true)
            .put("messages", messages)
        // Cache layout (all 4 allowed breakpoints): tools + system prompt, then the newest user turn and the two
        // before it, so every request reads the whole earlier conversation from cache. Everything before a
        // breakpoint is kept byte-identical between requests.
        val toolArr = JSONArray()
        // Claude's own web search, run by Anthropic. Its blocks aren't replayed later: the answer text
        // carries what was found, and leaving search results out of history is always accepted.
        if (tools.isNotEmpty() && NativeSearch.kind(model, settings) == NativeSearch.Kind.ANTHROPIC) {
            toolArr.put(JSONObject().put("type", "web_search_20250305").put("name", "web_search").put("max_uses", 5))
        }
        tools.forEach { t ->
            toolArr.put(JSONObject().put("name", t.name).put("description", t.description).put("input_schema", t.schema))
        }
        if (systemPrompt.isNotBlank()) {
            body.put("system", JSONArray().put(textPart(systemPrompt).put("cache_control", cacheControl())))
        } else if (toolArr.length() > 0) {
            toolArr.optJSONObject(toolArr.length() - 1)?.put("cache_control", cacheControl())
        }
        if (toolArr.length() > 0) body.put("tools", toolArr)
        markCacheBreakpoints(messages)
        // Thinking follows the reasoning level (Settings, or the chip above the message box). Auto sends what it always did.
        val settledKey = Reasoning.settledKey(sessionId, preset.id, model.id, settings.reasoning)
        var thinkingPlan = Reasoning.recall(settledKey, Reasoning.anthropic(settings.reasoning, model, maxTokens, settings.showThinking))
        fun applyThinking(plan: Reasoning.AnthropicPlan) {
            body.remove("thinking")
            body.remove("output_config")
            plan.thinking?.let { type ->
                val t = JSONObject().put("type", type)
                plan.budgetTokens?.let { t.put("budget_tokens", it) }
                body.put("thinking", t)
            }
            plan.effort?.let { body.put("output_config", JSONObject().put("effort", it)) }
        }
        applyThinking(thinkingPlan)

        val toolsInFlight = HashMap<Int, PendingTool>()
        var inputTokens = 0
        var cacheRead = 0
        var cacheWrite = 0
        var outputTokens = 0
        fun readUsage(u: JSONObject?) {
            if (u == null) return
            // The counters only grow within one reply. message_start carries the input side and message_delta repeats it;
            // some Anthropic-compatible gateways send 0 for the cache fields there, which used to wipe the real numbers
            // and made a cached request look like a full-price miss. Keep the largest value seen.
            inputTokens = maxOf(inputTokens, u.optInt("input_tokens", 0))
            cacheRead = maxOf(cacheRead, u.optInt("cache_read_input_tokens", 0))
            cacheWrite = maxOf(cacheWrite, u.optInt("cache_creation_input_tokens", 0))
            outputTokens = maxOf(outputTokens, u.optInt("output_tokens", 0))
        }

        val tag = "${preset.name} · ${model.id}"
        val headers = anthropicHeaders(preset.id, apiKey) + gatewayHeaders(preset.id, sessionId)
        var truncated = false
        withReasoningFallback(
            open = { Http.postSse("$baseUrl/messages", headers, JsonBody(body.toString(), blobs), tag) },
            refused = { settings.reasoning != ReasoningLevel.AUTO && it is ApiException && Reasoning.refusesReasoning(it.code, it.message.orEmpty()) },
            lower = {
                val next = Reasoning.lowerAnthropic(thinkingPlan)
                if (next != null) {
                    DebugLog.warn("reasoning", "Reasoning level refused · $tag", listOf("sent" to thinkingPlan.toString(), "retry" to next.toString()))
                    thinkingPlan = next
                    Reasoning.settle(settledKey, next)
                    applyThinking(next)
                }
                next != null
            },
        ).collect { line ->
            val data = sseData(line) ?: return@collect
            if (data.isEmpty()) return@collect
            val obj = runCatching { JSONObject(data) }.getOrNull() ?: return@collect
            val index = obj.optInt("index", -1)
            when (obj.str("type")) {
                "message_start" -> readUsage(obj.optJSONObject("message")?.optJSONObject("usage"))
                "message_delta" -> {
                    readUsage(obj.optJSONObject("usage"))
                    if (obj.optJSONObject("delta")?.str("stop_reason") == "max_tokens") truncated = true
                }
                "content_block_start" -> {
                    val block = obj.optJSONObject("content_block") ?: return@collect
                    when (block.str("type")) {
                        "tool_use" -> toolsInFlight.put(index, PendingTool(block.str("id").orEmpty(), block.str("name").orEmpty()))
                        "redacted_thinking" -> block.str("data")?.let { emit(ModelEvent.RedactedThinking(it)) }
                        else -> Unit
                    }
                }
                "content_block_delta" -> {
                    val delta = obj.optJSONObject("delta") ?: return@collect
                    when (delta.str("type")) {
                        "text_delta" -> delta.str("text")?.takeIf { it.isNotEmpty() }?.let { emit(ModelEvent.Text(it)) }
                        "thinking_delta" -> delta.str("thinking")?.takeIf { it.isNotEmpty() }?.let { emit(ModelEvent.Thinking(it)) }
                        "signature_delta" -> delta.str("signature")?.takeIf { it.isNotEmpty() }?.let { emit(ModelEvent.ThinkingSignature(it)) }
                        "input_json_delta" -> delta.str("partial_json")?.let { part ->
                            val t = toolsInFlight[index] ?: return@let
                            t.json.append(part)
                            if (t.json.length - t.reported >= PROGRESS_STEP) {
                                t.reported = t.json.length
                                emit(ModelEvent.ToolCallProgress(index, t.name, t.json.length))
                            }
                        }
                        else -> Unit
                    }
                }
                "content_block_stop" -> {
                    val t = toolsInFlight.remove(index) ?: return@collect
                    emit(ModelEvent.ToolCall(t.id, t.name, t.json.toString().ifBlank { "{}" }))
                }
                "error" -> {
                    val err = obj.optJSONObject("error")
                    val code = when (err?.str("type")) {
                        "overloaded_error" -> 529
                        "rate_limit_error" -> 429
                        "api_error" -> 500
                        "timeout_error" -> 504
                        else -> null
                    }
                    throw streamError(tag, obj, code)
                }
                else -> Unit
            }
        }
        if (truncated) emit(ModelEvent.Truncated)
        emit(ModelEvent.ReasoningSent(thinkingPlan.toString()))
        val totalIn = inputTokens + cacheRead + cacheWrite
        if (totalIn > 0 || outputTokens > 0) {
            emit(ModelEvent.Usage(Usage(input = totalIn, cached = cacheRead, cacheWrite = cacheWrite, output = outputTokens)))
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Marks the last block of the newest user turn, of the one before it (where the previous request ended and wrote
     * its cache) and of the one before that. The third is insurance and costs nothing extra when it is already cached:
     * after a retry, a rewind of one step or a request that failed after the cache was written, the request still
     * finds a long cached prefix instead of starting from the system prompt. With the system prompt's that is 4,
     * Anthropic's maximum.
     */
    private fun markCacheBreakpoints(messages: JSONArray) {
        val targets = CacheBreakpoints.anthropic((0 until messages.length()).map { messages.optJSONObject(it)?.str("role") }, count = 3)
        targets.forEach { i ->
            val content = messages.optJSONObject(i)?.optJSONArray("content") ?: return@forEach
            content.optJSONObject(content.length() - 1)?.put("cache_control", cacheControl())
        }
    }

    private fun assistantBlocks(e: Entry.Assistant): JSONArray {
        val arr = JSONArray()
        e.thinking.forEach { t ->
            val redacted = t.redacted
            if (redacted != null) {
                arr.put(JSONObject().put("type", "redacted_thinking").put("data", redacted))
            } else {
                arr.put(JSONObject().put("type", "thinking").put("thinking", t.text).put("signature", t.signature))
            }
        }
        if (e.text.isNotEmpty()) arr.put(textPart(e.text))
        e.toolCalls.forEach { c ->
            val input = runCatching { JSONObject(c.args.ifBlank { "{}" }) }.getOrElse { JSONObject() }
            arr.put(JSONObject().put("type", "tool_use").put("id", c.id).put("name", c.name).put("input", input))
        }
        return arr
    }

    /** Appends [parts] to [into] and returns it. */
    private fun userBlocks(parts: List<Part>, blobs: MutableMap<String, Blob>, into: JSONArray): JSONArray {
        for (p in parts) {
            when (p) {
                is Part.Text -> into.put(textPart(p.text))
                is Part.File -> into.put(filePart(p, blobs))
            }
        }
        return into
    }

    private fun filePart(p: Part.File, blobs: MutableMap<String, Blob>): JSONObject {
        val a = p.attachment
        val id = "b${blobs.size}"
        return when (a.kind) {
            AttachmentKind.TEXT -> textPart(encoder.fileAsText(a))
            AttachmentKind.IMAGE -> {
                val img = encoder.image(a)
                blobs[id] = Blob("", img.source)
                JSONObject().put("type", "image").put(
                    "source",
                    JSONObject().put("type", "base64").put("media_type", img.mime).put("data", JsonBody.token(id)),
                )
            }
            AttachmentKind.PDF -> {
                blobs[id] = Blob("", encoder.raw(a))
                JSONObject().put("type", "document").put(
                    "source",
                    JSONObject().put("type", "base64").put("media_type", "application/pdf").put("data", JsonBody.token(id)),
                )
            }
            AttachmentKind.AUDIO, AttachmentKind.VIDEO, AttachmentKind.OTHER ->
                textPart("[${a.name} was attached but Claude can't read ${a.kind.name.lowercase()} files.]")
        }
    }

    private fun textPart(text: String): JSONObject = JSONObject().put("type", "text").put("text", text)
}
