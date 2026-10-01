package com.aurora.agent.provider

import android.content.Context
import com.aurora.agent.data.Settings
import com.aurora.agent.data.SettingsStore
import com.aurora.agent.model.ApiFormat
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.Providers
import com.aurora.agent.model.apiFormatFor
import com.aurora.agent.tools.ToolSpec
import kotlinx.coroutines.flow.Flow

/** One model backend. */
interface Provider {
    val name: String

    /**
     * Streams one model turn. [tools] may be empty, in which case none are offered.
     * [sessionId] is stable for the whole chat; providers that route by cache key use it.
     */
    fun stream(history: List<ChatMessage>, systemPrompt: String, tools: List<ToolSpec>, sessionId: String): Flow<ModelEvent>
}

object ProviderFactory {
    /** Builds the adapter for [model]. Throws [ApiException] with a user-facing message if setup is missing. */
    fun create(context: Context, model: ModelInfo, settings: Settings, store: SettingsStore): Provider {
        val preset = Providers.byId(model.providerId)
            ?: throw ApiException(null, "Unknown provider \"${model.providerId}\".")
        if (preset.format == ApiFormat.MOCK) return MockProvider()
        val key = store.apiKey(preset.id)
        if (preset.needsKey && key.isNullOrBlank()) {
            throw ApiException(null, "No API key saved for ${preset.name}. Add one in Settings.")
        }
        val base = settings.baseUrl(preset).trim().trimEnd('/')
        if (base.isEmpty()) throw ApiException(null, "Set a base URL for ${preset.name} in Settings.")
        val encoder = AttachmentEncoder(context.applicationContext)
        return when (apiFormatFor(preset, model)) {
            ApiFormat.ANTHROPIC -> AnthropicProvider(preset, base, key, model, settings, encoder)
            ApiFormat.RESPONSES -> ResponsesProvider(preset, base, key, model, settings, encoder)
            ApiFormat.GOOGLE -> GeminiProvider(preset.id, base, key, model, settings, encoder)
            ApiFormat.OPENAI, ApiFormat.MOCK -> OpenAiCompatProvider(preset, base, key, model, settings, encoder)
        }
    }
}
