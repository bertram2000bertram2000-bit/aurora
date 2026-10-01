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

/** What came back from one Termux command. */
data class TermuxResult(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    /** Termux-side failure (e.g. command not found, not allowed), separate from the command's own exit code. */
    val error: String?,
    val stdoutTruncated: Boolean,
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

    const val SETUP_COMMAND =
        "mkdir -p ~/.termux && (grep -q '^allow-external-apps' ~/.termux/termux.properties 2>/dev/null && " +
            "sed -i 's/^allow-external-apps.*/allow-external-apps = true/' ~/.termux/termux.properties || " +
            "echo 'allow-external-apps = true' >> ~/.termux/termux.properties) && termux-reload-settings && " +
            "pkg install -y python git coreutils && termux-setup-storage"

    private val pending = ConcurrentHashMap<String, CompletableDeferred<Bundle?>>()

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Null when ready; otherwise what the user still has to do. */
    fun problem(context: Context): String? = when {
        !isInstalled(context) -> "Termux isn't installed. Install it from F-Droid or GitHub (not the Play Store build)."
        !hasPermission(context) -> "Aurora doesn't have the \"Run commands in Termux\" permission yet. Grant it in Settings → Tools & terminal."
        else -> null
    }

    /**
     * Runs [command] with bash in [workdir], killed after [timeoutSec] by coreutils `timeout`.
     * Suspends until Termux reports back. Cancelling the coroutine (the user pressed Stop, or the
     * app's own time limit hit) also kills the command and everything it started in Termux.
     */
    suspend fun run(context: Context, command: String, workdir: String?, timeoutSec: Int): TermuxResult {
        problem(context)?.let {
            DebugLog.warn("termux", "Termux not ready", listOf("problem" to it))
            return TermuxResult(null, "", "", it, false)
        }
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
