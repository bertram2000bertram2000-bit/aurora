package com.aurora.agent.ui.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aurora.agent.data.AppGraph
import com.aurora.agent.data.ModelListState
import com.aurora.agent.data.PromptProfile
import com.aurora.agent.data.Settings
import com.aurora.agent.model.ModelInfo
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class SettingsViewModel(app: Application) : AndroidViewModel(app) {
    private val store = AppGraph.store(app)
    private val repo = AppGraph.models(app)

    val settings: StateFlow<Settings> = store.state
    val modelLists: StateFlow<Map<String, ModelListState>> = repo.lists

    /**
     * Saves what was typed and immediately fetches the model list, which doubles as a key check.
     * A blank [key] keeps the stored one.
     */
    fun saveProvider(providerId: String, key: String, baseUrl: String) {
        if (key.isNotBlank()) store.setApiKey(providerId, key)
        store.setBaseUrl(providerId, baseUrl)
        viewModelScope.launch { repo.refresh(providerId) }
    }

    fun removeKey(providerId: String) {
        store.setApiKey(providerId, null)
        repo.clear(providerId)
    }

    fun savePrompt(id: String?, name: String, text: String) {
        val profile = PromptProfile(id ?: store.newPromptId(), name.trim().ifBlank { "Untitled" }, text)
        store.upsertPrompt(profile)
        if (id == null) store.setActivePrompt(profile.id)
    }

    fun deletePrompt(id: String) = store.deletePrompt(id)

    fun setActivePrompt(id: String) = store.setActivePrompt(id)

    fun setShowThinking(show: Boolean) = store.setShowThinking(show)

    fun setReasoning(level: com.aurora.agent.model.ReasoningLevel) = store.setReasoning(level)

    fun setMaxOutputTokens(n: Int) = store.setMaxOutputTokens(n)

    fun setCacheLongTtl(long: Boolean) = store.setCacheLongTtl(long)

    fun setTimeouts(tool: Int, command: Int, max: Int) = store.setTimeouts(tool, command, max)

    fun setSubagentsEnabled(on: Boolean) = store.setSubagentsEnabled(on)

    fun setSubagentModel(m: ModelInfo?) = store.setSubagentModel(m)

    fun setSubagentPrompt(id: String?) = store.setSubagentPrompt(id)

    fun setMaxParallelSubagents(n: Int) = store.setMaxParallelSubagents(n)

    fun setNativeWebSearch(on: Boolean) = store.setNativeWebSearch(on)

    fun setSearxngUrl(url: String) = store.setSearxngUrl(url)

    fun setPerfMode(mode: com.aurora.agent.service.PerfMode) = store.setPerfMode(mode)

    fun refreshModels(providerId: String) {
        viewModelScope.launch { repo.refresh(providerId) }
    }
}
