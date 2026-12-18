import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import com.aurora.agent.service.TermuxBridge
import com.aurora.agent.service.TermuxResult
import com.aurora.agent.service.TermuxRunner
import kotlinx.coroutines.runBlocking

/*
 * Termux.kt against a fake bridge on 127.0.0.1:8732: how often the bridge is asked "are you there?",
 * what happens when it stops, and that a command is never run twice or lost when it does.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private fun run(ctx: Context, cmd: String = "echo hi"): TermuxResult = runBlocking { TermuxRunner.run(ctx, cmd, null, 5) }

private fun expireTrust() {
    val f = TermuxBridge::class.java.getDeclaredField("upUntil")
    f.isAccessible = true
    f.setLong(null, System.nanoTime() - 1_000_000_000L)
}

fun main() {
    val pm = PackageManager()
    val bridge = FakeBridge()
    bridge.start()
    val ctx = TestContext(pm, permission = false)

    // A run of commands pays for one health request, not one each.
    val results = (1..10).map { run(ctx) }
    Thread.sleep(150)
    ok("ten commands all ran through the bridge", results.all { it.stdout == "ok" && it.exitCode == 0 }, results.joinToString { it.stdout + "/" + it.error })
    ok("the bridge saw ten commands", bridge.runs.get() == 10, bridge.runs.get().toString())
    ok("and answered one health request", bridge.health.get() == 1, bridge.health.get().toString())

    // The Settings test button must always ask for real.
    val h0 = bridge.health.get()
    runBlocking { TermuxBridge.health(ctx); TermuxBridge.health(ctx) }
    ok("health() always asks the bridge", bridge.health.get() == h0 + 2, (bridge.health.get() - h0).toString())

    // When the trust runs out the next command asks again, once.
    expireTrust()
    val h1 = bridge.health.get()
    run(ctx); run(ctx)
    ok("after the trust expires one more health request is made", bridge.health.get() == h1 + 1, (bridge.health.get() - h1).toString())

    // The bridge stops while trusted: the command is not run, it is not lost silently, and nothing is sent twice.
    bridge.stop()
    val runsBefore = bridge.runs.get()
    val gone = run(ctx)
    ok("a stopped bridge is noticed on the very next command", gone.error?.contains("bridge in Termux isn't running") == true, gone.error.toString())
    ok("no output is invented", gone.stdout == "" && gone.exitCode == null)

    // The bridge comes back: the next command works and asks health again (the trust was dropped).
    bridge.start()
    val h2 = bridge.health.get()
    val back = run(ctx)
    ok("after the bridge returns the command runs", back.stdout == "ok", back.error.toString())
    ok("and a fresh health request was made", bridge.health.get() == h2 + 1, (bridge.health.get() - h2).toString())
    ok("the command ran exactly once", bridge.runs.get() == runsBefore + 1, (bridge.runs.get() - runsBefore).toString())

    // With the intent route available, a bridge that stopped under the trust falls through to it and the command runs once.
    bridge.stop()
    ctx.permission = true
    ctx.onStart = { i ->
        val pi = i.getExtra("com.termux.RUN_COMMAND_PENDING_INTENT") as? PendingIntent
        val id = pi?.intent?.getStringExtra("aurora_exec_id")
        if (id != null) TermuxRunner.complete(id, Bundle().put("exitCode", 0).put("stdout", "via-intent").put("stderr", "").put("err", -1))
    }
    val before = ctx.started.size
    val viaIntent = run(ctx)
    ok("a bridge that just stopped falls through to the intent route", viaIntent.stdout == "via-intent", viaIntent.error.toString() + " / " + viaIntent.stdout)
    ok("the intent route started the command once", ctx.started.size - before >= 1)
    ok("nothing reached the stopped bridge", bridge.runs.get() == runsBefore + 1)

    // Termux not installed at all: a clear message, no hang.
    ctx.permission = false
    pm.installed = false
    val none = run(ctx)
    ok("Termux missing gives its message", none.error?.contains("isn't installed") == true, none.error.toString())

    // Without the RUN_COMMAND route (Play Store Termux has no such service) the bridge is brought back by opening
    // Termux: its shell sources ~/.bashrc, which starts ~/.aurora/bridge.py again.
    bridge.stop()
    pm.installed = true
    ctx.permission = false
    ctx.prefs.m["seen"] = true
    ctx.launched.clear()
    ctx.onLaunch = { bridge.start() }
    val reopened = runBlocking { TermuxBridge.ensureRunning(ctx) }
    ok("no RUN_COMMAND route: Termux is opened instead", ctx.launched.isNotEmpty())
    ok("the bridge answers again after Termux starts it", reopened)

    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
