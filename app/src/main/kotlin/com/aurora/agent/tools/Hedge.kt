package com.aurora.agent.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One way of getting an answer: a name for messages, and the work itself. An empty list means "nothing found". */
class Attempt<T>(val name: String, val run: suspend () -> List<T>)

/** [winner] is null when no attempt found anything; [notes] say what each attempt that finished without an answer reported, in priority order. */
class HedgeOutcome<T>(val winner: String?, val items: List<T>, val notes: List<String>)

/**
 * Tries several sources in priority order without letting a slow one hold everything up.
 *
 * The first attempt starts at once. The next one starts when the earlier ones have all failed or found
 * nothing (fail over, immediately), or when [hedgeAfterMs] has passed with no answer (a "hedge": the slow
 * one keeps running, so a good answer from it still counts). The first attempt to return something wins and
 * the others are cancelled on the spot, which also closes their connections.
 *
 * Why not start everything at once? That would send every search to every engine, which costs data, battery and
 * heat for nothing in the common case where the first engine answers in a second. Why not strictly one after
 * the other? A hung engine would then cost its whole 15 s timeout before the next one is even tried.
 *
 * The attempts run on Dispatchers.Default, so parsing a result page never happens on the screen's thread.
 */
object Hedge {
    suspend fun <T> firstNonEmpty(attempts: List<Attempt<T>>, hedgeAfterMs: Long): HedgeOutcome<T> {
        if (attempts.isEmpty()) return HedgeOutcome(null, emptyList(), emptyList())
        // A child of the caller, so cancelling the caller cancels the attempts; cancelled by hand on the way out so
        // that a loser still shutting down is never waited for.
        val supervisor = SupervisorJob(currentCoroutineContext()[Job])
        val scope = CoroutineScope(Dispatchers.Default + supervisor)
        try {
            val finished = Channel<Int>(Channel.UNLIMITED)
            val items = arrayOfNulls<List<T>>(attempts.size)
            val notes = arrayOfNulls<String>(attempts.size)
            var started = 0
            var running = 0
            var lastStartNs = 0L

            fun launchNext() {
                val i = started++
                running++
                lastStartNs = System.nanoTime()
                scope.launch {
                    try {
                        val r = attempts[i].run()
                        if (r.isEmpty()) notes[i] = attempts[i].name + ": no results" else items[i] = r
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        notes[i] = attempts[i].name + ": " + (e.message ?: e.javaClass.simpleName)
                    }
                    finished.send(i)
                }
            }

            launchNext()
            var winner = -1
            while (winner < 0 && (running > 0 || started < attempts.size)) {
                if (running == 0) {
                    launchNext() // everything so far came back empty: go on at once
                    continue
                }
                val got: Int? = if (started < attempts.size) {
                    val waitMs = (hedgeAfterMs - (System.nanoTime() - lastStartNs) / 1_000_000L).coerceAtLeast(0L)
                    withTimeoutOrNull(waitMs) { finished.receive() }
                } else {
                    finished.receive()
                }
                if (got == null) {
                    launchNext() // the running one is slow: start the next as well
                    continue
                }
                running--
                if (items[got] != null) winner = got
            }
            return if (winner >= 0) HedgeOutcome(attempts[winner].name, items[winner]!!, notes.filterNotNull())
            else HedgeOutcome(null, emptyList(), notes.filterNotNull())
        } finally {
            supervisor.cancel()
        }
    }
}
