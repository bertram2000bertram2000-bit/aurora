package com.aurora.agent.session

/**
 * Catches an agent that is going round in circles. There is no cap on how many steps a run may take; instead the run is
 * stopped when the model makes the very same tool call (same tool, same arguments) over and over: [LIMIT] steps in a row, or
 * the same pair of steps alternating [LIMIT] times. Anything different in between starts the count again. Plain Kotlin, tested
 * on a computer (backend-tests/loopguard). A new run, which the user starts by sending a message, starts with a clean slate.
 */
class LoopGuard(private val limit: Int = LIMIT, private val exempt: Set<String> = EXEMPT) {
    class Trip(val tool: String, val times: Int, val alternating: Boolean) {
        val message: String
            get() = if (alternating) {
                "Stopped: it kept alternating between the same two tool calls ($times steps in a row, starting with $tool), which looks like a loop. Send a message to let it continue, or tell it to try something else."
            } else {
                "Stopped: it made the same $tool call $times times in a row, which looks like a loop. Send a message to let it continue, or tell it to try something else."
            }
    }

    private var previous: String? = null
    private var beforePrevious: String? = null
    private var same = 0
    private var alternate = 0

    /** Records one step's tool calls as (name, arguments); returns a [Trip] when this step is the one that completes a loop. */
    fun record(calls: List<Pair<String, String>>): Trip? {
        val relevant = calls.filter { it.first !in exempt }
        if (relevant.isEmpty()) { reset(); return null }
        val signature = relevant.map { it.first + "\u0000" + it.second.trim() }.sorted().joinToString("\u0001")
        val first = relevant.first().first
        same = if (signature == previous) same + 1 else 1
        alternate = if (beforePrevious != null && signature == beforePrevious && signature != previous) alternate + 1 else if (signature == previous) alternate else 1
        beforePrevious = previous
        previous = signature
        if (same >= limit) return Trip(first, same, false)
        // two steps alternating: A B A B ...; each step after the first two that matches the one two back adds one
        if (alternate >= limit) return Trip(first, alternate, true)
        return null
    }

    private fun reset() { previous = null; beforePrevious = null; same = 0; alternate = 0 }

    companion object {
        const val LIMIT = 50

        /** Waiting for a background job is repeated on purpose. */
        val EXEMPT = setOf("job_output")
    }
}
