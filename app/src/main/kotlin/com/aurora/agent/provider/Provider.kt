package com.aurora.agent.provider

import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ModelEvent
import kotlinx.coroutines.flow.Flow

/** One model backend. Real adapters (OpenAI-compatible, Anthropic, Gemini) arrive in milestone 2. */
interface Provider {
    val name: String
    fun stream(history: List<ChatMessage>): Flow<ModelEvent>
}
