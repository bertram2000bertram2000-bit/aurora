import com.aurora.agent.service.TermuxJobs
import com.aurora.agent.service.TermuxJobs.Status
import java.io.File

private var failures = 0
private lateinit var home: File

private class Out(val code: Int, val out: String, val err: String)

private fun sh(script: String, timeoutSec: Long = 60): Out {
    val pb = ProcessBuilder("bash", "-lc", script)
    pb.environment()["HOME"] = home.path
    val outF = File.createTempFile("sout", ".txt")
    val errF = File.createTempFile("serr", ".txt")
    pb.redirectOutput(outF)
    pb.redirectError(errF)
    pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
    val p = pb.start()
    val finished = p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
    if (!finished) { p.destroyForcibly(); return Out(-999, outF.readText(), errF.readText() + "TIMEOUT") }
    return Out(p.exitValue(), outF.readText(), errF.readText())
}

private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private fun start(name: String, command: String, cwd: String = home.path, limit: Int = 60): Status? =
    TermuxJobs.parseStatus(sh(TermuxJobs.launch(name, command, cwd, limit, "{\"command\":\"x\"}")).out)

private fun status(name: String, wait: Int = 0): Status? = TermuxJobs.parseStatus(sh(TermuxJobs.check(name, wait), 120).out)

fun main() {
    home = File(System.getProperty("java.io.tmpdir"), "aurora-jobs-test-" + System.nanoTime()).apply { mkdirs() }

    // names
    ok("name is stable", TermuxJobs.name("chat-12345678901234", "call_abc") == TermuxJobs.name("chat-12345678901234", "call_abc"))
    ok("name is safe", TermuxJobs.validName(TermuxJobs.name("x y/z;", "a b'\"\$(rm -rf /)")))
    ok("name of odd ids differs", TermuxJobs.name("c1", "toolu_1") != TermuxJobs.name("c1", "toolu_2"))
    ok("empty ids still give a name", TermuxJobs.validName(TermuxJobs.name("", "")))
    ok("bad name rejected", runCatching { TermuxJobs.launch("a b", "true", "/", 5, "{}") }.isFailure)
    ok("bad name rejected (injection)", runCatching { TermuxJobs.check("x;rm -rf /", 1) }.isFailure)

    // a normal job: output on both streams, exit code kept
    val t0 = System.currentTimeMillis()
    ok("launch returns started", start("j1", "echo hello; echo oops >&2; exit 3") == Status.STARTED)
    ok("check waits until done", status("j1", 20) == Status.DONE)
    val r = sh(TermuxJobs.read("j1"))
    ok("stdout kept", r.out.trim() == "hello", r.out)
    ok("stderr kept", r.err.trim() == "oops", r.err)
    ok("exit code kept", r.code == 3, r.code.toString())
    ok("meta kept", sh(TermuxJobs.meta("j1")).out.contains("\"command\""))
    sh(TermuxJobs.cleanup("j1"))
    ok("cleanup removes the folder", status("j1") == Status.MISSING)

    // the launch request must not wait for the command (it would hold the bridge's pipes open)
    val t1 = System.currentTimeMillis()
    ok("launch of a long job returns fast", start("j2", "sleep 20 & sleep 20; echo late") == Status.STARTED && System.currentTimeMillis() - t1 < 5000, "${System.currentTimeMillis() - t1} ms")
    ok("long job is running", status("j2") == Status.RUNNING)

    // stop
    val ts = System.currentTimeMillis()
    ok("stop answers", TermuxJobs.parseStatus(sh(TermuxJobs.stop("j2")).out) == Status.STOPPED)
    ok("stop is quick", System.currentTimeMillis() - ts < 8000, "${System.currentTimeMillis() - ts} ms")
    ok("stopped job is no longer running", status("j2") == Status.DONE)
    ok("stopped marker", sh(TermuxJobs.wasStopped("j2")).out.contains("stopped"))
    ok("stopped job leaves nothing behind", sh("ps -eo args | grep -c '[s]leep 20'").out.trim() == "0", sh("ps -eo args | grep '[s]leep 20'").out)
    sh(TermuxJobs.cleanup("j2"))

    // time limit
    ok("limit job starts", start("j3", "sleep 30", limit = 2) == Status.STARTED)
    ok("limit job ends", status("j3", 20) == Status.DONE)
    ok("time limit gives 124", sh(TermuxJobs.read("j3")).code == 124)
    sh(TermuxJobs.cleanup("j3"))

    // a command that ignores the polite stop still gets stopped
    ok("stubborn job starts", start("j4", "trap '' TERM; sleep 40; echo never") == Status.STARTED)
    Thread.sleep(500)
    val tk = System.currentTimeMillis()
    sh(TermuxJobs.stop("j4"), 60)
    ok("stubborn job stopped within 15s", System.currentTimeMillis() - tk < 15000, "${System.currentTimeMillis() - tk} ms")
    ok("stubborn job is done", status("j4") == Status.DONE)
    sh(TermuxJobs.cleanup("j4"))

    // awkward commands and folders survive the trip
    val tricky = "echo \"it's \$HOME\"; printf 'a\\tb\\n'; echo ünïcode ✓; cat <<'X'\nline \$1 `no`\nX\n"
    ok("tricky starts", start("j5", tricky) == Status.STARTED)
    ok("tricky done", status("j5", 20) == Status.DONE)
    val tr = sh(TermuxJobs.read("j5"))
    ok("tricky output exact", tr.out.contains("it's ${home.path}") && tr.out.contains("a\tb") && tr.out.contains("ünïcode ✓") && tr.out.contains("line \$1 `no`"), tr.out)
    sh(TermuxJobs.cleanup("j5"))

    val odd = File(home, "my dir's \"x\"").apply { mkdirs() }
    ok("odd folder starts", start("j6", "pwd", cwd = odd.path) == Status.STARTED)
    ok("odd folder done", status("j6", 20) == Status.DONE)
    ok("odd folder used", sh(TermuxJobs.read("j6")).out.trim() == odd.path)
    sh(TermuxJobs.cleanup("j6"))

    // a folder that is not there is reported, not ignored
    ok("missing folder starts", start("j7", "echo no", cwd = "/nonexistent/folder") == Status.STARTED)
    ok("missing folder done", status("j7", 20) == Status.DONE)
    val mr = sh(TermuxJobs.read("j7"))
    ok("missing folder error", mr.code == 1 && mr.err.contains("isn't reachable"), mr.err)
    sh(TermuxJobs.cleanup("j7"))

    // a runner that was killed without writing its result is reported as gone
    ok("killed job starts", start("j8", "sleep 30") == Status.STARTED)
    val pid = File(home, ".aurora/jobs/j8/pid").readText().trim()
    sh("kill -KILL $pid; sleep 0.3")
    ok("killed runner is gone", status("j8") == Status.GONE)
    sh(TermuxJobs.stop("j8")); sh("pkill -f 'sleep 30'"); sh(TermuxJobs.cleanup("j8"))

    // large output is cut, not lost
    ok("big job starts", start("j10", "head -c 600000 /dev/zero | tr '\\0' 'a'") == Status.STARTED)
    ok("big job done", status("j10", 20) == Status.DONE)
    val big = sh(TermuxJobs.read("j10"))
    ok("big output is cut with a note", big.out.length in 399_000..401_000 && big.out.contains("output cut"), big.out.length.toString())
    sh(TermuxJobs.cleanup("j10"))

    // a restart: nothing but the folder is needed to find the result again
    ok("restart job starts", start("j11", "sleep 1; echo survived") == Status.STARTED)
    Thread.sleep(2500)
    ok("result is waiting after the 'restart'", status("j11") == Status.DONE && sh(TermuxJobs.read("j11")).out.trim() == "survived")
    sh(TermuxJobs.cleanup("j11"))

    // Waiting on a job must not start helper programs (cat, grep, a sub-shell) every second: with a PATH that
    // holds nothing but sleep, the answers must still be right, so the polling uses only bash built-ins.
    val bin = File(home, "only-sleep").apply { mkdirs() }
    java.nio.file.Files.createSymbolicLink(File(bin, "sleep").toPath(), File("/bin/sleep").toPath())
    fun bare(script: String) = sh("PATH='${bin.path}'; $script", 120)
    ok("poll test job starts", start("j12", "sleep 30") == Status.STARTED)
    ok("a running job reads as running with no cat or grep", TermuxJobs.parseStatus(bare(TermuxJobs.check("j12", 2)).out) == Status.RUNNING)
    ok("stop works with no cat or grep", TermuxJobs.parseStatus(bare(TermuxJobs.stop("j12")).out) == Status.STOPPED)
    ok("a stopped job reads as done with no cat or grep", TermuxJobs.parseStatus(bare(TermuxJobs.check("j12", 5)).out) == Status.DONE)
    sh(TermuxJobs.cleanup("j12"))

    // A process that has died but was never collected by its parent is a zombie: it must not count as running.
    sh("mkdir -p \"\$HOME/.aurora/jobs/zomb\"; (sleep 0.2 & echo \$! > \"\$HOME/.aurora/jobs/zomb/pid\"; exec sleep 6) </dev/null >/dev/null 2>&1 &")
    Thread.sleep(700)
    ok("a zombie runner is not 'running'", status("zomb") == Status.GONE, status("zomb").toString())
    ok("a zombie is told apart from a live process by the same script", TermuxJobs.parseStatus(bare(TermuxJobs.check("zomb", 0)).out) == Status.GONE)
    sh(TermuxJobs.cleanup("zomb"))

    // status parsing
    ok("parse running", TermuxJobs.parseStatus("noise\nAURORA_JOB running\n") == Status.RUNNING)
    ok("parse nothing", TermuxJobs.parseStatus("hello") == null)
    ok("parse unknown word", TermuxJobs.parseStatus("AURORA_JOB banana") == null)

    println("total time ${System.currentTimeMillis() - t0} ms")
    home.deleteRecursively()
    if (failures > 0) { println("$failures FAILED"); System.exit(1) } else println("ALL OK")
}
