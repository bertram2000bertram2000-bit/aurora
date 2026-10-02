import android.content.pm.PackageManager
import com.aurora.agent.service.Searxng
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress

/*
 * A search must never wait for SearXNG to start. Against a fake Termux bridge (counts the commands it is given)
 * and a fake SearXNG on 127.0.0.1:8888.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private const val BASE = "http://127.0.0.1:8888"
private fun now() = System.nanoTime() / 1_000_000L

fun main() = runBlocking<Unit> {
    val bridge = FakeBridge()
    bridge.start()
    val ctx = TestContext(PackageManager(), permission = false)

    // A bridge request first: Termux.kt asks the bridge once for health, then the launcher runs through it.

    // 1. SearXNG asleep: the answer comes back at once, saying it is starting, and one launcher command is sent.
    val t0 = now()
    val first = Searxng.available(ctx, BASE)
    val took = now() - t0
    ok("an asleep SearXNG is reported, not waited for", !first.ok && first.message.contains("starting now"), first.message)
    ok("and the answer is quick (no cold-start wait)", took < 1_200, "$took ms")

    // 2. Many searches at the same moment: still one launcher command.
    val t1 = now()
    val many = (1..8).map { async { Searxng.available(ctx, BASE) } }.awaitAll()
    ok("concurrent searches all answer quickly", now() - t1 < 1_500 && many.all { !it.ok }, "${now() - t1} ms")
    delay(800)
    ok("SearXNG is started once, in the background", bridge.runs.get() == 1, bridge.runs.get().toString())

    // 3. SearXNG comes up: the next search uses it, without starting anything.
    val up = HttpServer.create(InetSocketAddress("127.0.0.1", 8888), 0)
    up.createContext("/healthz") { ex -> val b = "OK".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
    up.start()
    val runsBefore = bridge.runs.get()
    val running = Searxng.available(ctx, BASE)
    ok("a running SearXNG is used", running.ok, running.message)
    delay(300)
    ok("without starting another one", bridge.runs.get() <= runsBefore + 1, "${bridge.runs.get() - runsBefore} extra") // at most the idle "touch"
    delay(2_200) // long enough for the background start (it looks every 1.5 s) to see SearXNG and finish
    up.stop(0)

    // 4. Not installed: found out once, then remembered, so searches stop trying.
    Searxng.resetState()
    delay(1_800) // let the first background start notice SearXNG is down and give up waiting
    bridge.runStdout = "not-installed"
    val before = bridge.runs.get()
    Searxng.available(ctx, BASE)
    delay(1_200)
    ok("not-installed is detected by the background start", bridge.runs.get() >= before + 1, (bridge.runs.get() - before).toString())
    val after = bridge.runs.get()
    val memo = Searxng.available(ctx, BASE)
    ok("and then remembered instead of tried again", !memo.ok && memo.message.contains("isn't installed"), memo.message)
    delay(300)
    ok("no new launcher command for a remembered 'not installed'", bridge.runs.get() == after, (bridge.runs.get() - after).toString())

    // 5. A SearXNG on another machine is never started through Termux.
    Searxng.resetState()
    val r0 = bridge.runs.get()
    val remote = Searxng.available(ctx, "http://searxng.invalid:8888")
    delay(500)
    ok("a remote SearXNG that doesn't answer is reported, not started", !remote.ok && bridge.runs.get() == r0, "${remote.message} / ${bridge.runs.get() - r0} commands")

    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
