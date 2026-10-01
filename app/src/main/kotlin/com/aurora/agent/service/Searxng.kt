package com.aurora.agent.service

import android.content.Context
import com.aurora.agent.connectors.Net
import kotlinx.coroutines.delay

/**
 * SearXNG, the self-hosted metasearch engine, running in Termux (inside proot-distro Debian) on
 * 127.0.0.1:8888. Aurora's web_search asks it first and falls back to DuckDuckGo. When it isn't
 * running, Aurora starts it through the Termux bridge, at most every two minutes.
 */
object Searxng {
    const val DEFAULT_URL = "http://127.0.0.1:8888"

    @Volatile private var lastStart = 0L

    /** The one-time Termux command that installs and autostarts SearXNG. */
    fun setupCommand(context: Context): String =
        context.assets.open("searxng-setup.sh").bufferedReader().use { it.readText() }

    suspend fun healthy(base: String): Boolean = runCatching {
        Net.request("GET", base.trimEnd('/') + "/healthz", timeoutMs = 2_500, maxBytes = 4096).code in 200..299
    }.getOrDefault(false)

    /**
     * True when SearXNG answers. A local one that isn't running is started through Termux
     * (the script the setup command installed) and given up to 20 seconds to come up.
     */
    suspend fun ensureRunning(context: Context, base: String): Boolean {
        if (healthy(base)) return true
        val local = base.contains("127.0.0.1") || base.contains("localhost")
        if (!local || !TermuxRunner.isInstalled(context) || !TermuxRunner.hasPermission(context)) return false
        val now = System.currentTimeMillis()
        if (now - lastStart < 120_000) return false
        lastStart = now
        val r = runCatching {
            TermuxRunner.run(context, "[ -x ~/.aurora/searxng.sh ] && (nohup bash ~/.aurora/searxng.sh >/dev/null 2>&1 &)", null, 15)
        }.getOrNull() ?: return false
        if (r.error != null || r.exitCode != 0) return false
        repeat(14) {
            delay(1_500)
            if (healthy(base)) return true
        }
        return false
    }
}
