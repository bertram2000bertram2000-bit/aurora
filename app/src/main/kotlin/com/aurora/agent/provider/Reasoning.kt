package com.aurora.agent.provider

import com.aurora.agent.model.ApiFormat
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.ReasoningLevel
import com.aurora.agent.model.ThinkingMode

/**
 * Turns the person's reasoning level into the fields each API actually accepts. Pure: no network, no Android, so the tests run it.
 *
 * Rules that hold everywhere:
 *  - [ReasoningLevel.AUTO] changes nothing. What each provider sent before this setting existed is kept, field for field.
 *  - A model the provider says does not reason (`reasoning == false`) gets no reasoning field at all.
 *  - A level a provider's API refuses is retried one step lower, then without the field (see [lowerWord] and the `lower*` functions);
 *    the request is never lost because of this setting.
 */
object Reasoning {

    // ------------------------------------------------------------------ shared

    /**
     * Plans a provider refused and lowered, per chat, provider, model and chosen level. Without this every request of a chat
     * starts at the chosen level again, so a provider that refuses only some requests (DeepSeek refusing thinking when the
     * history lacks reasoning) gets two different request shapes in turn, and each one misses the cache the other wrote.
     * Changing the level (a new key) starts over at the new level. In memory only: an app restart tries the chosen level again.
     */
    private val settled = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private const val SETTLED_MAX = 512

    fun settledKey(sessionId: String, providerId: String, modelId: String, level: ReasoningLevel): String =
        "$sessionId|$providerId|$modelId|${level.name}"

    /** The plan settled for [key], or [fresh] when none was (or it was settled for another API's plan type). */
    fun <T : Any> recall(key: String, fresh: T): T {
        val v = settled[key] ?: return fresh
        return if (fresh.javaClass.isInstance(v)) fresh.javaClass.cast(v) else fresh
    }

    fun settle(key: String, plan: Any) {
        if (settled.size >= SETTLED_MAX) settled.clear()
        settled[key] = plan
    }

    /**
     * The level to ask for when the model accepts only [supported] (null: the model did not say, so the level is used as it is).
     * The highest accepted level not above [want]; if everything accepted is above it, the lowest accepted one; null if none.
     */
    fun clamp(want: ReasoningLevel, supported: Set<ReasoningLevel>?): ReasoningLevel? {
        if (supported == null) return want
        val ordered = supported.filter { it.asksForThinking }.sortedBy { it.ordinal }
        return ordered.lastOrNull { it.ordinal <= want.ordinal } ?: ordered.firstOrNull()
    }

    /** The next gentler effort word to try after a provider refused [word]; null when there is nothing gentler to try. */
    fun lowerWord(word: String): String? = when (word) {
        "max" -> "xhigh"
        "xhigh" -> "high"
        "none" -> "minimal"
        "minimal" -> "low"
        else -> null
    }

    private val NOT_ABOUT_REASONING = Regex(
        "context|too long|too many tokens|api.?key|unauthori|credit|quota|rate.?limit|not found|does not exist|content.?policy|safety|moderation",
        RegexOption.IGNORE_CASE,
    )
    private val REFUSAL = Regex(
        "reason|effort|think|budget|output_config|unsupported|not supported|invalid|unknown|unrecognized|extra|additional|not allowed|must be|enum|value",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Whether an error looks like the provider refusing a request field (an unsupported value, an unknown parameter) rather than a
     * problem that retrying with a gentler setting cannot fix (a bad key, no credit, a prompt that is too long).
     * Only asked after a request that carried a level the person chose, so an ordinary 400 costs at most a few quick retries.
     */
    fun refusesReasoning(code: Int?, message: String): Boolean =
        (code == 400 || code == 422) && REFUSAL.containsMatchIn(message) && !NOT_ABOUT_REASONING.containsMatchIn(message)

    // ------------------------------------------------------------------ Anthropic Messages API

    /**
     * [thinking] is the `thinking.type` ("adaptive" or "enabled"), [budgetTokens] its `budget_tokens` (manual mode only), [effort]
     * the `output_config.effort`. Null parts are not sent.
     */
    data class AnthropicPlan(val thinking: String?, val budgetTokens: Int?, val effort: String?) {
        companion object {
            val NONE = AnthropicPlan(null, null, null)
        }
    }

    /** Share of max_tokens a manual thinking budget may take; the rest is left for the answer. */
    private fun budgetShare(level: ReasoningLevel): Double = when (level) {
        ReasoningLevel.LOW -> 0.15
        ReasoningLevel.MEDIUM -> 0.35
        ReasoningLevel.HIGH -> 0.55
        ReasoningLevel.XHIGH -> 0.70
        else -> 0.80
    }

    private const val ANSWER_ROOM = 4096
    private const val MIN_BUDGET = 1024
    private const val MAX_BUDGET = 64_000

    /** A manual thinking budget (older Claude models): a share of max_tokens, at least 1,024, always leaving room for the answer. */
    fun budgetFor(level: ReasoningLevel, maxTokens: Int): Int? {
        if (!level.asksForThinking) return null
        val room = maxTokens - ANSWER_ROOM
        if (room < MIN_BUDGET) return null
        return minOf((maxTokens * budgetShare(level)).toInt(), room, MAX_BUDGET).coerceAtLeast(MIN_BUDGET)
    }

    fun anthropic(level: ReasoningLevel, model: ModelInfo, maxTokens: Int, showThinking: Boolean): AnthropicPlan {
        if (level == ReasoningLevel.AUTO) {
            // What 1.13.1 sent: thinking follows the "Show thinking" switch and what the models endpoint reports.
            if (!showThinking) return AnthropicPlan.NONE
            return when (model.thinking) {
                ThinkingMode.ADAPTIVE -> AnthropicPlan("adaptive", null, null)
                ThinkingMode.BUDGET ->
                    if (maxTokens > 2048) AnthropicPlan("enabled", (maxTokens / 2).coerceIn(1024, 16_000), null) else AnthropicPlan.NONE
                ThinkingMode.NONE, ThinkingMode.UNKNOWN -> AnthropicPlan.NONE
            }
        }
        // Off asks for no thinking. "disabled" is never sent: some models answer it with an error.
        if (level == ReasoningLevel.OFF) return AnthropicPlan.NONE
        val effort = model.efforts?.let { clamp(level, it)?.id }
        return when (model.thinking) {
            ThinkingMode.ADAPTIVE -> AnthropicPlan("adaptive", null, effort)
            ThinkingMode.BUDGET -> budgetFor(level, maxTokens)?.let { AnthropicPlan("enabled", it, effort) } ?: AnthropicPlan.NONE
            ThinkingMode.NONE, ThinkingMode.UNKNOWN -> AnthropicPlan.NONE
        }
    }

    /** A gentler plan after a refusal: a lower effort, then no effort, then no thinking; null when nothing is left. */
    fun lowerAnthropic(p: AnthropicPlan): AnthropicPlan? = when {
        p.effort != null -> p.copy(effort = lowerWord(p.effort))
        p.thinking != null -> AnthropicPlan.NONE
        else -> null
    }

    // ------------------------------------------------------------------ OpenAI Responses API

    /** [effort] is `reasoning.effort`; [summary] asks for the readable summary the chat shows as thinking. */
    data class ResponsesPlan(val effort: String?, val summary: Boolean)

    private fun word(level: ReasoningLevel): String? = when (level) {
        ReasoningLevel.AUTO -> null
        ReasoningLevel.OFF -> "none"
        else -> level.id
    }

    fun responses(level: ReasoningLevel, model: ModelInfo, showThinking: Boolean): ResponsesPlan {
        val summary = model.reasoning == true && showThinking
        if (model.reasoning == false) return ResponsesPlan(null, false)
        return ResponsesPlan(word(level), summary)
    }

    fun lowerResponses(p: ResponsesPlan): ResponsesPlan? = p.effort?.let { p.copy(effort = lowerWord(it)) }

    // ------------------------------------------------------------------ Chat Completions (OpenAI-compatible)

    enum class ChatFlavor {
        /** OpenRouter and Cline: one `reasoning` object for every model behind them. */
        OPENROUTER,

        /** DeepSeek's own parameters: a `thinking` switch and `reasoning_effort` of high or max. */
        DEEPSEEK,

        /** OpenAI, Google's compatible endpoint, Groq, Ollama, LM Studio and the like: `reasoning_effort`. */
        STANDARD,
    }

    /** [effort] goes into `reasoning.effort` (OpenRouter) or `reasoning_effort`; [thinking] is DeepSeek's `thinking.type`. */
    data class ChatPlan(val flavor: ChatFlavor, val effort: String?, val thinking: String?) {
        companion object {
            fun none(flavor: ChatFlavor) = ChatPlan(flavor, null, null)
        }
    }

    fun chatFlavor(presetId: String, model: ModelInfo): ChatFlavor = when {
        presetId == "openrouter" || presetId == "cline" -> ChatFlavor.OPENROUTER
        model.id.lowercase().contains("deepseek") -> ChatFlavor.DEEPSEEK
        else -> ChatFlavor.STANDARD
    }

    fun chat(level: ReasoningLevel, presetId: String, model: ModelInfo): ChatPlan {
        val flavor = chatFlavor(presetId, model)
        if (level == ReasoningLevel.AUTO || model.reasoning == false) return ChatPlan.none(flavor)
        return when (flavor) {
            ChatFlavor.OPENROUTER -> ChatPlan(flavor, word(level), null)
            ChatFlavor.DEEPSEEK -> when (level) {
                ReasoningLevel.OFF -> ChatPlan(flavor, null, "disabled")
                ReasoningLevel.XHIGH, ReasoningLevel.MAX -> ChatPlan(flavor, "max", "enabled")
                else -> ChatPlan(flavor, level.id, "enabled")
            }
            ChatFlavor.STANDARD -> {
                val w = when (level) {
                    ReasoningLevel.OFF -> "none"
                    // Only OpenAI's own API knows more than low, medium and high.
                    ReasoningLevel.XHIGH -> if (presetId == "openai") "xhigh" else "high"
                    ReasoningLevel.MAX -> if (presetId == "openai") "max" else "high"
                    else -> level.id
                }
                ChatPlan(flavor, w, null)
            }
        }
    }

    /** A gentler plan after a refusal: a lower effort word, then no effort, then (DeepSeek) no thinking switch; null when nothing is left. */
    fun lowerChat(p: ChatPlan): ChatPlan? = when {
        p.effort != null -> p.copy(effort = lowerWord(p.effort))
        p.thinking != null -> p.copy(thinking = null)
        else -> null
    }

    // ------------------------------------------------------------------ Gemini (generateContent)

    /** [level] is `thinkingConfig.thinkingLevel` (Gemini 3), [budget] is `thinkingConfig.thinkingBudget` (Gemini 2.5). Never both. */
    data class GeminiPlan(val level: String?, val budget: Int?) {
        companion object {
            val NONE = GeminiPlan(null, null)
        }
    }

    fun gemini(level: ReasoningLevel, model: ModelInfo): GeminiPlan {
        if (level == ReasoningLevel.AUTO || model.reasoning == false) return GeminiPlan.NONE
        val id = model.id.lowercase()
        val flash = id.contains("flash")
        return when {
            id.contains("gemini-3") -> GeminiPlan(
                when (level) {
                    ReasoningLevel.OFF -> if (flash) "minimal" else "low"
                    ReasoningLevel.LOW -> "low"
                    ReasoningLevel.MEDIUM -> "medium"
                    else -> "high"
                },
                null,
            )
            id.contains("gemini-2.5") -> GeminiPlan(
                null,
                when (level) {
                    ReasoningLevel.OFF -> 0
                    ReasoningLevel.LOW -> 1024
                    ReasoningLevel.MEDIUM -> 8192
                    ReasoningLevel.HIGH -> 24_576
                    // Flash models stop at 24,576 thinking tokens; Pro goes to 32,768.
                    else -> if (flash) 24_576 else 32_768
                },
            )
            else -> GeminiPlan.NONE
        }
    }

    /** Gemini refuses are rare and model-specific (Pro cannot turn thinking off): one step, straight to the model's default. */
    fun lowerGemini(p: GeminiPlan): GeminiPlan? = if (p == GeminiPlan.NONE) null else GeminiPlan.NONE

    // ------------------------------------------------------------------ what the picker tells the person

    /** One line under the level picker: what this level does for [model] over [format], or that it does nothing. */
    fun describe(level: ReasoningLevel, model: ModelInfo?, presetId: String?, format: ApiFormat?): String {
        if (model == null) return "Pick a model to see what the levels do for it."
        if (format == ApiFormat.MOCK) return "The offline demo ignores this."
        if (model.reasoning == false) return "${model.name} does not reason, so the level has no effect."
        val base = when (format) {
            ApiFormat.ANTHROPIC -> when (model.thinking) {
                ThinkingMode.ADAPTIVE ->
                    if (model.efforts == null) "Claude thinks adaptively. Open the model list once to load the levels this model accepts."
                    else if (model.efforts.none { it.asksForThinking }) "Claude thinks adaptively; this model has no effort levels, so the level is ignored."
                    else "Claude thinks adaptively; this model accepts: " + model.efforts.filter { it.asksForThinking }.sortedBy { it.ordinal }.joinToString(", ") { it.label } + "."
                ThinkingMode.BUDGET -> "Sets how many tokens Claude may spend thinking."
                ThinkingMode.NONE -> "${model.name} reports no thinking support, so the level has no effect."
                ThinkingMode.UNKNOWN -> "This model did not report thinking support, so the level is ignored."
            }
            ApiFormat.RESPONSES -> "Sent as the model's reasoning effort."
            ApiFormat.GOOGLE ->
                if (model.id.lowercase().let { it.contains("gemini-3") || it.contains("gemini-2.5") }) "Sent as Gemini's thinking level or budget."
                else "This Gemini model has no level control, so the level is ignored."
            ApiFormat.OPENAI, ApiFormat.MOCK, null -> when (chatFlavor(presetId.orEmpty(), model)) {
                ChatFlavor.OPENROUTER -> "Sent as OpenRouter's reasoning effort; models without reasoning ignore it."
                ChatFlavor.DEEPSEEK -> "Sent as DeepSeek's thinking switch and effort (high or max)."
                ChatFlavor.STANDARD -> "Sent as reasoning_effort. Servers that do not know it are retried without it."
            }
        }
        val tail = if (level == ReasoningLevel.AUTO) "" else " A level the model refuses is retried one step lower."
        return base + tail
    }
}
