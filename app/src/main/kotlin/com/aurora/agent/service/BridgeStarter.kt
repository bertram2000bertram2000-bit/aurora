package com.aurora.agent.service

import android.content.Context
import com.aurora.agent.provider.DebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Brings both bridges up in the background whenever Aurora is opened: the Shizuku bridge (connected ahead of the first command)
 * and the Termux bridge (started through Termux when it isn't answering). Neither blocks the screen, a failure is only logged,
 * and it runs at most once a minute however often the app is reopened.
 */
object BridgeStarter {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean(false)
    @Volatile private var lastStart = 0L
    private const val MIN_GAP_NS = 60_000_000_000L

    fun start(context: Context) {
        val app = context.applicationContext
        val now = System.nanoTime()
        if (lastStart != 0L && now - lastStart < MIN_GAP_NS) return
        if (!busy.compareAndSet(false, true)) return
        lastStart = now
        scope.launch {
            try {
                coroutineScope {
                    launch {
                        runCatching { SystemAccess.warmUp(app) }
                            .onFailure { DebugLog.info("device", "Shizuku bridge not connected at start: ${it.message ?: it.javaClass.simpleName}") }
                    }
                    launch {
                        runCatching { TermuxBridge.ensureRunning(app) }
                            .onFailure { DebugLog.info("termux", "Termux bridge check failed at start: ${it.message ?: it.javaClass.simpleName}") }
                    }
                }
            } finally {
                busy.set(false)
            }
        }
    }
}
