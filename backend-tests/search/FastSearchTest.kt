import com.aurora.agent.tools.DirectFiles
import com.aurora.agent.tools.FoundFile
import com.aurora.agent.tools.ParallelSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/*
 * What Stop does to a file search. withContext(Dispatchers.IO) cannot interrupt blocking code, so the threads kept
 * going after the user cancelled; runInterruptible can, if the walk and the search notice the interrupt.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}
private fun now() = System.nanoTime() / 1_000_000L

fun main() = runBlocking<Unit> {
    // A tree big enough that walking it takes a noticeable time.
    val root = File(System.getProperty("java.io.tmpdir"), "aurora-walk-" + System.nanoTime()).apply { mkdirs() }
    for (d in 0 until 60) {
        val dir = File(root, "d$d").apply { mkdirs() }
        for (f in 0 until 1_200) File(dir, "f$f.txt").writeText("x")
    }

    val tFull0 = now()
    val all = DirectFiles.walk(root, Int.MAX_VALUE)
    val full = now() - tFull0
    ok("a full walk sees every file", all.size == 60 * 1_200, all.size.toString())
    println("   (info) a full walk of ${all.size} files takes $full ms here")

    // 1. The walk quits when its thread is interrupted.
    run {
        var ended = -1L
        var interrupted = false
        val t = Thread {
            try { DirectFiles.walk(root, Int.MAX_VALUE) } catch (e: InterruptedException) { interrupted = true }
            ended = now()
        }
        t.start()
        Thread.sleep(maxOf(5L, full / 10))
        val at = now()
        t.interrupt()
        t.join(5_000)
        ok("an interrupted walk stops with InterruptedException", interrupted)
        ok("and quickly, well before a full walk would end", ended - at < maxOf(80L, full / 3), "${ended - at} ms after the interrupt, full walk $full ms")
    }

    // 2. Through the coroutine: cancelling a runInterruptible walk frees the thread promptly...
    run {
        val finished = AtomicBoolean(false)
        val job = launch {
            try { runInterruptible(Dispatchers.IO) { DirectFiles.walk(root, Int.MAX_VALUE) } } finally { finished.set(true) }
        }
        delay(maxOf(5L, full / 10))
        val at = now()
        job.cancel()
        job.join()
        ok("cancelling a read tool returns at once", now() - at < maxOf(150L, full / 2), "${now() - at} ms")
    }

    // 3. ...while the old withContext form only returns after the whole walk (the thread was busy the whole time).
    run {
        // Warm walk measured here: the cold first walk can be several times slower than a warm one on a busy phone,
        // and the walk below runs warm — comparing it against the cold number was flaky.
        val tWarm = now()
        DirectFiles.walk(root, Int.MAX_VALUE)
        val warm = now() - tWarm
        val done = AtomicBoolean(false)
        val job = launch { withContext(Dispatchers.IO) { DirectFiles.walk(root, Int.MAX_VALUE); done.set(true) } }
        delay(maxOf(5L, warm / 10))
        val at = now()
        job.cancel()
        val stillWalking = !done.get()
        job.join()
        val waited = now() - at
        println("   (info) old form: Stop returned after $waited ms (the walk ran on regardless)")
        ok(
            "the old form really does run on after Stop (what this fix is for)",
            (stillWalking && waited > maxOf(40L, warm / 4)) || warm < 60,
            "$waited ms of a $warm ms warm walk (the cold first walk was $full ms)",
        )
    }

    // 4. A content search: after Stop, the worker threads stop opening files.
    run {
        val opened = AtomicInteger(0)
        val files = (0 until 4_000).map { i ->
            FoundFile("f$i.txt", 10, 1L, "k$i") { opened.incrementAndGet(); Thread.sleep(2); ByteArrayInputStream("hello world".toByteArray()) }
        }
        // old form
        opened.set(0)
        val oldJob = launch { withContext(Dispatchers.IO) { ParallelSearch.run(files, "zzz-not-there", null, 1_000_000, 50, "") } }
        delay(300)
        oldJob.cancel()
        val atCancel = opened.get()
        delay(600)
        val grewOld = opened.get() - atCancel
        oldJob.cancelAndJoin()
        println("   (info) old form: ${grewOld} more files opened in the 600 ms after Stop")

        Thread.sleep(3_000) // let the old run finish so it cannot disturb the next one
        opened.set(0)
        val newJob = launch { runInterruptible(Dispatchers.IO) { ParallelSearch.run(files, "zzz-not-there", null, 1_000_000, 50, "") } }
        delay(300)
        newJob.cancel()
        newJob.join()
        val atStop = opened.get()
        delay(600)
        val grewNew = opened.get() - atStop
        ok("after Stop the search opens no more than a handful of files", grewNew <= 8, "$grewNew more files")
        ok("the old form kept going far longer", grewOld > grewNew + 20, "old $grewOld vs new $grewNew")
    }

    deleteTree(root)
    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
