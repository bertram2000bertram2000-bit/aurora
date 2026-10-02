// Host test for BgJob.stop(): a stopped job must show as stopped at once, even if its work is still cleaning up.
// Run: kotlinc <a stub with class ToolResult(output, isError, summary)> BgJobTest.kt app/.../tools/Jobs.kt -cp kotlinx-coroutines-core-jvm.jar
import com.aurora.agent.model.ToolResult
import com.aurora.agent.tools.BgJob
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select

fun main() = runBlocking {
    val scope = CoroutineScope(Dispatchers.Default)
    // Work that cleans up slowly after cancellation (like a detached Termux job being stopped).
    val work = scope.async {
        try { delay(60_000); ToolResult("done", summary = "done") }
        finally { withContext(NonCancellable) { delay(3_000) } }
    }
    val job = BgJob("job1", "t1", "run_command", "x", System.currentTimeMillis(), work)
    val t0 = System.currentTimeMillis()
    val seen = scope.async {
        select<ToolResult?> { job.work.onAwait { it }; job.stopSignal.onAwait { null } }
    }
    delay(200)
    check(job.running)
    job.stop()
    val r = withTimeout(1000) { seen.await() }
    val dt = System.currentTimeMillis() - t0
    check(r == null && job.stopped && !job.running && job.state == "stopped") { "state ${job.state}" }
    println("card would flip after ${dt} ms while work.isCompleted=${job.work.isCompleted}")
    check(!job.work.isCompleted)
    // waitEnd returns at once for a stopped job
    val w0 = System.currentTimeMillis(); job.waitEnd(30_000); check(System.currentTimeMillis() - w0 < 500)
    // finished job: not running
    val w2 = scope.async { ToolResult("ok", summary = "ok") }; val j2 = BgJob("j2","t","x","s",0,w2); w2.await(); check(!j2.running)
    println("OK")
}
