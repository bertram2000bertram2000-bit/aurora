package com.aurora.agent.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import com.aurora.agent.model.newId
import com.aurora.agent.provider.DebugLog
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** What came back from one Termux command. */
data class TermuxResult(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    /** Termux-side failure (e.g. command not found, not allowed), separate from the command's own exit code. */
    val error: String?,
    val stdoutTruncated: Boolean,
    /** The bridge refused the connection before anything was sent, so the command did not run and another route may be tried. */
    val bridgeGone: Boolean = false,
)

/**
 * Runs shell commands in the user's Termux through its RUN_COMMAND API, so the agent gets
 * a real Linux environment: bash, Python, pip, git, Node and anything installed there.
 *
 * Setup the user does once: in Termux, allow external apps
 * (`allow-external-apps = true` in ~/.termux/termux.properties) and run termux-setup-storage;
 * in Android, grant Aurora the "Run commands in Termux environment" permission.
 */
object TermuxRunner {
    const val PACKAGE = "com.termux"
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    private const val SERVICE = "com.termux.app.RunCommandService"
    private const val ACTION = "com.termux.RUN_COMMAND"
    private const val PREFIX = "/data/data/com.termux/files/usr/bin/"
    const val HOME = "/data/data/com.termux/files/home"
    internal const val EXTRA_EXEC_ID = "aurora_exec_id"

    private val pending = ConcurrentHashMap<String, CompletableDeferred<Bundle?>>()

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Null when the permission route is usable; otherwise why not. */
    fun problem(context: Context): String? = when {
        !isInstalled(context) -> "Termux isn't installed. Install it from F-Droid or GitHub (not the Play Store build)."
        !hasPermission(context) -> "Aurora doesn't have the \"Run commands in Termux\" permission."
        else -> null
    }

    /**
     * Runs [command] with bash in [workdir], killed after [timeoutSec]. Uses the Aurora bridge in
     * Termux when it's running (no Android permission needed), otherwise Termux's RUN_COMMAND
     * intent if that permission is granted. Cancelling the coroutine (Stop, or the app's own time
     * limit) kills the command and everything it started.
     */
    private val gate = Semaphore(GovernorPolicy.GATE_PERMITS)
    private val gateEntry = Mutex()

    /**
     * How many foreground commands run at once follows the [Governor] plan (two when the phone needs protecting, up
     * to four when it is idle). Each command takes a share of [GovernorPolicy.GATE_PERMITS]. Permits are collected under
     * one lock, so two commands can never each hold part of what the other needs.
     */
    internal suspend fun <T> inSlot(permits: Int, block: suspend () -> T): T {
        var held = 0
        try {
            gateEntry.withLock { repeat(permits) { gate.acquire(); held++ } }
            return block()
        } finally {
            repeat(held) { gate.release() }
        }
    }

    /**
     * Runs [block] only if no foreground command is running or waiting right now, and keeps new ones from starting until it is
     * done; null if the phone is busy. Used for things that restart the bridge, which would cut a running command short.
     */
    internal suspend fun <T> ifIdle(block: suspend () -> T): T? {
        var held = 0
        try {
            gateEntry.withLock {
                repeat(GovernorPolicy.GATE_PERMITS) {
                    if (!gate.tryAcquire()) return null
                    held++
                }
            }
            return block()
        } finally {
            repeat(held) { gate.release() }
        }
    }

    suspend fun run(context: Context, command: String, workdir: String?, timeoutSec: Int): TermuxResult {
        val plan = Governor.current()
        return inSlot(GovernorPolicy.permitsFor(plan.commandSlots)) {
            runPrepared(context, PerformanceShell.wrap(command, plan), workdir, timeoutSec)
        }
    }

    /** Job status/Stop must remain responsive when both command slots are occupied. Internal scripts only. */
    internal suspend fun control(context: Context, command: String, workdir: String?, timeoutSec: Int): TermuxResult =
        runPrepared(context, PerformanceShell.wrap(command), workdir, timeoutSec)

    private suspend fun runPrepared(context: Context, command: String, workdir: String?, timeoutSec: Int): TermuxResult {
        if (TermuxBridge.reachable(context)) {
            val r = TermuxBridge.run(context, command, workdir, timeoutSec)
            // Connection refused means the bridge stopped since the last check and nothing was sent, so the
            // command has not run: go on to the other routes instead of reporting a failure.
            if (!r.bridgeGone) return r
        }
        if (isInstalled(context) && hasPermission(context)) return runViaIntent(context, command, workdir, timeoutSec)
        val why = when {
            !isInstalled(context) -> "Termux isn't installed. Install it from F-Droid or GitHub (not the Play Store build)."
            TermuxBridge.everSeen(context) -> "The Aurora bridge in Termux isn't running. Open the Termux app once (it starts the bridge), then try again."
            else -> "Termux isn't connected yet. In Aurora: Settings → Tools & terminal → copy the setup command, paste it into Termux, then tap Test."
        }
        DebugLog.warn("termux", "Termux not reachable", listOf("problem" to why))
        return TermuxResult(null, "", "", why, false)
    }

    /** Starts the Aurora bridge in Termux through the RUN_COMMAND route (the bridge itself can't be asked while it is down). */
    internal suspend fun startBridge(context: Context): TermuxResult = runViaIntent(context, START_BRIDGE, null, 20)

    /**
     * Starts the bridge in a session of its own (like the update watchdog), so nothing that ends the start command reaches it:
     * not the command's own clean-up when it takes too long, and not Termux stopping the command. Before 1.19.2 the bridge was
     * started with `(nohup … &)`, which leaves it in the command's process group, so that clean-up killed it right away.
     */
    internal const val START_BRIDGE = "[ -f ~/.aurora/bridge.py ] || { echo AURORA_BRIDGE_NOT_INSTALLED; exit 2; }; " +
        "python -c 'import os,subprocess,sys; " +
        "subprocess.Popen([sys.executable, os.path.expanduser(\"~/.aurora/bridge.py\")], stdin=subprocess.DEVNULL, " +
        "stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True, close_fds=True)' && sleep 1"

    private suspend fun runViaIntent(context: Context, command: String, workdir: String?, timeoutSec: Int): TermuxResult {
        val id = newId()
        val done = CompletableDeferred<Bundle?>()
        pending[id] = done
        val pidFile = PREFIX.removeSuffix("bin/") + "tmp/aurora-$id.pid"
        var finished = false
        try {
            val resultIntent = Intent(context, TermuxResultReceiver::class.java).putExtra(EXTRA_EXEC_ID, id)
            val pi = PendingIntent.getBroadcast(
                context,
                id.hashCode(),
                resultIntent,
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val intent = Intent(ACTION)
                .setComponent(ComponentName(PACKAGE, SERVICE))
                .putExtra("com.termux.RUN_COMMAND_PATH", PREFIX + "bash")
                .putExtra(
                    "com.termux.RUN_COMMAND_ARGUMENTS",
                    // timeout leads its own process group, so killing it (see stop) takes the whole
                    // command tree down. Its pid goes to a file so a later Stop can find it.
                    arrayOf(
                        "-c",
                        "\"$2\" -k 5 \"$3\" \"$4\" -lc \"$5\" & p=\$!; echo \$p > \"$1\"; wait \$p; rc=\$?; rm -f \"$1\"; exit \$rc",
                        "aurora",
                        pidFile,
                        PREFIX + "timeout",
                        timeoutSec.toString(),
                        PREFIX + "bash",
                        command,
                    ),
                )
                .putExtra("com.termux.RUN_COMMAND_WORKDIR", workdir ?: HOME)
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                .putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "Aurora")
                .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", pi)
            try {
                context.startService(intent)
            } catch (e: IllegalStateException) {
                context.startForegroundService(intent)
            } catch (e: SecurityException) {
                DebugLog.error("termux", "Termux refused the command", listOf("error" to (e.message ?: "SecurityException")))
                return TermuxResult(
                    null, "", "",
                    "Termux refused the command. In Termux run: echo 'allow-external-apps = true' >> ~/.termux/termux.properties && termux-reload-settings",
                    false,
                )
            }
            val bundle = done.await()
            finished = true
            if (bundle == null) return TermuxResult(null, "", "", "Termux returned no result.", false)
            val err = bundle.getInt("err", -1)
            val errmsg = bundle.getString("errmsg")
            if (err > 0 && !errmsg.isNullOrBlank()) {
                DebugLog.warn("termux", "Termux reported an error", listOf("err" to err.toString(), "command" to command.take(300)), errmsg)
            }
            val stdout = bundle.getString("stdout").orEmpty()
            val stdoutLen = bundle.getString("stdout_original_length")?.toIntOrNull() ?: stdout.length
            return TermuxResult(
                exitCode = if (bundle.containsKey("exitCode")) bundle.getInt("exitCode") else null,
                stdout = stdout,
                stderr = bundle.getString("stderr").orEmpty(),
                error = if (err > 0 && !errmsg.isNullOrBlank()) errmsg else null,
                stdoutTruncated = stdoutLen > stdout.length,
            )
        } finally {
            pending.remove(id)
            if (!finished) kill(context, pidFile)
        }
    }

    /** Stops a command that is still running: TERM to its timeout process, which forwards it to the group. */
    private fun kill(context: Context, pidFile: String) {
        val intent = Intent(ACTION)
            .setComponent(ComponentName(PACKAGE, SERVICE))
            .putExtra("com.termux.RUN_COMMAND_PATH", PREFIX + "bash")
            .putExtra(
                "com.termux.RUN_COMMAND_ARGUMENTS",
                arrayOf("-c", "for i in 1 2 3 4 5 6; do [ -f \"$1\" ] && break; sleep 1; done; [ -f \"$1\" ] && kill -TERM \"\$(cat \"$1\")\" 2>/dev/null; rm -f \"$1\"", "aurora", pidFile),
            )
            .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
        runCatching { context.startService(intent) }
    }

    internal fun complete(id: String, result: Bundle?) {
        pending.remove(id)?.complete(result)
    }
}

/** Receives Termux's result through the PendingIntent passed with each command. */
class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(TermuxRunner.EXTRA_EXEC_ID) ?: return
        TermuxRunner.complete(id, intent.getBundleExtra("result"))
    }
}

/** What the bridge reports about itself. */
data class BridgeHealth(val version: Int, val storage: Boolean, val envCache: Boolean = false, val cores: Int = 0)

/**
 * The Aurora bridge: a small Python server the setup command installs in Termux. It listens on
 * 127.0.0.1 only and answers only requests with this install's secret token, so no other app can
 * use it. It needs no Android permission, which makes it work even when Android refuses Termux's
 * RUN_COMMAND permission. It starts whenever a Termux session opens.
 */
object TermuxBridge {
    private const val PORT = 8732
    private const val BASE = "http://127.0.0.1:8732"

    /** The bridge version this app ships: the VERSION inside [SCRIPT] (a test keeps the two equal). Older running bridges are replaced. */
    const val LATEST = 4

    private fun prefs(context: Context) = context.getSharedPreferences("aurora_termux", Context.MODE_PRIVATE)

    /** This install's secret, created once. */
    fun token(context: Context): String {
        val p = prefs(context)
        p.getString("token", null)?.let { return it }
        val bytes = ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }
        val t = bytes.joinToString("") { "%02x".format(it) }
        p.edit().putString("token", t).apply()
        return t
    }

    /** True once the bridge has answered at least once, so errors can say "open Termux" instead of "set up". */
    fun everSeen(context: Context): Boolean = prefs(context).getBoolean("seen", false)

    /** The files the bridge needs, written by a heredoc each; [suffix] makes them side files for an update. */
    private fun filesCommand(suffix: String, files: List<Pair<String, String>>): String = buildString {
        append("mkdir -p ~/.aurora ~/.termux\n")
        files.forEachIndexed { i, (name, text) ->
            val tag = "AURORA_EOF_$i"
            append("cat > ~/.aurora/").append(name).append(suffix).append(" <<'").append(tag).append("'\n")
            append(text)
            if (!text.endsWith("\n")) append("\n")
            append(tag).append("\n")
        }
    }

    /** `aurora-py`, the persistent Python session, on the PATH. */
    private val WRAPPER = ("P=\"§{PREFIX:-§HOME/.local}\"; mkdir -p \"§P/bin\" && " +
        "printf '#!%s/bin/sh\\nexec python \"§HOME/.aurora/pysession.py\" \"§@\"\\n' \"§P\" > \"§P/bin/aurora-py\" && chmod 755 \"§P/bin/aurora-py\"\n").replace('§', '$')

    /** The one-time command for Termux: storage access, Python, the bridge, and autostart. */
    fun setupCommand(context: Context): String = buildString {
        append(filesCommand("", listOf("bridge.py" to SCRIPT, "pysession.py" to TermuxScripts.PYSESSION)))
        append(WRAPPER)
        append("echo '").append(token(context)).append("' > ~/.aurora/token && chmod 600 ~/.aurora/token\n")
        append("missing=(); for tool in python node rg fd jq; do command -v \"\$tool\" >/dev/null 2>&1 || { case \"\$tool\" in rg) missing+=(ripgrep);; node) missing+=(nodejs-lts);; *) missing+=(\"\$tool\");; esac; }; done; ")
        append("[ \"\${#missing[@]}\" = 0 ] || pkg install -y \"\${missing[@]}\"\n")
        append("command -v python >/dev/null && ")
        append("(grep -q '^allow-external-apps' ~/.termux/termux.properties 2>/dev/null || echo 'allow-external-apps = true' >> ~/.termux/termux.properties)\n")
        append("grep -q 'aurora/bridge.py' ~/.bashrc 2>/dev/null || echo '(nohup python ~/.aurora/bridge.py >/dev/null 2>&1 &)' >> ~/.bashrc\n")
        append("(nohup python ~/.aurora/bridge.py >/dev/null 2>&1 &)\n")
        // No permanent wake lock: Aurora keeps the CPU awake itself, but only while it is working.
        append("termux-wake-unlock 2>/dev/null; [ -d ~/storage ] || termux-setup-storage\n")
        append("sleep 1 && echo 'Aurora bridge is running. Go back to Aurora and tap Test.'\n")
    }

    /**
     * Replaces a running, older bridge (and the Python session helper) with this app's, through that bridge. The new files go in
     * next to the old ones and are checked for syntax first; the old bridge is kept as bridge.py.prev. The swap itself is done by a
     * separate watchdog script, started detached after this command has returned: it starts the new bridge and, if that doesn't
     * answer as [expect], puts the old one back. The watchdog is not part of the bridge file, so it works even when the new bridge
     * is broken. The token, the autostart line and everything else stay as they were.
     */
    internal fun updateCommand(
        bridge: String = SCRIPT,
        pysession: String = TermuxScripts.PYSESSION,
        swap: String = TermuxScripts.SWAP,
        expect: Int = LATEST,
    ): String = buildString {
        append(filesCommand(".new", listOf("bridge.py" to bridge, "pysession.py" to pysession, "swap.py" to swap)))
        append(UPDATE_CHECK)
        append(WRAPPER)
        append(DETACH_SWAP).append(' ').append(expect).append('\n')
        append("echo AURORA_BRIDGE_UPDATED\n")
    }

    /** Starts the watchdog in a session of its own, so it outlives this command and nothing that stops the command reaches it. */
    private const val DETACH_SWAP = "python -c 'import subprocess,sys; subprocess.Popen([sys.executable, sys.argv[1], sys.argv[2]], " +
        "stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True, close_fds=True)' ~/.aurora/swap.py"

    private val UPDATE_CHECK = """
        for f in bridge pysession swap; do
          python -c 'import sys; compile(open(sys.argv[1]).read(), sys.argv[1], "exec")' ~/.aurora/§f.py.new || { rm -f ~/.aurora/bridge.py.new ~/.aurora/pysession.py.new ~/.aurora/swap.py.new; echo AURORA_BRIDGE_UPDATE_REJECTED §f; exit 1; }
        done
        if [ -f ~/.aurora/bridge.py ]; then cp -f ~/.aurora/bridge.py ~/.aurora/bridge.py.prev; fi
        mv -f ~/.aurora/pysession.py.new ~/.aurora/pysession.py && mv -f ~/.aurora/swap.py.new ~/.aurora/swap.py && mv -f ~/.aurora/bridge.py.new ~/.aurora/bridge.py || { echo AURORA_BRIDGE_UPDATE_FAILED; exit 1; }
    """.trimIndent().replace('§', '$') + "\n"

    /**
     * Older setup commands took a permanent Termux wake lock, which stopped the phone from sleeping
     * and made it run warm all day. Release it once; Aurora holds its own, only while working.
     */
    private fun releaseOldWakeLock(context: Context) {
        val p = prefs(context)
        if (p.getBoolean("wakeLockReleased", false)) return
        p.edit().putBoolean("wakeLockReleased", true).apply()
        Thread {
            runCatching {
                val conn = (URL("$BASE/run").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 1000
                    readTimeout = 15000
                    setRequestProperty("X-Aurora-Token", token(context))
                    setRequestProperty("Content-Type", "application/json")
                }
                val body = JSONObject().put("id", newId()).put("command", "termux-wake-unlock 2>/dev/null; true").put("timeout", 10)
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                conn.responseCode
                conn.disconnect()
            }
        }.start()
    }

    /** When (System.nanoTime) the last successful health check stops being trusted; 0 = not trusted. */
    @Volatile private var upUntil = 0L
    private const val UP_TRUST_NS = 30_000_000_000L

    private fun trustFor30s() { upUntil = System.nanoTime() + UP_TRUST_NS }
    private fun forgetUp() { upUntil = 0L }

    /**
     * Whether the bridge answers. A yes is trusted for 30 seconds, so a run of commands pays for one
     * health request instead of one per command (each is a new connection plus a thread in the bridge).
     * A command that finds the connection refused drops the trust at once, so a stopped bridge is
     * noticed on the very next command.
     */
    suspend fun reachable(context: Context): Boolean {
        val until = upUntil
        if (until != 0L && System.nanoTime() - until < 0) return true
        return health(context) != null
    }

    /** Null when the bridge isn't running or rejects the token. Always asks the bridge; also refreshes what [reachable] trusts. */
    suspend fun health(context: Context): BridgeHealth? = withContext(Dispatchers.IO) {
        val h = healthRequest(context)
        if (h != null) trustFor30s() else forgetUp()
        h
    }

    private fun healthRequest(context: Context): BridgeHealth? = healthRequestRaw(context)?.also { updateIfOlder(context, it) }

    /** Asks the bridge; does not start an update (the update itself uses this to watch for the new bridge). */
    private fun healthRequestRaw(context: Context): BridgeHealth? =
        runCatching {
            val conn = (URL("$BASE/health").openConnection() as HttpURLConnection).apply {
                connectTimeout = 800
                readTimeout = 2000
                setRequestProperty("X-Aurora-Token", token(context))
            }
            try {
                if (conn.responseCode != 200) return@runCatching null
                val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                prefs(context).edit().putBoolean("seen", true).apply()
                releaseOldWakeLock(context)
                BridgeHealth(o.optInt("version", 1), o.optBoolean("storage", false), o.optBoolean("envCache", false), o.optInt("cores", 0))
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

    // ---------------------------------------------------------------- keeping the bridge current

    private val updater = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updating = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Identifies the shipped scripts, so an update that was refused (or rolled back) once isn't tried again for the same ones. */
    private val scriptId: String by lazy {
        java.security.MessageDigest.getInstance("SHA-256").digest((SCRIPT + TermuxScripts.PYSESSION).toByteArray())
            .take(6).joinToString("") { "%02x".format(it) }
    }

    /**
     * A bridge older than this app's is replaced, in the background and without anyone re-pasting the setup command. It waits for
     * a moment when no command is running (the swap restarts the bridge) and holds new ones back until the new bridge answers.
     */
    private fun updateIfOlder(context: Context, h: BridgeHealth) {
        if (h.version >= LATEST) return
        if (prefs(context).getString("bridgeUpdateRefused", null) == scriptId) return
        if (!updating.compareAndSet(false, true)) return
        updater.launch {
            try {
                repeat(UPDATE_WAITS) {
                    val outcome = TermuxRunner.ifIdle { updateOnce(context) }
                    if (outcome != null) return@launch
                    delay(UPDATE_WAIT_MS)
                }
                DebugLog.info("termux", "Bridge update postponed: commands kept running")
            } finally {
                updating.set(false)
            }
        }
    }

    private const val UPDATE_WAITS = 30
    private const val UPDATE_WAIT_MS = 20_000L

    /** One update attempt. Gives up for good on a refusal or a rollback, so a script that can't run isn't tried over and over. */
    private suspend fun updateOnce(context: Context): String {
        val r = try {
            run(context, updateCommand(), null, 90)
        } catch (e: Exception) {
            DebugLog.warn("termux", "Bridge update couldn't be sent", listOf("error" to (e.message ?: e.javaClass.simpleName)))
            return "unsent"
        }
        fun refuse(why: String): String {
            prefs(context).edit().putString("bridgeUpdateRefused", scriptId).apply()
            DebugLog.warn("termux", "Bridge update not applied", listOf("reason" to why), (r.stdout + r.stderr).take(600))
            return "refused"
        }
        if (r.stdout.contains("AURORA_BRIDGE_UPDATE_REJECTED") || r.stdout.contains("AURORA_BRIDGE_UPDATE_FAILED")) return refuse("the new files didn't check out")
        if (!r.stdout.contains("AURORA_BRIDGE_UPDATED")) {
            DebugLog.warn("termux", "Bridge update didn't run", listOf("exit" to r.exitCode.toString()), (r.error ?: r.stderr).take(300))
            return "unsent"
        }
        // The swap happens a moment after the command returned; wait for the new bridge to answer (or for the old one to be put back).
        val until = System.nanoTime() + 45_000_000_000L
        var h: BridgeHealth? = null
        while (System.nanoTime() < until) {
            delay(800)
            h = healthRequestRaw(context)
            if (h != null && h.version >= LATEST) break
        }
        if (h == null || h.version < LATEST) return refuse("the new bridge didn't start; the previous one was put back")
        trustFor30s()
        DebugLog.info("termux", "Bridge updated to version ${h.version}")
        return "ok"
    }

    /** Opens Termux so its shell starts and ~/.bashrc's aurora_bridge_start hook relaunches the bridge. */
    internal fun openTermux(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(TermuxRunner.PACKAGE) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }
            .onFailure { DebugLog.info("termux", "Couldn't open Termux: ${it.message ?: it.javaClass.simpleName}") }
            .getOrDefault(false)
    }

    /**
     * Makes sure the bridge is running: a no-op when it answers, otherwise starts it through Termux's RUN_COMMAND permission (only
     * if Termux was set up before and the permission is granted) and waits a few seconds for it to answer.
     *
     * When that route isn't available (the Play Store build of Termux has no RUN_COMMAND service, or the permission was never
     * granted) and the bridge has answered before, Termux itself is opened: its shell sources ~/.bashrc, whose
     * aurora_bridge_start hook starts the bridge again.
     */
    suspend fun ensureRunning(context: Context): Boolean {
        if (health(context) != null) return true
        // Do not require a previous successful health check. A completed setup may never have
        // connected if Android held back permission or killed Termux before the first check.
        TermuxRunner.problem(context)?.let { why ->
            DebugLog.info("termux", "Bridge not started automatically: $why")
            if (!TermuxBridge.everSeen(context) || !openTermux(context)) return false
            repeat(10) {
                delay(1000)
                if (health(context) != null) { DebugLog.info("termux", "Bridge started after opening Termux"); return true }
            }
            return false
        }
        val attempt = runCatching { kotlinx.coroutines.withTimeoutOrNull(25_000) { TermuxRunner.startBridge(context) } }
            .onFailure { DebugLog.warn("termux", "Bridge start command failed", listOf("error" to (it.message ?: it.javaClass.simpleName))) }
            .getOrNull()
        if (attempt == null || attempt.error != null || attempt.exitCode != 0) {
            DebugLog.info("termux", "Bridge could not be launched", listOf(
                "exit" to (attempt?.exitCode?.toString() ?: "timeout"),
                "details" to (attempt?.error ?: attempt?.stderr ?: attempt?.stdout ?: "No result").take(300),
            ))
            return false
        }
        repeat(12) {
            delay(1000)
            if (health(context) != null) { DebugLog.info("termux", "Bridge started when Aurora opened"); return true }
        }
        DebugLog.warn("termux", "Bridge didn't start when Aurora opened")
        return false
    }

    suspend fun run(context: Context, command: String, workdir: String?, timeoutSec: Int): TermuxResult {
        val id = newId()
        val body = JSONObject().put("id", id).put("command", command).put("timeout", timeoutSec)
        workdir?.let { body.put("cwd", it) }
        val (code, text) = try {
            post(context, "/run", body.toString(), (timeoutSec + 30) * 1000) { kill(context, id) }
        } catch (e: java.net.ConnectException) {
            // Nothing reached the bridge, so the command has not run.
            forgetUp()
            DebugLog.warn("termux", "Bridge refused the connection", listOf("error" to (e.message ?: "refused")))
            return TermuxResult(null, "", "", "The Aurora bridge in Termux isn't running. Open the Termux app once (it starts the bridge), then try again.", false, bridgeGone = true)
        } catch (e: java.io.IOException) {
            forgetUp()
            DebugLog.error("termux", "Bridge request failed", listOf("error" to (e.message ?: e.javaClass.simpleName)))
            return TermuxResult(null, "", "", "Lost the connection to the Termux bridge (${e.message}). Is Termux still open?", false)
        }
        if (code == 401) return TermuxResult(null, "", "", "The Termux bridge rejected Aurora's token. Run the setup command from Settings → Tools & terminal again.", false)
        if (code != 200) return TermuxResult(null, "", "", "The Termux bridge answered HTTP $code.", false)
        val o = JSONObject(text)
        val error = if (o.isNull("error")) null else o.optString("error").ifBlank { null }
        error?.let { DebugLog.warn("termux", "Bridge reported an error", listOf("command" to command.take(300)), it) }
        return TermuxResult(
            exitCode = if (o.isNull("exit")) null else o.optInt("exit"),
            stdout = o.optString("stdout"),
            stderr = o.optString("stderr"),
            error = error,
            stdoutTruncated = o.optBoolean("truncated", false),
        )
    }

    private fun kill(context: Context, id: String) {
        Thread {
            runCatching {
                val conn = (URL("$BASE/kill").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 1000
                    readTimeout = 3000
                    setRequestProperty("X-Aurora-Token", token(context))
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(JSONObject().put("id", id).toString().toByteArray()) }
                conn.responseCode
                conn.disconnect()
            }
        }.start()
    }

    /** POSTs on its own thread so cancelling the coroutine can drop the connection and stop the command. */
    private suspend fun post(context: Context, path: String, json: String, readTimeoutMs: Int, onCancel: () -> Unit): Pair<Int, String> =
        suspendCancellableCoroutine { cont ->
            val conn = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 2000
                readTimeout = readTimeoutMs
                setRequestProperty("X-Aurora-Token", token(context))
                setRequestProperty("Content-Type", "application/json")
            }
            cont.invokeOnCancellation {
                runCatching { conn.disconnect() }
                onCancel()
            }
            Thread {
                try {
                    conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    if (cont.isActive) cont.resume(code to text)
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                } finally {
                    runCatching { conn.disconnect() }
                }
            }.start()
        }

    internal val SCRIPT = """
# Aurora bridge: lets the Aurora app run shell commands in Termux over localhost.
# Only answers requests carrying the token from ~/.aurora/token. Listens on 127.0.0.1 only.
import glob, json, os, selectors, shlex, signal, subprocess, sys, threading, time, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(os.environ.get("AURORA_BRIDGE_PORT", "8732"))
HOME = os.path.expanduser("~")
TOKEN_FILE = os.path.join(HOME, ".aurora", "token")
VERSION = 4
LIMIT = 400_000
PROCS = {}
LOCK = threading.Lock()

# Commands used to start as "bash -lc": a login shell that first runs every profile script, for every single command.
# The environment such a shell hands to a command is the same each time, so it is captured once and reused for as
# long as the profile files stay unchanged; the commands then start as plain "bash -c". If the capture fails, the
# login shell is used exactly as before.
ENV = {"env": None, "sig": None, "at": 0.0, "failed": 0.0}
ENV_LOCK = threading.Lock()
ENV_MAX_AGE = 1800
ENV_DROP = {"_", "SHLVL", "PWD", "OLDPWD"}
ENV_DUMP = "import os,sys; sys.stdout.buffer.write(b'\\0'.join(k + b'=' + v for k, v in os.environb.items()))"


def profile_signature():
    prefix = os.environ.get("PREFIX", "")
    files = [os.path.join(prefix, "etc", "profile"), os.path.join(prefix, "etc", "bash.bashrc")]
    files += sorted(glob.glob(os.path.join(prefix, "etc", "profile.d", "*")))
    files += [os.path.join(HOME, n) for n in (".profile", ".bash_profile", ".bash_login", ".bashrc")]
    sig = []
    for f in files:
        try:
            st = os.stat(f)
            sig.append((f, st.st_mtime_ns, st.st_size))
        except OSError:
            sig.append((f, 0, 0))
    return tuple(sig)


def login_env():
    sig = profile_signature()
    now = time.monotonic()
    with ENV_LOCK:
        if ENV["env"] is not None and ENV["sig"] == sig and now - ENV["at"] < ENV_MAX_AGE:
            return ENV["env"]
        if ENV["env"] is None and ENV["failed"] and now - ENV["failed"] < 60 and ENV["sig"] == sig:
            return None
        env = None
        try:
            r = subprocess.run(["bash", "-lc", "exec " + shlex.quote(sys.executable) + " -c " + shlex.quote(ENV_DUMP)],
                               stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL, timeout=30)
            if r.returncode == 0:
                env = {}
                for item in r.stdout.split(b"\0"):
                    if b"=" in item:
                        k, v = item.split(b"=", 1)
                        k = k.decode("utf-8", "surrogateescape")
                        if k and k not in ENV_DROP:
                            env[k] = v.decode("utf-8", "surrogateescape")
                if "PATH" not in env or "HOME" not in env:
                    env = None
        except Exception:
            env = None
        ENV.update(env=env, sig=sig, at=now, failed=0.0 if env else now)
        return env


def token():
    try:
        with open(TOKEN_FILE) as f:
            return f.read().strip()
    except OSError:
        return ""


def capture(p, limit):
    # Drain both pipes continuously but retain only a bounded prefix. communicate() used to keep
    # every output byte in RAM before clipping it, enough to kill a 5.5 GB phone on verbose jobs.
    buffers = [bytearray(), bytearray()]
    truncated = [False, False]
    deadline = time.monotonic() + limit
    timed_out = False
    with selectors.DefaultSelector() as sel:
        for i, stream in enumerate((p.stdout, p.stderr)):
            os.set_blocking(stream.fileno(), False)
            sel.register(stream, selectors.EVENT_READ, i)
        while sel.get_map():
            now = time.monotonic()
            if not timed_out and now >= deadline:
                timed_out = True
                stop(p)
            if timed_out and now >= deadline + 4:
                break
            for key, _ in sel.select(0.1):
                try:
                    chunk = os.read(key.fileobj.fileno(), 65536)
                except BlockingIOError:
                    continue
                if not chunk:
                    sel.unregister(key.fileobj)
                    continue
                i = key.data
                room = max(0, LIMIT - len(buffers[i]))
                buffers[i].extend(chunk[:room])
                truncated[i] = truncated[i] or len(chunk) > room
    for stream in (p.stdout, p.stderr):
        stream.close()
    try:
        p.wait(timeout=max(0.1, deadline - time.monotonic()) if not timed_out else 1)
    except subprocess.TimeoutExpired:
        timed_out = True
        stop(p)
        p.wait(timeout=5)
    output = [bytes(b).decode("utf-8", "replace") + ("\n... (output truncated)" if t else "")
              for b, t in zip(buffers, truncated)]
    return output[0], output[1], any(truncated), timed_out


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def reply(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def authorized(self):
        t = token()
        return bool(t) and self.headers.get("X-Aurora-Token", "") == t

    def body(self):
        n = int(self.headers.get("Content-Length", "0") or 0)
        return json.loads(self.rfile.read(n) or b"{}") if n else {}

    def do_GET(self):
        if not self.authorized():
            return self.reply(401, {"error": "bad token"})
        if self.path == "/health":
            return self.reply(200, {"ok": True, "version": VERSION, "home": HOME, "pid": os.getpid(),
                                    "envCache": ENV["env"] is not None, "cores": os.cpu_count(),
                                    "python": sys.version.split()[0],
                                    "storage": os.path.isdir("/storage/emulated/0") and os.access("/storage/emulated/0", os.R_OK)})
        self.reply(404, {"error": "not found"})

    def do_POST(self):
        if not self.authorized():
            return self.reply(401, {"error": "bad token"})
        try:
            req = self.body()
        except Exception as e:
            return self.reply(400, {"error": "bad json: " + str(e)})
        if self.path == "/run":
            return self.run(req)
        if self.path == "/kill":
            return self.kill(req.get("id", ""))
        if self.path == "/shutdown":
            self.reply(200, {"ok": True})
            threading.Thread(target=lambda: (time.sleep(0.2), os._exit(0)), daemon=True).start()
            return
        self.reply(404, {"error": "not found"})

    def run(self, req):
        cmd = req.get("command", "")
        rid = str(req.get("id", ""))
        cwd = req.get("cwd") or HOME
        limit = max(1, int(req.get("timeout", 300)))
        if not os.path.isdir(cwd):
            return self.reply(200, {"exit": None, "stdout": "", "stderr": "",
                                    "error": "Folder " + cwd + " isn't reachable from Termux. Run termux-setup-storage in Termux and allow storage access."})
        try:
            env = login_env()
            argv = ["bash", "-c", cmd] if env is not None else ["bash", "-lc", cmd]
            p = subprocess.Popen(argv, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env,
                                 stdin=subprocess.DEVNULL, start_new_session=True)
        except Exception as e:
            return self.reply(200, {"exit": None, "stdout": "", "stderr": "", "error": "Couldn't start bash: " + str(e)})
        with LOCK:
            PROCS[rid] = p
        try:
            so, se, truncated, timed_out = capture(p, limit)
        finally:
            with LOCK:
                PROCS.pop(rid, None)
        code = 124 if timed_out else p.returncode
        self.reply(200, {"exit": code, "stdout": so, "stderr": se, "truncated": truncated, "timedOut": timed_out})

    def kill(self, rid):
        with LOCK:
            p = PROCS.get(str(rid))
        if p is None:
            return self.reply(200, {"ok": False})
        stop(p)
        self.reply(200, {"ok": True})


def stop(p):
    try:
        os.killpg(p.pid, signal.SIGTERM)
    except Exception:
        pass
    def hard():
        time.sleep(3)
        try:
            os.killpg(p.pid, signal.SIGKILL)
        except Exception:
            pass
    threading.Thread(target=hard, daemon=True).start()


def main():
    try:
        server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    except OSError:
        # An older bridge holds the port: ask it to quit, then take over.
        try:
            r = urllib.request.Request("http://127.0.0.1:" + str(PORT) + "/shutdown", data=b"{}", method="POST",
                                       headers={"X-Aurora-Token": token(), "Content-Type": "application/json"})
            urllib.request.urlopen(r, timeout=3).read()
        except Exception:
            pass
        for _ in range(20):
            time.sleep(0.25)
            try:
                server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
                break
            except OSError:
                continue
        else:
            sys.exit(0)
    server.daemon_threads = True
    server.serve_forever()


if __name__ == "__main__":
    main()
""".trimIndent()
}
