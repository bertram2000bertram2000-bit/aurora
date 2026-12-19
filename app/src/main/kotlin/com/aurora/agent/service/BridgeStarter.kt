package com.aurora.agent.service

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.aurora.agent.provider.DebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Brings both bridges up in the background whenever Aurora is opened: the Shizuku bridge and the Termux bridge. Neither blocks
 * the screen, and a failure goes to the Debug log.
 *
 * Before 1.19.2 the Shizuku half ran once in `onStart` and asked `Shizuku.pingBinder()` right away. On a cold start Shizuku hands
 * its Binder to the app a moment *after* the activity starts, so the answer was "not running", nothing was connected, and the
 * next try was blocked for a minute. Now a sticky listener connects the bridge the moment Shizuku's Binder arrives (at start, or
 * later when Shizuku is started or restarted while Aurora is open) and when the permission is granted.
 *
 * The Termux half used to start the bridge inside the start command's own process group, so the clean-up of a start that took
 * too long (or Termux stopping the command) killed the bridge it had just started. [TermuxRunner.startBridge] now detaches it.
 */
object BridgeStarter {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listening = AtomicBoolean(false)
    private val shizukuLock = Mutex()
    private val termuxBusy = AtomicBoolean(false)
    @Volatile private var termuxOkAt = 0L
    @Volatile private var termuxTriedAt = 0L
    @Volatile private var app: Context? = null

    /** A Termux bridge that answered within this time isn't checked again on every reopen. */
    private const val TERMUX_OK_GAP_MS = 60_000L
    /** After a failed start, the next reopen may try again this soon. */
    private const val TERMUX_RETRY_GAP_MS = 10_000L

    fun start(context: Context) {
        val appContext = context.applicationContext
        app = appContext
        listen()
        connectShizuku("app opened")
        startTermux(appContext)
    }

    /** Retry immediately once the user approves Termux's RUN_COMMAND permission.
     * The first onStart attempt may still be in flight, so wait for it to finish.
     */
    fun onTermuxPermissionGranted(context: Context) {
        scope.launch {
            while (termuxBusy.get()) delay(200)
            termuxTriedAt = 0L
            startTermux(context.applicationContext)
        }
    }

    /** Registered once per process: Shizuku calls these as soon as its Binder arrives or the permission is answered. */
    private fun listen() {
        if (!listening.compareAndSet(false, true)) return
        runCatching {
            Shizuku.addBinderReceivedListenerSticky { connectShizuku("Shizuku became available") }
            Shizuku.addRequestPermissionResultListener { _, result ->
                if (result == PackageManager.PERMISSION_GRANTED) connectShizuku("permission granted")
            }
        }.onFailure { DebugLog.info("device", "Couldn't listen for Shizuku: ${it.message ?: it.javaClass.simpleName}") }
    }

    private fun connectShizuku(why: String) {
        val context = app ?: return
        scope.launch {
            // One connect at a time; a second call while one runs finds the bridge already up.
            shizukuLock.withLock {
                val status = SystemAccess.status()
                if (!status.running || !status.permitted) return@withLock
                runCatching { SystemAccess.warmUp(context) }
                    .onSuccess {
                        DebugLog.info("device", "Shizuku bridge connected ($why)")
                        keepTermuxAlive(context)
                    }
                    .onFailure { DebugLog.info("device", "Shizuku bridge not connected ($why): ${it.message ?: it.javaClass.simpleName}") }
            }
        }
    }

    private fun startTermux(context: Context) {
        val now = System.currentTimeMillis()
        if (now - termuxOkAt < TERMUX_OK_GAP_MS) return
        if (now - termuxTriedAt < TERMUX_RETRY_GAP_MS) return
        if (!termuxBusy.compareAndSet(false, true)) return
        termuxTriedAt = now
        scope.launch {
            try {
                val ok = runCatching { TermuxBridge.ensureRunning(context) }
                    .onFailure { DebugLog.info("termux", "Termux bridge check failed at start: ${it.message ?: it.javaClass.simpleName}") }
                    .getOrDefault(false)
                if (ok) {
                    termuxOkAt = System.currentTimeMillis()
                    // Also wake the local search service when Aurora opens. The existing SearXNG
                    // idle watcher still shuts it down after inactivity to conserve RAM.
                    val searchUrl = com.aurora.agent.data.AppGraph.store(context).state.value.searxngUrl
                    Searxng.warmUp(context, searchUrl)
                    // Also bring Tor up (detached, through Termux) so web_search goes through it when it's there.
                    Tor.warmUp(context)
                }
            } finally {
                termuxBusy.set(false)
            }
        }
    }

    /**
     * Android 12 and later kill the child processes of an app that is in the background ("phantom processes"), which is what
     * the Termux bridge is once Termux itself is closed: it then dies a while after you leave Termux. With Shizuku this is
     * switched off once, the same switch as Developer options → "Disable child process restrictions". Only when the Termux
     * bridge is in use, only once per install, and logged.
     */
    private suspend fun keepTermuxAlive(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (!TermuxBridge.everSeen(context)) return
        val prefs = context.getSharedPreferences("bridge_starter", Context.MODE_PRIVATE)
        if (prefs.getBoolean("phantomOff", false)) return
        val cmd = if (Build.VERSION.SDK_INT >= 32) {
            // Android reads this as an integer; the string "false" makes getInt fall back to the default (on),
            // so the phantom-process killer stayed active and SIGTERM'd the Termux bridge. 0 really turns it off.
            // The Doze whitelist keeps Termux (and so the bridge) from being frozen in the background.
            "settings put global settings_enable_monitor_phantom_procs 0; cmd deviceidle whitelist +com.termux"
        } else {
            "device_config set_sync_disabled_for_tests persistent; device_config put activity_manager max_phantom_processes 2147483647"
        }
        val r = runCatching { SystemAccess.run(context, com.aurora.agent.model.newId(), cmd, "/", 15) }.getOrNull()
        if (r != null && !r.has("error") && r.optInt("exit_code", -1) == 0) {
            prefs.edit().putBoolean("phantomOff", true).apply()
            DebugLog.info("termux", "Turned off Android's child-process limit so the Termux bridge isn't killed in the background", listOf("command" to cmd))
        } else {
            DebugLog.info("termux", "Couldn't turn off Android's child-process limit", listOf("command" to cmd, "result" to (r?.toString() ?: "no answer")))
        }
    }
}
