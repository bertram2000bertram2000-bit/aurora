package com.aurora.agent.provider

import com.aurora.agent.data.Settings
import com.aurora.agent.model.ApiFormat
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.Providers
import com.aurora.agent.model.apiFormatFor

/**
 * Web search that the model's own maker runs (OpenAI, Anthropic, Google, xAI, Perplexity). Only
 * those models search natively; every other model (DeepSeek, Qwen, GLM, Kimi, LongCat, Llama…)
 * gets Aurora's free web_search tool. OpenRouter's paid fallback search (Exa) is never used:
 * the OpenRouter tool is sent with the native engine pinned, and only for models that have one.
 */
object NativeSearch {
    enum class Kind { OPENROUTER, ANTHROPIC }

    fun kind(model: ModelInfo?, settings: Settings): Kind? {
        if (model == null || !settings.nativeWebSearch) return null
        val preset = Providers.byId(model.providerId) ?: return null
        return when {
            preset.id == "openrouter" && hasNative(model.id) -> Kind.OPENROUTER
            preset.id == "anthropic" && apiFormatFor(preset, model) == ApiFormat.ANTHROPIC && claudeWithSearch(model.id) -> Kind.ANTHROPIC
            else -> null
        }
    }

    fun available(model: ModelInfo?, settings: Settings): Boolean = kind(model, settings) != null

    /** OpenRouter model ids ("vendor/model") whose maker runs its own web search. */
    internal fun hasNative(id: String): Boolean {
        val vendor = id.substringBefore('/').lowercase()
        val name = id.substringAfter('/').substringBefore(':').lowercase()
        return when (vendor) {
            "openai" -> Regex("^(gpt-4\\.1|gpt-5|o3|o4-mini|gpt-4o(-mini)?-search)").containsMatchIn(name)
            "anthropic" -> claudeWithSearch(name)
            "google" -> Regex("^gemini-([3-9]|\\d{2})").containsMatchIn(name)
            "x-ai" -> Regex("^grok-([4-9]|\\d{2})").containsMatchIn(name)
            "perplexity" -> true
            else -> false
        }
    }

    /** Claude 3.5 Haiku, 3.7 Sonnet and every Claude 4 or later have web search; older ones don't. */
    private fun claudeWithSearch(id: String): Boolean {
        val n = id.lowercase()
        if (!n.contains("claude")) return false
        return !Regex("claude-(2|instant|3-(haiku|sonnet|opus)|3[.-]5-sonnet)").containsMatchIn(n)
    }
}
