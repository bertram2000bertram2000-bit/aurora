package com.aurora.agent.plugins

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the rest of the app sees: the installed plugins and which of them count as enabled.
 *
 * Safe mode is the emergency stop — when it is on, every plugin reads as disabled whatever its own
 * manifest says, so a plugin that breaks the chat can still be reached and turned off. The flag is
 * persisted by the store and survives restarts.
 */
class PluginRegistry(val store: PluginStore) {

    /** One installed plugin as the UI and the tools see it. */
    data class PluginInfo(val manifest: PluginManifest, val revision: Int, val enabled: Boolean)

    private val _plugins = MutableStateFlow<List<PluginInfo>>(emptyList())
    private val _safeMode = MutableStateFlow(store.safeMode())

    val plugins: StateFlow<List<PluginInfo>> = _plugins.asStateFlow()
    val safeMode: StateFlow<Boolean> = _safeMode.asStateFlow()

    init {
        refresh()
    }

    /** Re-reads the store. Called after every mutation so the flow is never stale. */
    private fun refresh() {
        val safe = store.safeMode()
        _safeMode.value = safe
        _plugins.value = store.loadAll().map { (manifest, revision) ->
            PluginInfo(manifest, revision, manifest.enabled && !safe)
        }
    }

    fun setSafeMode(on: Boolean): PluginStore.PluginResult {
        val result = store.setSafeMode(on)
        refresh()
        return result
    }

    fun setEnabled(id: String, enabled: Boolean): PluginStore.PluginResult {
        val result = store.setEnabled(id, enabled)
        refresh()
        return result
    }

    fun install(manifestText: String, files: Map<String, ByteArray>, builtInToolNames: Set<String>): PluginStore.PluginResult {
        val result = store.install(manifestText, files, builtInToolNames)
        refresh()
        return result
    }

    fun delete(id: String): PluginStore.PluginResult {
        val result = store.delete(id)
        refresh()
        return result
    }

    fun rollback(id: String, slot: Int): PluginStore.PluginResult {
        val result = store.rollback(id, slot)
        refresh()
        return result
    }

    /** The plugins whose contributions are active right now (none while safe mode is on). */
    fun enabled(): List<PluginInfo> = _plugins.value.filter { it.enabled }
}
