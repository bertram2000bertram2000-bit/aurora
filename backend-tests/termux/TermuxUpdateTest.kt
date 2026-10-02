import android.content.pm.PackageManager
import com.aurora.agent.service.TermuxBridge
import com.aurora.agent.service.TermuxRunner
import com.aurora.agent.service.TermuxScripts
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

/*
 * The bridge update, end to end with real processes: the previous bridge (version 3, as shipped in v1.12.x) is started in a
 * private HOME; Aurora's TermuxBridge notices it is old, replaces it through it, and the new bridge, the environment cache, the
 * `aurora-py` helper and the rollbacks are exercised. Nothing here needs a phone.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private lateinit var token: String

private fun rawHealth(): JSONObject? = runCatching {
    val c = URL("http://127.0.0.1:8732/health").openConnection() as HttpURLConnection
    c.connectTimeout = 800; c.readTimeout = 3000
    c.setRequestProperty("X-Aurora-Token", token)
    try { if (c.responseCode == 200) JSONObject(c.inputStream.bufferedReader().readText()) else null } finally { c.disconnect() }
}.getOrNull()

/** One command straight to the bridge, as the app's own HTTP request would send it. */
private fun rawRun(cmd: String): JSONObject {
    val c = URL("http://127.0.0.1:8732/run").openConnection() as HttpURLConnection
    c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 2000; c.readTimeout = 60000
    c.setRequestProperty("X-Aurora-Token", token)
    c.setRequestProperty("Content-Type", "application/json")
    c.outputStream.use { it.write(JSONObject().put("id", "t" + System.nanoTime()).put("command", cmd).put("timeout", 50).toString().toByteArray()) }
    try { return JSONObject(c.inputStream.bufferedReader().readText()) } finally { c.disconnect() }
}

private fun waitFor(seconds: Int, what: () -> Boolean): Boolean {
    val end = System.nanoTime() + seconds * 1_000_000_000L
    while (System.nanoTime() < end) { if (what()) return true; Thread.sleep(150) }
    return what()
}

private fun ms(block: () -> Unit): Long { val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1_000_000 }

fun main() {
    // ---- the shipped number matches the script
    val declared = Regex("""(?m)^VERSION = (\d+)""").find(TermuxBridge.SCRIPT)?.groupValues?.get(1)?.toInt()
    ok("LATEST equals the VERSION inside the shipped bridge", declared == TermuxBridge.LATEST, "script $declared, LATEST ${TermuxBridge.LATEST}")

    val tmp = Files.createTempDirectory("aurora-update-").toFile()
    val home = File(tmp, "home").also { it.mkdirs() }
    val aur = File(home, ".aurora").also { it.mkdirs() }
    val prefix = File(tmp, "usr")
    File(prefix, "bin").mkdirs()
    // Termux has its own sh at $PREFIX/bin/sh, which is what the aurora-py wrapper's first line names.
    Files.createSymbolicLink(File(prefix, "bin/sh").toPath(), File("/bin/sh").toPath())
    // ...and a `python`, which Termux has and some Linux images only have as python3.
    val python3 = listOf("/usr/bin/python3", "/usr/local/bin/python3", "/bin/python3").first { File(it).exists() }
    Files.createSymbolicLink(File(prefix, "bin/python").toPath(), File(python3).toPath())
    File(tmp, "tmp").mkdirs()
    val profile = File(home, ".profile")
    profile.writeText("export PATH=\"${prefix}/bin:\$PATH\"\nexport AURORA_TEST_FOO=bar\n")

    val ctx = TestContext(PackageManager(), permission = false)
    token = TermuxBridge.token(ctx)
    File(aur, "token").writeText(token + "\n")
    val v3 = File("backend-tests/termux/bridge_v3.py").readText()
    File(aur, "bridge.py").writeText(v3)

    val env = mapOf("HOME" to home.path, "PREFIX" to prefix.path, "TMPDIR" to File(tmp, "tmp").path, "AURORA_PY_IDLE" to "120")
    fun launch(): Process = ProcessBuilder("python3", File(aur, "bridge.py").path).apply {
        environment().putAll(env)
        redirectOutput(ProcessBuilder.Redirect.DISCARD); redirectError(ProcessBuilder.Redirect.DISCARD)
        directory(home)
    }.start()

    val old = launch()
    try {
        ok("the previous bridge (v3) is serving", waitFor(15) { rawHealth()?.optInt("version") == 3 }, rawHealth().toString())

        // ---- what v3 costs per command with a slow login profile (emulated: the sleep stands in for Termux's profile scripts)
        profile.appendText("sleep 0.8\n")
        rawRun("true")
        val v3Ms = ms { repeat(4) { rawRun("true") } }
        println("     emulated slow profile (0.8 s of profile scripts): v3 took $v3Ms ms for 4 commands")

        // ---- Aurora notices the old bridge and replaces it
        val h = runBlocking { TermuxBridge.health(ctx) }
        ok("health() reports the old version once", h?.version == 3, h.toString())
        val tUpdate = System.nanoTime()
        val upgraded = waitFor(90) { rawHealth()?.optInt("version") == TermuxBridge.LATEST }
        ok("the old bridge is replaced by the new one without anyone pasting a command", upgraded, rawHealth().toString())
        println("     update took ${(System.nanoTime() - tUpdate) / 1_000_000} ms")
        val newPid = rawHealth()?.optInt("pid") ?: -1
        ok("it is a different process", newPid > 0 && newPid.toLong() != old.pid(), "pid $newPid")
        ok("the new bridge file is in place", File(aur, "bridge.py").readText().trim() == TermuxBridge.SCRIPT.trim(), "")
        ok("the previous bridge was kept as bridge.py.prev", File(aur, "bridge.py.prev").readText() == v3)
        ok("the Python session helper was installed", File(aur, "pysession.py").readText().trim() == TermuxScripts.PYSESSION.trim())
        ok("aurora-py is on the PATH", File(prefix, "bin/aurora-py").let { it.isFile && it.canExecute() })
        ok("no side files are left behind", aur.list()!!.none { it.endsWith(".new") }, aur.list()!!.joinToString())
        ok("the token is untouched", File(aur, "token").readText().trim() == token)
        ok("a current bridge is left alone", runBlocking { TermuxBridge.health(ctx) }?.version == TermuxBridge.LATEST)

        // ---- the environment cache
        val first = rawRun("echo \$AURORA_TEST_FOO")
        ok("a command sees what the login profile exports", first.optString("stdout").trim() == "bar", first.toString())
        ok("the bridge reports that it caches the environment", rawHealth()?.optBoolean("envCache", false) == true)
        val v4Ms = ms { repeat(4) { rawRun("true") } }
        println("     emulated slow profile: v4 took $v4Ms ms for the same 4 commands (v3: $v3Ms ms)")
        ok("with a slow profile the commands are several times faster than v3", v4Ms * 4 < v3Ms, "v4 $v4Ms ms, v3 $v3Ms ms")
        ok("a command is not a login shell any more", rawRun("shopt -q login_shell && echo login || echo plain").optString("stdout").trim() == "plain")
        ok("PATH from the profile reaches the command", rawRun("echo \$PATH").optString("stdout").startsWith(prefix.path + "/bin:"))
        profile.writeText("export PATH=\"${prefix}/bin:\$PATH\"\nexport AURORA_TEST_FOO=changed\n")
        ok("a changed profile is picked up by the next command", rawRun("echo \$AURORA_TEST_FOO").optString("stdout").trim() == "changed")
        val exit = rawRun("exit 7")
        ok("exit codes come through", exit.optInt("exit") == 7, exit.toString())

        // ---- aurora-py through the app's own runner
        val a = runBlocking { TermuxRunner.run(ctx, "aurora-py -c 'x = 40'", null, 30) }
        val b = runBlocking { TermuxRunner.run(ctx, "aurora-py -c 'x + 2'", null, 30) }
        ok("aurora-py keeps its variables between runner calls", a.exitCode == 0 && b.stdout.trim() == "Out: 42", a.toString() + " | " + b.toString())
        runBlocking { TermuxRunner.run(ctx, "aurora-py --stop", null, 30) }

        // ---- ifIdle only acts when no command is running
        var ranIdle = false
        val busy = Thread { runBlocking { TermuxRunner.run(ctx, "sleep 2", null, 30) } }
        busy.start()
        Thread.sleep(600)
        val whileBusy = runBlocking { TermuxRunner.ifIdle { ranIdle = true; "ran" } }
        ok("ifIdle declines while a command runs", whileBusy == null && !ranIdle)
        busy.join()
        val afterwards = runBlocking { TermuxRunner.ifIdle { "ran" } }
        ok("and runs once it is quiet", afterwards == "ran")
        val after = runBlocking { TermuxRunner.run(ctx, "echo still-works", null, 30) }
        ok("the gate is fully released afterwards", after.stdout.trim() == "still-works")

        // ---- a new bridge that doesn't even compile is refused before anything is replaced
        val before = File(aur, "bridge.py").readText()
        val pidBefore = rawHealth()?.optInt("pid")
        val rejected = runBlocking { TermuxRunner.run(ctx, TermuxBridge.updateCommand(bridge = "def broken(:\n"), null, 60) }
        ok("a script with a syntax error is rejected", rejected.stdout.contains("AURORA_BRIDGE_UPDATE_REJECTED bridge"), rejected.toString())
        ok("nothing was replaced", File(aur, "bridge.py").readText() == before && aur.list()!!.none { it.endsWith(".new") })
        ok("the running bridge is the same process", rawHealth()?.optInt("pid") == pidBefore)

        // ---- a new bridge that compiles but quits at once: the old one stays, the file is put back
        val quitter = runBlocking { TermuxRunner.run(ctx, TermuxBridge.updateCommand(bridge = "VERSION = 99\nimport sys\nsys.exit(0)\n"), null, 60) }
        ok("the update command itself reports success", quitter.stdout.contains("AURORA_BRIDGE_UPDATED"), quitter.toString())
        ok("the bridge file is put back", waitFor(40) { File(aur, "bridge.py").readText() == before }, File(aur, "bridge.py").readText().take(80))
        ok("the old bridge never stopped serving", rawHealth()?.let { it.optInt("version") == TermuxBridge.LATEST && it.optInt("pid") == pidBefore } == true, rawHealth().toString())

        // ---- worst case: the new bridge stops the old one and then dies. The watchdog starts the old file again.
        val killer = """
            VERSION = 99
            import os, sys, urllib.request
            t = open(os.path.expanduser("~/.aurora/token")).read().strip()
            try:
                urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:8732/shutdown", data=b"{}", method="POST", headers={"X-Aurora-Token": t}), timeout=3).read()
            except Exception:
                pass
            sys.exit(1)
        """.trimIndent() + "\n"
        val worst = runBlocking { TermuxRunner.run(ctx, TermuxBridge.updateCommand(bridge = killer), null, 60) }
        ok("the update command reports success", worst.stdout.contains("AURORA_BRIDGE_UPDATED"), worst.toString())
        val restored = waitFor(60) { rawHealth()?.let { it.optInt("version") == TermuxBridge.LATEST && it.optInt("pid") != pidBefore } == true }
        ok("a bridge is serving again, started from the restored file", restored, rawHealth().toString())
        ok("the file on disk is the working one", File(aur, "bridge.py").readText() == before)
        val still = rawRun("echo alive")
        ok("and it runs commands", still.optString("stdout").trim() == "alive", still.toString())
    } finally {
        runCatching { rawRun("true"); URL("http://127.0.0.1:8732/shutdown").openConnection().let { (it as HttpURLConnection).apply { requestMethod = "POST"; doOutput = true; setRequestProperty("X-Aurora-Token", token); outputStream.write("{}".toByteArray()); responseCode } } }
        old.destroyForcibly()
        waitFor(5) { rawHealth() == null }
    }

    // ---- a refused update is not tried again and again (fake bridge that rejects the files)
    val fake = FakeBridge()
    fake.version = 2
    fake.runStdout = "AURORA_BRIDGE_UPDATE_REJECTED bridge"
    fake.start()
    val ctx2 = TestContext(PackageManager(), permission = false)
    runBlocking { TermuxBridge.health(ctx2) }
    ok("an old bridge gets one update command", waitFor(10) { fake.runs.get() == 1 }, fake.runs.get().toString())
    Thread.sleep(500)
    ok("the refusal is remembered for these scripts", ctx2.prefs.getString("bridgeUpdateRefused", null) != null)
    runBlocking { TermuxBridge.health(ctx2); delay(200); TermuxBridge.health(ctx2) }
    Thread.sleep(1500)
    ok("later health checks don't send it again", fake.runs.get() == 1, fake.runs.get().toString())
    fake.stop()

    File(tmp.path).deleteRecursively()
    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
