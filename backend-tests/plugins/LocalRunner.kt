import android.content.Context
import com.aurora.agent.service.TermuxResult
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs the same shell scripts Termux would run, on the computer, through bash. The plugin tests use
 * it to exercise the real script protocol (sync, environment, stdin/stdout JSON) end to end.
 */
class LocalRunner(private val home: File) : com.aurora.agent.safety.ScriptRunner {

    override suspend fun run(context: Context, script: String, workdir: String?, timeoutSec: Int): TermuxResult {
        home.mkdirs()
        val pb = ProcessBuilder("bash", "-c", script)
        pb.directory(workdir?.let { File(it) } ?: home)
        pb.environment()["HOME"] = home.absolutePath
        pb.redirectErrorStream(false)
        val p = pb.start()
        p.outputStream.close()
        val out = StringBuilder()
        val err = StringBuilder()
        val tOut = thread(isDaemon = true) { p.inputStream.bufferedReader().forEachLine { out.append(it).append('\n') } }
        val tErr = thread(isDaemon = true) { p.errorStream.bufferedReader().forEachLine { err.append(it).append('\n') } }
        val finished = p.waitFor(timeoutSec.toLong().coerceAtLeast(1), TimeUnit.SECONDS)
        if (!finished) {
            p.destroyForcibly()
            p.waitFor(2, TimeUnit.SECONDS)
        }
        tOut.join(2_000)
        tErr.join(2_000)
        return TermuxResult(
            exitCode = if (finished) p.exitValue() else 124,
            stdout = out.toString(),
            stderr = err.toString(),
            error = null,
            stdoutTruncated = false,
        )
    }
}
