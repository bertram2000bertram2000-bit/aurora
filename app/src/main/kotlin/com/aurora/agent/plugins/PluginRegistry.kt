package com.aurora.agent.plugins

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * What the rest of the app sees: the installed plugins and which of them count as enabled.
 *
 * Safe mode is the emergency stop — when it is on, every plugin reads as disabled whatever its own
 * manifest says, so a plugin that breaks the chat can still be reached and turned off. The flag is
 * persisted by the store and survives restarts.
 *
 * The boot grace is the second safety net, for the app's own start: for the first seconds of a
 * process no plugin contributes tools or prompt notes, whatever its state. A plugin that breaks
 * startup therefore cannot reach the app until the window has passed, and during the window the
 * user has a one-tap way to turn safe mode on. If the app ever crashed while plugins were active,
 * the next launch turns safe mode on by itself (see [noteCrashIfActive]).
 */
class PluginRegistry(
    val store: PluginStore,
    bootGraceSeconds: Int = 0,
) {

    /** One installed plugin as the UI and the tools see it. */
    data class PluginInfo(val manifest: PluginManifest, val revision: Int, val enabled: Boolean)

    companion object {
        /** How long a cold start waits before plugins count as enabled. */
        const val BOOT_GRACE_SECONDS = 10
    }

    private val _plugins = MutableStateFlow<List<PluginInfo>>(emptyList())
    private val _safeMode = MutableStateFlow(store.safeMode())
    private val _bootGrace = MutableStateFlow(0)
    private val bootScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var bootJob: Job? = null

    val plugins: StateFlow<List<PluginInfo>> = _plugins.asStateFlow()
    val safeMode: StateFlow<Boolean> = _safeMode.asStateFlow()

    /** Seconds left before plugins may run; 0 once they may. */
    val bootGrace: StateFlow<Int> = _bootGrace.asStateFlow()

    init {
        // A marker from a crash while plugins were active: recover into safe mode before anything runs.
        store.takeCrashMarker()?.let { store.setSafeMode(true, "crash") }
        refresh()
        startBootGrace(bootGraceSeconds)
    }

    private fun startBootGrace(seconds: Int) {
        if (seconds <= 0 || _plugins.value.isEmpty()) return
        _bootGrace.value = seconds
        bootJob = bootScope.launch {
            repeat(seconds) {
                delay(1000)
                _bootGrace.value = (_bootGrace.value - 1).coerceAtLeast(0)
            }
        }
    }

    /** Starts the plugins now instead of waiting the boot grace out. */
    fun endBootGrace() {
        bootJob?.cancel()
        bootJob = null
        _bootGrace.value = 0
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

    /**
     * The built-in tool names seen when a chat last built its tools. The editor validates a manifest
     * against these so a plugin written by hand cannot shadow a built-in either; before any chat has
     * run, a plugin tool could take a built-in's name, and the chat's own install path refuses it.
     */
    @Volatile
    private var builtIns: Set<String> = emptySet()

    val builtInToolNames: Set<String> get() = builtIns

    fun noteBuiltInToolNames(names: Set<String>) {
        if (names.isNotEmpty()) builtIns = names
    }

    /** Saves an edited manifest: full validation, references checked, enabled state kept, snapshot taken. */
    fun saveManifest(id: String, manifestText: String): PluginStore.PluginResult {
        val result = store.saveManifest(id, manifestText, builtIns)
        refresh()
        return result
    }

    fun deleteFile(id: String, path: String): PluginStore.PluginResult = store.deleteFile(id, path)

    fun renameFile(id: String, from: String, to: String): PluginStore.PluginResult = store.renameFile(id, from, to)

    /** The plugins whose contributions are active right now (none while booting; none in safe mode). */
    fun enabled(): List<PluginInfo> =
        if (_bootGrace.value > 0) emptyList() else _plugins.value.filter { it.enabled }

    /**
     * Called from the crash handler: when plugins are active right now, leaves the marker that makes
     * the next launch start in safe mode.
     */
    fun noteCrashIfActive() {
        if (_bootGrace.value > 0 || _safeMode.value) return
        if (_plugins.value.none { it.enabled }) return
        store.markCrashWhileActive()
    }
}
