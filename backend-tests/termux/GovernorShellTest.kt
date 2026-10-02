import com.aurora.agent.service.DeviceState
import com.aurora.agent.service.GovernorPolicy
import com.aurora.agent.service.PerfMode
import com.aurora.agent.service.PerformanceShell
import com.aurora.agent.service.Plan
import com.aurora.agent.service.TermuxRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/*
 * What the Governor's plan does to a real command: the command gate (how many run at once) and the shell prelude
 * (priority, thread counts, environment), run in real bash.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private lateinit var home: File

private class Out(val code: Int, val out: String)

private fun bash(script: String, env: Map<String, String> = emptyMap()): Out {
    val pb = ProcessBuilder("bash", "-c", script).redirectErrorStream(true)
    pb.environment().apply {
        put("HOME", home.path)
        remove("MAKEFLAGS"); remove("OMP_NUM_THREADS"); remove("RIPGREP_CONFIG_PATH"); remove("GOMAXPROCS"); remove("CARGO_BUILD_JOBS")
        putAll(env)
    }
    pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
    val p = pb.start()
    val text = p.inputStream.readBytes().decodeToString()
    p.waitFor(30, TimeUnit.SECONDS)
    return Out(p.exitValue(), text)
}

private fun plan(tier: String, cores: Int, screenOn: Boolean, mode: PerfMode = PerfMode.AUTO, thermal: Int = 0): Plan =
    GovernorPolicy.plan(DeviceState(cores = cores, thermal = thermal, screenOn = screenOn), mode)

/** Runs [n] tasks that each hold [permits] permits for a while; returns the most that were inside at once and the most permits held. */
private fun peak(n: Int, permits: Int, holdMs: Long = 40): Pair<Int, Int> {
    val inside = AtomicInteger()
    val held = AtomicInteger()
    var maxInside = 0
    var maxHeld = 0
    val lock = Any()
    runBlocking {
        withTimeout(20_000) {
            (1..n).map {
                async(Dispatchers.Default) {
                    TermuxRunner.inSlot(permits) {
                        synchronized(lock) { maxInside = maxOf(maxInside, inside.incrementAndGet()); maxHeld = maxOf(maxHeld, held.addAndGet(permits)) }
                        delay(holdMs)
                        synchronized(lock) { inside.decrementAndGet(); held.addAndGet(-permits) }
                    }
                }
            }.awaitAll()
        }
    }
    return maxInside to maxHeld
}

fun main() {
    home = File(System.getProperty("java.io.tmpdir"), "aurora-gov-shell-" + System.nanoTime()).apply { mkdirs() }
    try {
        // ---- the command gate ----
        ok("burst (4 slots) lets four commands run at once", peak(14, GovernorPolicy.permitsFor(4)).first == 4)
        ok("balanced (3 slots) lets three", peak(12, GovernorPolicy.permitsFor(3)).first == 3)
        ok("gentle (2 slots) lets two", peak(10, GovernorPolicy.permitsFor(2)).first == 2)
        ok("a single slot runs one at a time", peak(6, GovernorPolicy.permitsFor(1)).first == 1)
        peak(30, 1, 5).let { ok("the smallest share still never exceeds the gate (12)", it.second <= GovernorPolicy.GATE_PERMITS, it.toString()) }

        // Plans change while commands are running: shares of different sizes share one gate and never exceed it.
        run {
            val sizes = listOf(3, 6, 4, 12, 3, 6, 3, 4, 6, 12, 3, 3)
            val held = AtomicInteger()
            var worst = 0
            val lock = Any()
            runBlocking {
                withTimeout(30_000) {
                    sizes.map { p ->
                        async(Dispatchers.Default) {
                            TermuxRunner.inSlot(p) {
                                synchronized(lock) { worst = maxOf(worst, held.addAndGet(p)) }
                                delay(25)
                                held.addAndGet(-p)
                            }
                        }
                    }.awaitAll()
                }
            }
            ok("mixed command sizes finish (no deadlock) and never exceed 12 permits", worst <= 12 && held.get() == 0, "worst=$worst held=${held.get()}")
        }

        // A command that gives up while waiting (Stop) hands back whatever it had collected.
        run {
            val release = kotlinx.coroutines.CompletableDeferred<Unit>()
            runBlocking {
                val holder = launch(Dispatchers.Default) { TermuxRunner.inSlot(10) { release.await() } }
                delay(100)
                val waiter = launch(Dispatchers.Default) { TermuxRunner.inSlot(6) { delay(10_000) } }
                delay(200) // takes the two free permits, then waits for four more
                waiter.cancel(CancellationException("Stop"))
                waiter.join()
                release.complete(Unit)
                holder.join()
                val all = withTimeout(5_000) { async(Dispatchers.Default) { TermuxRunner.inSlot(12) { "whole gate" } }.await() }
                ok("a cancelled waiter returns its partial permits: the whole gate is free again", all == "whole gate")
            }
        }

        // A big command is not starved by a stream of small ones.
        run {
            var bigDone = -1L
            val t0 = System.nanoTime()
            runBlocking {
                withTimeout(30_000) {
                    val small = (1..24).map { async(Dispatchers.Default) { TermuxRunner.inSlot(3) { delay(30) } } }
                    delay(20)
                    val big = async(Dispatchers.Default) { TermuxRunner.inSlot(12) { bigDone = (System.nanoTime() - t0) / 1_000_000 } }
                    small.awaitAll(); big.await()
                }
            }
            ok("a whole-gate command runs before the stream of small ones ends", bigDone in 0..400, "$bigDone ms")
        }

        // ---- the shell prelude ----
        val burst = plan("burst", 8, screenOn = false)
        val balanced = plan("balanced", 8, screenOn = true)
        val gentle = plan("gentle", 8, screenOn = true, thermal = 2)

        bash(PerformanceShell.prelude(burst) + "\necho \"\$AURORA_TIER \$AURORA_JOBS \$AURORA_NICE \$MAKEFLAGS \$OMP_NUM_THREADS \$GOMAXPROCS \$CARGO_BUILD_JOBS \$CMAKE_BUILD_PARALLEL_LEVEL\"").let {
            ok("burst: every core is announced to build tools", it.out.trim() == "burst 8 0 -j8 8 8 8 8", it.out)
        }
        bash(PerformanceShell.prelude(balanced) + "\necho \"\$AURORA_TIER \$AURORA_JOBS \$AURORA_NICE \$MAKEFLAGS\"").let {
            ok("balanced: six jobs, nice 2", it.out.trim() == "balanced 6 2 -j6", it.out)
        }
        bash(PerformanceShell.prelude(gentle) + "\necho \"\$AURORA_TIER \$AURORA_JOBS \$AURORA_NICE \$MAKEFLAGS\"").let {
            ok("gentle: two jobs, nice 10", it.out.trim() == "gentle 2 10 -j2", it.out)
        }
        bash(PerformanceShell.prelude(burst) + "\necho \"\$MAKEFLAGS \$OMP_NUM_THREADS\"", mapOf("MAKEFLAGS" to "-j3 -k", "OMP_NUM_THREADS" to "1")).let {
            ok("settings the user already made are kept", it.out.trim() == "-j3 -k 1", it.out)
        }

        // ripgrep's thread count
        bash(PerformanceShell.prelude(burst) + "\ncat \"\$RIPGREP_CONFIG_PATH\"").let {
            ok("ripgrep is told the thread count through a config file", it.out.trim() == "--threads=8", it.out)
        }
        bash(PerformanceShell.prelude(burst) + "\necho \"\$RIPGREP_CONFIG_PATH\"", mapOf("RIPGREP_CONFIG_PATH" to "/x/own.rc")).let {
            ok("an own ripgrep config is not overridden", it.out.trim() == "/x/own.rc", it.out)
        }
        ok("a different plan writes its own config file, not the old one", run {
            bash(PerformanceShell.prelude(gentle) + "\ncat \"\$RIPGREP_CONFIG_PATH\"").out.trim() == "--threads=2"
        })

        // priority, in real bash (skipped quietly when the machine refuses renice)
        val baseNice = bash("ps -o ni= -p \$\$").out.trim().toIntOrNull()
        fun niceUnder(p: Plan): Int? = bash(PerformanceShell.prelude(p) + "\nbash -c 'ps -o ni= -p \$\$'").out.trim().toIntOrNull()
        if (baseNice != null && bash("renice -n 1 -p \$\$ >/dev/null 2>&1; echo \$?").out.trim() == "0") {
            ok("burst leaves the priority alone (and so do its children)", niceUnder(burst) == baseNice, "${niceUnder(burst)} vs $baseNice")
            ok("balanced lowers it by 2, and a child process inherits that", niceUnder(balanced) == baseNice + 2, "${niceUnder(balanced)} vs $baseNice")
            ok("gentle lowers it by 10", niceUnder(gentle) == baseNice + 10, "${niceUnder(gentle)} vs $baseNice")
        } else println("ok   (skipped: renice not usable here)")
        ok("only the gentle prelude touches disk priority", PerformanceShell.prelude(gentle).contains("ionice") && !PerformanceShell.prelude(balanced).contains("ionice") && !PerformanceShell.prelude(burst).contains("renice"))

        // the prelude never disturbs the command
        ok("output of the command is exactly its own", bash(PerformanceShell.wrap("printf hi", gentle)).out == "hi")
        ok("exit status is preserved", bash(PerformanceShell.wrap("exit 7", balanced)).code == 7)
        ok("the command still sees the shell's own variables", bash(PerformanceShell.wrap("echo \$HOME", burst)).out.trim() == home.path)
        ok("running the prelude twice (nested wrappers) is harmless", bash(PerformanceShell.prelude(gentle) + "\n" + PerformanceShell.wrap("echo \$AURORA_TIER", burst)).out.trim() == "burst")
        ok("with renice missing from PATH nothing is printed and the command still runs", run {
            val r = bash("PATH=/nonexistent:/bin; ${PerformanceShell.prelude(gentle).replace("command -v renice", "command -v renice-missing")}\necho ran")
            r.out.trim() == "ran"
        })
        ok("a prelude with an unset-variable guard survives set -u", bash("set -u\n" + PerformanceShell.wrap("echo fine", balanced)).out.trim().endsWith("fine"))
    } finally {
        deleteTree(home)
    }
    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    if (failures != 0) System.exit(1)
}
