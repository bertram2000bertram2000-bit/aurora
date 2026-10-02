package com.aurora.agent.service

import android.content.Context
import com.aurora.agent.connectors.Net
import com.aurora.agent.provider.DebugLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SearXNG, the self-hosted metasearch engine, running directly in Termux on
 * 127.0.0.1:8888. Aurora's web_search asks it first and falls back to other free engines.
 *
 * When it isn't answering, Aurora rewrites the launcher (~/.aurora/searxng.sh, from the asset
 * searxng-start.sh) through Termux and runs it. The launcher starts SearXNG in its own session so
 * nothing that ends the calling command ends SearXNG, logs to ~/.aurora/searxng.log, and reports
 * running / starting / launched / not-installed. When SearXNG doesn't come up, the status carries
 * the actual reason and the last log lines.
 */
object Searxng {
    const val DEFAULT_URL = "http://127.0.0.1:8888"

    private val NOT_INSTALLED = Status(
        false,
        "SearXNG isn't installed in Termux yet. Copy the setup command, paste it into Termux, then come back here.",
        installed = false,
    )

    /** What the last check found. [installed] is false when the setup command hasn't been run. */
    data class Status(val ok: Boolean, val message: String, val installed: Boolean = true, val log: String = "")

    @Volatile private var lastLaunch = 0L
    @Volatile private var crashedAt = 0L
    @Volatile private var crashStatus: Status? = null
    @Volatile private var notInstalledAt = 0L

    /** The one-time Termux command that installs SearXNG, writes the launcher and starts it. */
    fun setupCommand(context: Context): String =
        asset(context, "searxng-setup.sh").replace("#AURORA_LAUNCHER#", asset(context, "searxng-start.sh").trimEnd('\n'))

    private fun asset(context: Context, name: String): String =
        context.assets.open(name).bufferedReader().use { it.readText() }

    /** Writes the current launcher to ~/.aurora/searxng.sh, then runs it with [arg]. */
    private fun launcherCommand(context: Context, arg: String): String =
        "mkdir -p ~/.aurora && cat > ~/.aurora/searxng.sh <<'AURORA_EOF'\n" +
            asset(context, "searxng-start.sh").trimEnd('\n') +
            "\nAURORA_EOF\nchmod +x ~/.aurora/searxng.sh && ~/.aurora/searxng.sh $arg"

    @Volatile private var lastTouch = 0L

    /**
     * Tells the launcher SearXNG was just used, so its idle timer starts over. At most once every two
     * minutes, and in the background, so a search never waits for it.
     */
    private fun markUsed(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastTouch < 120_000) return
        lastTouch = now
        Thread {
            runCatching { kotlinx.coroutines.runBlocking { TermuxRunner.run(context, "touch ~/.aurora/searxng.used", null, 10) } }
        }.start()
    }

    private fun isLocal(base: String) = base.contains("127.0.0.1") || base.contains("localhost")

    /** Null when SearXNG answers /healthz; otherwise why it doesn't, in plain words. */
    suspend fun probe(base: String, timeoutMs: Int = if (isLocal(base)) 2_000 else 6_000): String? = try {
        val r = Net.request("GET", base.trimEnd('/') + "/healthz", timeoutMs = timeoutMs, maxBytes = 4096)
        if (r.code in 200..299) null else "SearXNG answered HTTP ${r.code} at $base"
    } catch (e: CancellationException) {
        throw e
    } catch (e: java.net.ConnectException) {
        "Nothing is listening at $base (SearXNG isn't running)"
    } catch (e: java.net.SocketTimeoutException) {
        "SearXNG at $base didn't answer in time (still starting, or stuck)"
    } catch (e: Exception) {
        "Couldn't reach $base: ${e.message ?: e.javaClass.simpleName}"
    }

    /** Forgets what earlier checks found. For tests only. */
    internal fun resetState() {
        lastLaunch = 0; crashedAt = 0; crashStatus = null; notInstalledAt = 0; lastTouch = 0
    }

    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val warming = AtomicBoolean(false)

    /**
     * What a search can use right now, without waiting for anything to start. A running SearXNG answers yes
     * after one quick probe. One that isn't running is started in the background for a LATER search (a cold
     * start takes 10 to 30 s on a phone, and the free engines answer this search in about a second), and
     * the answer says so. A crash or a missing install within the last minutes is reported as it was found,
     * without trying again.
     */
    suspend fun available(context: Context, base: String): Status {
        val why = probe(base, timeoutMs = if (isLocal(base)) 1_000 else 3_000)
        if (why == null) {
            if (isLocal(base)) markUsed(context)
            return Status(true, "SearXNG is running")
        }
        if (!isLocal(base)) return Status(false, why)
        val now = System.currentTimeMillis()
        if (now - crashedAt < 10 * 60_000) crashStatus?.let { return it }
        if (now - notInstalledAt < 2 * 60_000) return NOT_INSTALLED
        warmUp(context, base)
        return Status(false, "SearXNG was asleep and is starting now; it will be ready for a later search")
    }

    /** Starts a local SearXNG in the background, once at a time. Never waits and never throws. */
    fun warmUp(context: Context, base: String) {
        if (!isLocal(base) || !warming.compareAndSet(false, true)) return
        warmScope.launch {
            try {
                ensureRunning(context, base, waitMs = 60_000)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLog.warn("searxng", "Background start failed", listOf("error" to (e.message ?: e.javaClass.simpleName)))
            } finally {
                warming.set(false)
            }
        }
    }

    /**
     * Makes sure SearXNG answers, starting a local one through Termux when needed and waiting up to
     * [waitMs] for it. [force] retries even right after a crash (the Settings "Check" button).
     */
    suspend fun ensureRunning(context: Context, base: String, waitMs: Long, force: Boolean = false): Status {
        val first = probe(base)
        if (first == null) {
            if (isLocal(base)) markUsed(context)
            return Status(true, "SearXNG is running")
        }
        if (!isLocal(base)) return Status(false, first)
        val now = System.currentTimeMillis()
        // It crashed recently: don't make every search wait for another doomed start.
        if (!force && now - crashedAt < 10 * 60_000) crashStatus?.let { return it }
        if (!force && now - notInstalledAt < 2 * 60_000) return NOT_INSTALLED

        if (force || now - lastLaunch > 20_000) {
            lastLaunch = now
            val r = TermuxRunner.run(context, launcherCommand(context, "start"), null, 25)
            if (r.error != null) return Status(false, "Couldn't start SearXNG through Termux: ${r.error}")
            val out = r.stdout.trim()
            if (out.contains("not-installed")) {
                notInstalledAt = System.currentTimeMillis()
                return NOT_INSTALLED
            }
            notInstalledAt = 0
            if (r.exitCode != 0 || out.isEmpty()) {
                return Status(false, "The SearXNG launcher failed (exit ${r.exitCode}): " + (r.stderr.trim().ifEmpty { out }).take(400))
            }
        }

        val deadline = System.currentTimeMillis() + waitMs
        var polls = 0
        while (System.currentTimeMillis() < deadline) {
            delay(1_500)
            if (probe(base) == null) {
                crashedAt = 0
                crashStatus = null
                return Status(true, "SearXNG is running")
            }
            // Every ~10 s: if the process is gone, stop waiting and report why.
            if (++polls % 6 == 0) {
                val s = TermuxRunner.run(context, "~/.aurora/searxng.sh status", null, 10)
                if (s.error == null && s.stdout.trim() == "stopped") break
            }
        }

        // Still not answering: find out whether it's booting or died, and why.
        val st = TermuxRunner.run(
            context,
            "~/.aurora/searxng.sh status; echo '---'; tail -n 20 ~/.aurora/searxng.log 2>/dev/null",
            null,
            15,
        )
        if (st.error != null) {
            val why = probe(base) ?: return Status(true, "SearXNG is running")
            return Status(false, "$why. Couldn't ask Termux why: ${st.error}")
        }
        val state = st.stdout.substringBefore("---").trim()
        val log = st.stdout.substringAfter("---", "").trim()
        val reason = probe(base) ?: return Status(true, "SearXNG is running")
        return when {
            state.startsWith("running") -> Status(true, "SearXNG is running")
            state.startsWith("starting") -> {
                val secs = state.removePrefix("starting").trim().toIntOrNull()
                Status(false, "SearXNG is still starting" + (secs?.let { " (${it}s so far)" } ?: "") + ". Its latest startup messages are below.", log = log)
            }
            else -> {
                val s = Status(false, "SearXNG started but then stopped (crashed or was closed). $reason. Its log is below.", log = log)
                crashedAt = System.currentTimeMillis()
                crashStatus = s
                DebugLog.warn("searxng", "SearXNG didn't start", listOf("reason" to reason), log.takeLast(3000))
                s
            }
        }
    }
}
