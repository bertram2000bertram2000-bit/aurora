package com.aurora.agent.data

import com.aurora.agent.model.ApiFormat
import com.aurora.agent.model.DemoModels
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.Providers
import com.aurora.agent.provider.ModelLister
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ModelListState(
    val models: List<ModelInfo> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val fetchedAt: Long = 0L,
)

/** Live model lists per provider, fetched with the user's key and cached for offline use. */
class ModelRepository(private val store: SettingsStore) {

    private val _lists = MutableStateFlow(initial())
    val lists: StateFlow<Map<String, ModelListState>> = _lists.asStateFlow()

    private fun initial(): Map<String, ModelListState> = Providers.withDemo.associate { p ->
        p.id to when {
            p.format == ApiFormat.MOCK -> ModelListState(DemoModels.list, fetchedAt = 1L)
            else -> store.cachedModels(p.id)?.let { (list, at) -> ModelListState(list, fetchedAt = at) }
                ?: ModelListState()
        }
    }

    suspend fun refresh(providerId: String) {
        val preset = Providers.byId(providerId) ?: return
        if (preset.format == ApiFormat.MOCK) return
        setState(providerId) { it.copy(loading = true, error = null) }
        try {
            val settings = store.state.value
            val models = ModelLister.list(preset, settings.baseUrl(preset), store.apiKey(providerId))
            store.saveModels(providerId, models)
            setState(providerId) { ModelListState(models, loading = false, error = null, fetchedAt = System.currentTimeMillis()) }
            // Keep the selected model's metadata current.
            val selected = store.state.value.selectedModel
            if (selected != null && selected.providerId == providerId) {
                models.firstOrNull { it.id == selected.id }?.let { store.selectModel(it) }
            }
        } catch (e: CancellationException) {
            setState(providerId) { it.copy(loading = false) }
            throw e
        } catch (e: Exception) {
            setState(providerId) { it.copy(loading = false, error = e.message ?: e.toString()) }
        }
    }

    fun clear(providerId: String) {
        store.clearModels(providerId)
        setState(providerId) { ModelListState() }
    }

    private fun setState(id: String, f: (ModelListState) -> ModelListState) {
        _lists.update { m -> m + (id to f(m[id] ?: ModelListState())) }
    }
}
