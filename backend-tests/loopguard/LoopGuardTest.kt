import com.aurora.agent.session.LoopGuard

/* The loop guard: no step cap, but the same tool call 50 times in a row (or two calls alternating) stops the run. */
private var failures = 0
private fun ok(name: String, cond: Boolean, detail: Any? = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}
private fun c(name: String, args: String = "{}") = listOf(name to args)

fun main() {
    var g = LoopGuard()
    var trip: LoopGuard.Trip? = null
    var n = 0
    while (trip == null && n < 200) { n++; trip = g.record(c("read_file", "{\"path\":\"a\"}")) }
    ok("the same call trips at exactly 50", n == 50 && trip != null && !trip.alternating && trip.times == 50, n)
    ok("the message names the tool and the count", trip!!.message.contains("same read_file call 50 times"), trip!!.message)

    g = LoopGuard()
    ok("49 identical calls are fine", (1..49).all { g.record(c("run_command", "{\"command\":\"ls\"}")) == null })

    g = LoopGuard()
    repeat(30) { g.record(c("run_command", "{\"command\":\"ls\"}")) }
    g.record(c("read_file", "{}"))
    ok("anything different starts the count again", (1..49).all { g.record(c("run_command", "{\"command\":\"ls\"}")) == null })

    g = LoopGuard()
    ok("different arguments are different calls", (1..500).all { g.record(c("read_file", "{\"path\":\"f$it\"}")) == null })
    g = LoopGuard()
    ok("a long varied run never trips", (1..1000).all { g.record(c(if (it % 3 == 0) "grep" else "read_file", "{\"i\":$it}")) == null })

    g = LoopGuard()
    ok("whitespace around the arguments doesn't hide a repeat", (1..60).map { g.record(c("t", if (it % 2 == 0) " {} " else "{}")) }.any { it != null })

    g = LoopGuard()
    var alt: LoopGuard.Trip? = null
    var steps = 0
    while (alt == null && steps < 300) { steps++; alt = g.record(if (steps % 2 == 1) c("a", "1") else c("b", "2")) }
    ok("two calls alternating are caught", alt != null && alt.alternating && steps in 50..60, steps)
    ok("and the message says alternating", alt!!.message.contains("alternating"))

    g = LoopGuard()
    ok("a batch of calls repeated counts as one repeat", (1..60).map { g.record(listOf("a" to "1", "b" to "2")) }.indexOfFirst { it != null } == 49)
    g = LoopGuard()
    ok("the order inside a batch doesn't matter", (1..60).map { g.record(if (it % 2 == 0) listOf("a" to "1", "b" to "2") else listOf("b" to "2", "a" to "1")) }.indexOfFirst { it != null } == 49)

    g = LoopGuard()
    ok("polling a background job is allowed any number of times", (1..500).all { g.record(c("job_output", "{\"id\":\"j1\"}")) == null })
    g = LoopGuard()
    repeat(30) { g.record(c("read_file", "{}")) }
    g.record(c("job_output", "{}"))
    ok("a step with no countable calls resets the count", (1..49).all { g.record(c("read_file", "{}")) == null })

    g = LoopGuard()
    ok("an empty step is harmless", g.record(emptyList()) == null)
    g = LoopGuard(limit = 3)
    ok("the limit can be changed", (1..3).map { g.record(c("x")) }.indexOfFirst { it != null } == 2)
    ok("a fresh guard starts at zero (a new run)", LoopGuard().record(c("x")) == null)

    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    if (failures > 0) System.exit(1)
}
