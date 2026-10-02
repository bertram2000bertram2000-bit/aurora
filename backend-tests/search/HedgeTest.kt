import com.aurora.agent.tools.Attempt
import com.aurora.agent.tools.Hedge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private fun now() = System.nanoTime() / 1_000_000L

fun main() = runBlocking<Unit> {
    // 1. The first engine answers: nobody else is even started, and it costs nothing extra.
    run {
        val started = AtomicInteger()
        val t0 = now()
        val out = Hedge.firstNonEmpty(
            listOf(
                Attempt("A") { started.incrementAndGet(); delay(30); listOf("a") },
                Attempt("B") { started.incrementAndGet(); listOf("b") },
                Attempt("C") { started.incrementAndGet(); listOf("c") },
            ),
            hedgeAfterMs = 300,
        )
        ok("fast first engine wins", out.winner == "A" && out.items == listOf("a"))
        ok("and the others never start", started.get() == 1, started.get().toString())
        ok("without waiting for the hedge delay", now() - t0 < 250, "${now() - t0} ms")
        ok("no notes when the first answers", out.notes.isEmpty())
    }

    // 2. The first fails fast: the second starts at once (no hedge delay), and the failure is reported.
    run {
        val t0 = now()
        val out = Hedge.firstNonEmpty(
            listOf(
                Attempt<String>("A") { throw IllegalStateException("bot check") },
                Attempt("B") { listOf("b") },
            ),
            hedgeAfterMs = 2_000,
        )
        ok("a failing engine is replaced at once", out.winner == "B" && now() - t0 < 500, "${out.winner} ${now() - t0} ms")
        ok("its reason is kept", out.notes == listOf("A: bot check"), out.notes.toString())
    }

    // 3. The first hangs: after the hedge delay the second starts, answers, and the first is cancelled.
    run {
        val aCancelled = AtomicBoolean(false)
        val t0 = now()
        val out = Hedge.firstNonEmpty(
            listOf(
                Attempt<String>("A") { try { delay(5_000); listOf("a-late") } catch (e: CancellationException) { aCancelled.set(true); throw e } },
                Attempt("B") { delay(50); listOf("b") },
            ),
            hedgeAfterMs = 150,
        )
        val took = now() - t0
        ok("a hung engine does not hold the answer up", out.winner == "B" && took in 150..1_000, "${out.winner} $took ms")
        delay(100)
        ok("and the hung one is cancelled", aCancelled.get())
    }

    // 4. The slow first engine still wins if it answers before the hedge does.
    run {
        val out = Hedge.firstNonEmpty(
            listOf(
                Attempt("A") { delay(200); listOf("a") },
                Attempt("B") { delay(1_000); listOf("b") },
            ),
            hedgeAfterMs = 100,
        )
        ok("the slow preferred engine still counts when it comes first", out.winner == "A")
    }

    // 5. Everything empty or failing: all are tried, in order, and each says why.
    run {
        val out = Hedge.firstNonEmpty(
            listOf(
                Attempt<String>("A") { emptyList() },
                Attempt<String>("B") { throw RuntimeException("HTTP 429") },
                Attempt<String>("C") { delay(20); emptyList() },
            ),
            hedgeAfterMs = 1_000,
        )
        ok("nothing found gives no winner", out.winner == null && out.items.isEmpty())
        ok("every engine's answer is reported in priority order", out.notes == listOf("A: no results", "B: HTTP 429", "C: no results"), out.notes.toString())
    }

    // 6. A failure after a hedge started: the hedged one carries on alone.
    run {
        val out = Hedge.firstNonEmpty(
            listOf(
                Attempt<String>("A") { delay(120); throw RuntimeException("timeout") },
                Attempt("B") { delay(300); listOf("b") },
            ),
            hedgeAfterMs = 50,
        )
        ok("the hedged engine wins after the first fails", out.winner == "B" && out.notes == listOf("A: timeout"), "${out.winner} ${out.notes}")
    }

    // 7. Cancelling the caller cancels every running attempt.
    run {
        val a = AtomicBoolean(false)
        val b = AtomicBoolean(false)
        val job = launch {
            Hedge.firstNonEmpty(
                listOf(
                    Attempt<String>("A") { try { delay(10_000); emptyList() } catch (e: CancellationException) { a.set(true); throw e } },
                    Attempt<String>("B") { try { delay(10_000); emptyList() } catch (e: CancellationException) { b.set(true); throw e } },
                ),
                hedgeAfterMs = 50,
            )
        }
        delay(250)
        job.cancel()
        job.join()
        delay(100)
        ok("cancelling the search cancels both engines", a.get() && b.get(), "a=${a.get()} b=${b.get()}")
    }

    // 8. A loser that cannot be interrupted is never waited for.
    run {
        val t0 = now()
        val out = Hedge.firstNonEmpty(
            listOf(
                Attempt<String>("A") { withContext(NonCancellable) { Thread.sleep(1_500) }; listOf("a") },
                Attempt("B") { listOf("b") },
            ),
            hedgeAfterMs = 100,
        )
        val took = now() - t0
        ok("an engine that ignores cancellation does not delay the answer", out.winner == "B" && took < 800, "${out.winner} $took ms")
    }

    // 9. No attempts.
    ok("no attempts is an empty answer", Hedge.firstNonEmpty<String>(emptyList(), 100).winner == null)

    // 10. Parsing runs off the caller's thread.
    run {
        var thread = ""
        Hedge.firstNonEmpty(listOf(Attempt("A") { thread = Thread.currentThread().name; listOf("x") }), 100)
        ok("attempts run on a background thread", thread.startsWith("DefaultDispatcher"), thread)
    }

    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
