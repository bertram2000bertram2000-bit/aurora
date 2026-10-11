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
import com.aurora.agent.model.newId
import com.aurora.agent.tools.ToolSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject
import java.util.TreeMap

/**
 * Chat Completions streaming with tool calling. Covers OpenRouter, OpenAI, Gemini's OpenAI endpoint,
 * OpenCode Zen's non-Claude models, and any compatible server.
 * Reasoning arrives as delta.reasoning (OpenRouter) or delta.reasoning_content (DeepSeek and others).
 */
class OpenAiCompatProvider(
    private val preset: ProviderPreset,
    private val baseUrl: String,
    private val apiKey: String?,
    private val model: ModelInfo,
    private val settings: Settings,
    private val encoder: AttachmentEncoder,
) : Provider {

    override val name: String = preset.name

    private class PendingCall {
        var id: String = ""
        var name: String = ""
        val args = StringBuilder()
        var reported = 0
    }

    /**
     * OpenAI, Gemini, DeepSeek and most others cache identical prompt prefixes automatically.
     * Claude and Gemini models behind OpenRouter need explicit cache_control breakpoints.
     */
    /** OpenRouter and Cline share the same request extensions (reasoning, cache_control, usage cost). */
    private val openRouterLike: Boolean = preset.id == "openrouter" || preset.id == "cline"

    private val explicitCache: Boolean =
        openRouterLike && (model.id.startsWith("anthropic/") || model.id.startsWith("google/"))

    private fun cacheControl(): JSONObject {
        val cc = JSONObject().put("type", "ephemeral")
        if (settings.cacheLongTtl && model.id.startsWith("anthropic/")) cc.put("ttl", "1h")
        return cc
    }

    override fun stream(history: List<ChatMessage>, systemPrompt: String, tools: List<ToolSpec>, sessionId: String): Flow<ModelEvent> = flow {
        val blobs = LinkedHashMap<String, Blob>()
        val messages = JSONArray()
        if (systemPrompt.isNotBlank()) {
            val content: Any = if (explicitCache) {
                JSONArray().put(textPart(systemPrompt).put("cache_control", cacheControl()))
            } else {
                systemPrompt
            }
            messages.put(JSONObject().put("role", "system").put("content", content))
        }
        for (entry in toEntries(history, modelKeyOf(model), withTools = tools.isNotEmpty(), imageInput = acceptsImages(model), pdfInput = acceptsPdf(model))) {
            when (entry) {
                is Entry.User -> messages.put(JSONObject().put("role", "user").put("content", userContent(entry.parts, blobs)))
                is Entry.Assistant -> messages.put(assistantMessage(entry))
                is Entry.ToolResults -> entry.results.forEach { r ->
                    messages.put(
                        JSONObject().put("role", "tool").put("tool_call_id", r.id).put("content", toolResultText(r).first),
                    )
                }
            }
        }

        if (explicitCache) markCacheBreakpoints(messages)

        val body = JSONObject()
            .put("model", model.id)
            .put("stream", true)
            .put("messages", messages)
        if (preset.id == "openai" || openRouterLike || preset.id == "google") {
            body.put("stream_options", JSONObject().put("include_usage", true))
        }
        // Routes requests of the same chat to the same cache shard, which raises OpenAI's hit rate.
        if (preset.id == "openai") body.put("prompt_cache_key", "aurora-$sessionId")
        // OpenRouter: pins the chat to one upstream provider from its first request on (sticky routing), so the next
        // request finds the cache the last one wrote. Without it OpenRouter only sticks after it has seen a cache hit,
        // and a chat whose first messages change (a rewind) or a failed request can land on another provider.
        if (preset.id == "openrouter") body.put("session_id", "aurora-$sessionId")
        if (tools.isNotEmpty()) {
            val arr = JSONArray()
            tools.forEach { t ->
                arr.put(
                    JSONObject().put("type", "function").put(
                        "function",
                        JSONObject().put("name", t.name).put("description", t.description).put("parameters", t.schema),
                    ),
                )
            }
            // The model's own search, run by OpenRouter (the third-party web_search tool isn't sent then).
            if (NativeSearch.kind(model, settings) == NativeSearch.Kind.OPENROUTER) {
                // Engine pinned to native: the model maker's own search, never OpenRouter's paid Exa fallback.
                arr.put(JSONObject().put("type", "openrouter:web_search").put("parameters", JSONObject().put("engine", "native")))
            }
            body.put("tools", arr)
        }
        // Gateways otherwise apply their own (sometimes small) default, which cuts long outputs
        // like artifacts off mid-way.
        if (openRouterLike) model.maxOutputTokens?.let { body.put("max_tokens", minOf(it, 65_536)) }
        // Reasoning level (Settings, or the chip above the message box). Auto sends what it always did: only "exclude" when thinking is hidden.
        // A level this chat's provider already refused stays lowered for the rest of the chat: starting high again on every
        // request would send a different request each time it is accepted or refused, and the cached prefix with it.
        val settledKey = Reasoning.settledKey(sessionId, preset.id, model.id, settings.reasoning)
        var reasoningPlan = Reasoning.recall(settledKey, Reasoning.chat(settings.reasoning, preset.id, model))
        fun applyReasoning(plan: Reasoning.ChatPlan) {
            body.remove("reasoning")
            body.remove("reasoning_effort")
            body.remove("thinking")
            if (openRouterLike) {
                val r = JSONObject()
                if (!settings.showThinking) r.put("exclude", true)
                plan.effort?.let { r.put("effort", it) }
                if (r.length() > 0) body.put("reasoning", r)
            } else {
                plan.effort?.let { body.put("reasoning_effort", it) }
                plan.thinking?.let { body.put("thinking", JSONObject().put("type", it)) }
            }
        }
        applyReasoning(reasoningPlan)

        val headers = HashMap<String, String>()
        if (!apiKey.isNullOrBlank()) headers["Authorization"] = "Bearer $apiKey"
        if (openRouterLike) {
            headers["X-Title"] = "Aurora"
            headers["x-session-id"] = "aurora-$sessionId"
        }
        headers.putAll(gatewayHeaders(preset.id, sessionId))

        val pending = TreeMap<Int, PendingCall>()
        val details = TreeMap<Int, JSONObject>()
        var usage: Usage? = null
        var truncated = false
        // DeepSeek-style reasoning, kept whether or not it is shown, so it can be sent back exactly as it came.
        val reasoningContent = StringBuilder()
        // What the answering upstream looks like (see ModelEvent.Route).
        var routeModel: String? = null
        var routeId: String? = null
        var routeProvider: String? = null
        val usageKeys = java.util.TreeSet<String>()

        withReasoningFallback(
            open = { Http.postSse("$baseUrl/chat/completions", headers, JsonBody(body.toString(), blobs), "${preset.name} · ${model.id}") },
            refused = { settings.reasoning != ReasoningLevel.AUTO && it is ApiException && Reasoning.refusesReasoning(it.code, it.message.orEmpty()) },
            lower = {
                val next = Reasoning.lowerChat(reasoningPlan)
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
            obj.optJSONObject("error")?.let { err ->
                // OpenRouter reports upstream failures inside the stream with an HTTP-like code.
                throw streamError("${preset.name} · ${model.id}", obj, err.optInt("code", 0).takeIf { it > 0 })
            }
            if (routeModel == null) routeModel = obj.str("model")
            if (routeId == null) routeId = obj.str("id")?.let { idShape(it) }
            if (routeProvider == null) routeProvider = obj.str("provider")
            // Some gateways send usage more than once (and a later copy may leave the cache fields out): keep the largest of each.
            obj.optJSONObject("usage")?.let { u ->
                usage = mergeUsage(usage, parseUsage(u))
                // Only the input side: how a server reports its prompt and cache doesn't change from reply to reply, while
                // output details (reasoning tokens and the like) come and go with what the model wrote.
                u.keys().forEach { k -> if (!u.isNull(k) && (k.contains("prompt") || k.contains("cache"))) usageKeys += k }
                u.optJSONObject("prompt_tokens_details")?.let { d -> d.keys().forEach { k -> if (!d.isNull(k)) usageKeys += "details.$k" } }
            }
            if (obj.optJSONArray("choices")?.optJSONObject(0)?.str("finish_reason") == "length") truncated = true
            val delta = obj.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: return@collect

            val reasoning = delta.str("reasoning") ?: delta.str("reasoning_content")
            if (!reasoning.isNullOrEmpty() && settings.showThinking) emit(ModelEvent.Thinking(reasoning))
            if (!openRouterLike) delta.str("reasoning_content")?.let { reasoningContent.append(it) }

            delta.optJSONArray("reasoning_details")?.let { mergeDetails(details, it) }

            val text = delta.str("content")
            if (!text.isNullOrEmpty()) emit(ModelEvent.Text(text))

            delta.optJSONArray("tool_calls")?.let { calls ->
                for (i in 0 until calls.length()) {
                    val c = calls.optJSONObject(i) ?: continue
                    val call = pending.getOrPut(c.optInt("index", i)) { PendingCall() }
                    c.str("id")?.takeIf { it.isNotEmpty() }?.let { call.id = it }
                    val fn = c.optJSONObject("function") ?: continue
                    fn.str("name")?.takeIf { it.isNotEmpty() && call.name.isEmpty() }?.let { call.name = it }
                    fn.str("arguments")?.let { call.args.append(it) }
                    if (call.name.isNotEmpty() && call.args.length - call.reported >= PROGRESS_STEP) {
                        call.reported = call.args.length
                        emit(ModelEvent.ToolCallProgress(c.optInt("index", i), call.name, call.args.length))
                    }
                }
            }
        }

        emit(ModelEvent.ReasoningSent(reasoningPlan.toString()))
        if (usageKeys.isNotEmpty() || routeModel != null) {
            emit(
                ModelEvent.Route(
                    listOfNotNull(
                        routeProvider?.let { "provider $it" },
                        routeModel?.let { "model $it" },
                        routeId?.let { "id $it" },
                        if (usageKeys.isEmpty()) "no usage" else "usage " + usageKeys.joinToString(","),
                    ).joinToString(" · "),
                ),
            )
        }
        usage?.let { emit(ModelEvent.Usage(it)) }
        if (truncated) emit(ModelEvent.Truncated)
        if (reasoningContent.isNotEmpty()) emit(ModelEvent.ReasoningContent(reasoningContent.toString()))
        if (details.isNotEmpty()) {
            val arr = JSONArray()
            details.values.forEach { arr.put(it) }
            emit(ModelEvent.ReasoningDetails(arr.toString()))
        }
        val known = tools.map { it.name }.toSet()
        for (call in pending.values) {
            if (call.name.isEmpty()) continue
            // A server-side tool (OpenRouter's search) may echo its call in the stream; it already ran.
            if (call.name !in known) continue
            val id = call.id.ifEmpty { "call_" + newId() }
            emit(ModelEvent.ToolCall(id, call.name, call.args.toString().ifBlank { "{}" }))
        }
    }.flowOn(Dispatchers.IO)

    /** The form of a reply id without the unique part: "chatcmpl-" + 29 characters, a bare UUID, and so on. */
    private fun idShape(id: String): String {
        val prefix = id.takeWhile { it.isLetter() || it == '-' || it == '_' }.take(16)
        val rest = id.length - prefix.length
        val uuid = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$").matches(id.removePrefix(prefix))
        return prefix + if (uuid) "uuid" else "#$rest"
    }

    private fun mergeUsage(a: Usage?, b: Usage): Usage = if (a == null) b else Usage(
        input = maxOf(a.input, b.input),
        cached = maxOf(a.cached, b.cached),
        cacheWrite = maxOf(a.cacheWrite, b.cacheWrite),
        output = maxOf(a.output, b.output),
        cost = b.cost ?: a.cost,
    )

    private fun parseUsage(u: JSONObject): Usage {
        val details = u.optJSONObject("prompt_tokens_details")
        // OpenAI and OpenRouter: prompt_tokens_details.cached_tokens. DeepSeek: prompt_cache_hit_tokens. Moonshot and some
        // gateways: a top-level cached_tokens. Gateways in front of Claude-style models: cache_read_input_tokens.
        val cached = maxOf(
            details?.optInt("cached_tokens", 0) ?: 0,
            u.optInt("prompt_cache_hit_tokens", 0),
            u.optInt("cached_tokens", 0),
            u.optInt("cache_read_input_tokens", 0),
        )
        val written = maxOf(details?.optInt("cache_write_tokens", 0) ?: 0, u.optInt("cache_creation_input_tokens", 0))
        return Usage(
            input = u.optInt("prompt_tokens", 0),
            cached = cached,
            cacheWrite = written,
            output = u.optInt("completion_tokens", 0),
            // OpenRouter reports the exact charge in USD.
            cost = if (u.has("cost") && !u.isNull("cost")) u.optDouble("cost", 0.0) else null,
        )
    }

    /**
     * Two sliding breakpoints: the newest message, and the last message the previous request ended with (the
     * user or tool message just before the newest assistant reply). The previous request wrote its cache at
     * exactly that point, so this one reads everything up to it and pays full price only for the new part.
     *
     * Before 1.19.0 the second breakpoint was the last *user* message, which in a run of tool calls is the
     * message that started the run, possibly dozens of steps back. Anthropic looks back only about 20 blocks
     * from a breakpoint for an earlier cache entry, so a step with many parallel tool calls missed the cache.
     */
    private fun markCacheBreakpoints(messages: JSONArray) {
        val targets = CacheBreakpoints.chat((0 until messages.length()).map { messages.optJSONObject(it)?.str("role") })
        targets.distinct().forEach { i ->
            val msg = messages.optJSONObject(i) ?: return@forEach
            when (val content = msg.opt("content")) {
                is String -> msg.put("content", JSONArray().put(textPart(content).put("cache_control", cacheControl())))
                is JSONArray -> content.optJSONObject(content.length() - 1)?.put("cache_control", cacheControl())
                else -> Unit
            }
        }
    }

    private fun assistantMessage(e: Entry.Assistant): JSONObject {
        val o = JSONObject().put("role", "assistant")
        // Sent back in the field it arrived in. Only servers that streamed reasoning_content ever have it stored, and DeepSeek
        // requires it in thinking mode with tools: without it the request is refused, or the history is rebuilt differently
        // from what was cached.
        if (!openRouterLike) e.reasoningContent?.let { o.put("reasoning_content", it) }
        if (e.toolCalls.isEmpty()) {
            o.put("content", e.text)
            return o
        }
        o.put("content", if (e.text.isEmpty()) JSONObject.NULL else e.text)
        val calls = JSONArray()
        e.toolCalls.forEach { t ->
            calls.put(
                JSONObject().put("id", t.id).put("type", "function").put(
                    "function",
                    JSONObject().put("name", t.name).put("arguments", t.args.ifBlank { "{}" }),
                ),
            )
        }
        o.put("tool_calls", calls)
        if (openRouterLike) {
            e.reasoningDetails?.let { raw -> runCatching { JSONArray(raw) }.getOrNull()?.let { o.put("reasoning_details", it) } }
        }
        return o
    }

    /** Streamed reasoning_details arrive in pieces; text-like fields are concatenated per index. */
    private fun mergeDetails(into: TreeMap<Int, JSONObject>, arr: JSONArray) {
        for (i in 0 until arr.length()) {
            val d = arr.optJSONObject(i) ?: continue
            val idx = d.optInt("index", into.size)
            val cur = into[idx]
            if (cur == null) {
                into[idx] = JSONObject(d.toString())
                continue
            }
            val keys = d.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = d.opt(k)
                if (v == null || v == JSONObject.NULL) continue
                if (v is String && k in CONCAT_KEYS && cur.opt(k) is String) {
                    cur.put(k, cur.getString(k) + v)
                } else {
                    cur.put(k, v)
                }
            }
        }
    }

    private fun userContent(parts: List<Part>, blobs: MutableMap<String, Blob>): Any {
        if (parts.all { it is Part.Text }) return parts.joinToString("\n\n") { (it as Part.Text).text }
        val arr = JSONArray()
        for (p in parts) {
            when (p) {
                is Part.Text -> arr.put(textPart(p.text))
                is Part.File -> arr.put(filePart(p, blobs))
            }
        }
        return arr
    }

    private fun filePart(p: Part.File, blobs: MutableMap<String, Blob>): JSONObject {
        val a = p.attachment
        val id = "b${blobs.size}"
        return when (a.kind) {
            AttachmentKind.TEXT -> textPart(encoder.fileAsText(a))
            AttachmentKind.IMAGE -> {
                val img = encoder.image(a)
                blobs[id] = Blob("data:${img.mime};base64,", img.source)
                // detail pinned: with "auto" a server may pick a picture's resolution from how many pictures the request has, so
                // adding one would re-encode every earlier picture and the cached prefix would end at the first of them.
                JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", JsonBody.token(id)).put("detail", "high"))
            }
            AttachmentKind.PDF -> {
                blobs[id] = Blob("data:application/pdf;base64,", encoder.raw(a))
                JSONObject().put("type", "file")
                    .put("file", JSONObject().put("filename", a.name).put("file_data", JsonBody.token(id)))
            }
            AttachmentKind.AUDIO -> {
                val format = encoder.audioFormat(a)
                    ?: throw ApiException(null, "${a.name}: this API only accepts WAV or MP3 audio.")
                blobs[id] = Blob("", encoder.raw(a))
                JSONObject().put("type", "input_audio")
                    .put("input_audio", JSONObject().put("data", JsonBody.token(id)).put("format", format))
            }
            AttachmentKind.VIDEO -> {
                blobs[id] = Blob("data:${a.mime};base64,", encoder.raw(a))
                JSONObject().put("type", "video_url")
                    .put("video_url", JSONObject().put("url", JsonBody.token(id)))
            }
            AttachmentKind.OTHER -> textPart("[${a.name} (${a.mime}) was attached but can't be sent to a model directly.]")
        }
    }

    private fun textPart(text: String): JSONObject = JSONObject().put("type", "text").put("text", text)

    private companion object {
        val CONCAT_KEYS = setOf("text", "summary", "data")
    }
}
