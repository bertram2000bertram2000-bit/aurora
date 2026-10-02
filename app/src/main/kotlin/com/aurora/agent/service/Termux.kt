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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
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
    suspend fun run(context: Context, command: String, workdir: String?, timeoutSec: Int): TermuxResult {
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
data class BridgeHealth(val version: Int, val storage: Boolean)

/**
 * The Aurora bridge: a small Python server the setup command installs in Termux. It listens on
 * 127.0.0.1 only and answers only requests with this install's secret token, so no other app can
 * use it. It needs no Android permission, which makes it work even when Android refuses Termux's
 * RUN_COMMAND permission. It starts whenever a Termux session opens.
 */
object TermuxBridge {
    private const val PORT = 8732
    private const val BASE = "http://127.0.0.1:8732"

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

    /** The one-time command for Termux: storage access, Python, the bridge, and autostart. */
    fun setupCommand(context: Context): String = buildString {
        append("mkdir -p ~/.aurora ~/.termux && cat > ~/.aurora/bridge.py <<'AURORA_EOF'\n")
        append(SCRIPT)
        if (!SCRIPT.endsWith("\n")) append("\n")
        append("AURORA_EOF\n")
        append("echo '").append(token(context)).append("' > ~/.aurora/token && chmod 600 ~/.aurora/token\n")
        append("(command -v python >/dev/null || pkg install -y python) && ")
        append("(grep -q '^allow-external-apps' ~/.termux/termux.properties 2>/dev/null || echo 'allow-external-apps = true' >> ~/.termux/termux.properties)\n")
        append("grep -q 'aurora/bridge.py' ~/.bashrc 2>/dev/null || echo '(nohup python ~/.aurora/bridge.py >/dev/null 2>&1 &)' >> ~/.bashrc\n")
        append("(nohup python ~/.aurora/bridge.py >/dev/null 2>&1 &)\n")
        // No permanent wake lock: Aurora keeps the CPU awake itself, but only while it is working.
        append("termux-wake-unlock 2>/dev/null; [ -d ~/storage ] || termux-setup-storage\n")
        append("sleep 1 && echo 'Aurora bridge is running. Go back to Aurora and tap Test.'\n")
    }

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

    private fun healthRequest(context: Context): BridgeHealth? =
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
                BridgeHealth(o.optInt("version", 1), o.optBoolean("storage", false))
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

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

    private val SCRIPT = """
# Aurora bridge: lets the Aurora app run shell commands in Termux over localhost.
# Only answers requests carrying the token from ~/.aurora/token. Listens on 127.0.0.1 only.
import json, os, signal, subprocess, sys, threading, time, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(os.environ.get("AURORA_BRIDGE_PORT", "8732"))
HOME = os.path.expanduser("~")
TOKEN_FILE = os.path.join(HOME, ".aurora", "token")
VERSION = 2
LIMIT = 400_000
PROCS = {}
LOCK = threading.Lock()


def token():
    try:
        with open(TOKEN_FILE) as f:
            return f.read().strip()
    except OSError:
        return ""


def clip(b):
    s = b.decode("utf-8", "replace")
    if len(s) > LIMIT:
        return s[:LIMIT] + "\n... (" + str(len(s)) + " characters, truncated)", True
    return s, False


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
            return self.reply(200, {"ok": True, "version": VERSION, "home": HOME,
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
            p = subprocess.Popen(["bash", "-lc", cmd], cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                 stdin=subprocess.DEVNULL, start_new_session=True)
        except Exception as e:
            return self.reply(200, {"exit": None, "stdout": "", "stderr": "", "error": "Couldn't start bash: " + str(e)})
        with LOCK:
            PROCS[rid] = p
        timed_out = False
        try:
            out, err = p.communicate(timeout=limit)
        except subprocess.TimeoutExpired:
            timed_out = True
            stop(p)
            out, err = p.communicate()
        finally:
            with LOCK:
                PROCS.pop(rid, None)
        so, t1 = clip(out)
        se, t2 = clip(err)
        code = 124 if timed_out else p.returncode
        self.reply(200, {"exit": code, "stdout": so, "stderr": se, "truncated": t1 or t2, "timedOut": timed_out})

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
