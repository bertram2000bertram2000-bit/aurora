package com.aurora.agent.service

import android.content.Context
import com.aurora.agent.provider.DebugLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Starts Tor on the phone through Termux, the same way [BridgeStarter] brings the Termux bridge up
 * when Aurora opens: Aurora writes the launcher (~/.aurora/tor-on.sh, from the asset tor-on.sh) and
 * runs it. Tor then answers on 127.0.0.1:9050, and web_search uses it whenever it is up (see
 * WebTools and Net.torAvailable). The launcher detaches Tor, so the command returns at once.
 */
object Tor {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val warming = AtomicBoolean(false)

    /** At most one start attempt this often, so a start that fails isn't retried on every search. */
    @Volatile private var lastTry = 0L
    private const val RETRY_GAP_MS = 60_000L

    /** Starts Tor in the background if it isn't running. Never waits and never throws. */
    fun warmUp(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastTry < RETRY_GAP_MS) return
        if (!warming.compareAndSet(false, true)) return
        lastTry = now
        val app = context.applicationContext
        scope.launch {
            try {
                val script = app.assets.open("tor-on.sh").bufferedReader().use { it.readText() }
                val cmd = "mkdir -p ~/.aurora && cat > ~/.aurora/tor-on.sh <<'AURORA_EOF'\n" + script.trimEnd('\n') +
                    "\nAURORA_EOF\nchmod +x ~/.aurora/tor-on.sh && ~/.aurora/tor-on.sh"
                val r = TermuxRunner.run(app, cmd, null, 30)
                if (r.error != null) {
                    DebugLog.warn("tor", "Couldn't start Tor through Termux: ${r.error}")
                } else {
                    DebugLog.info("tor", "Tor start: " + r.stdout.trim().take(120))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLog.warn("tor", "Couldn't start Tor: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                warming.set(false)
            }
        }
    }
}
