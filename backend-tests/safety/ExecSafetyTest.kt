import android.content.Context
import android.content.StubContext
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.safety.*
import com.aurora.agent.service.TermuxResult
import com.aurora.agent.tools.Gate
import com.aurora.agent.tools.ToolError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/*
 * ExecSafety end to end, with a real bash standing in for Termux: what read_only does for each kind of command,
 * what happens when the claim is wrong, and that none of it runs more than two heavy scripts at a time.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private lateinit var base: File

private fun bash(script: String, dir: File? = null): TermuxResult {
    val pb = ProcessBuilder("bash", "-c", script)
    pb.environment()["AURORA_CP_ROOT"] = File(base, "cp").path
    pb.environment()["HOME"] = File(base, "home").path
    dir?.let { pb.directory(it) }
    val p = pb.start()
    val out = p.inputStream.bufferedReader().readText()
    val err = p.errorStream.bufferedReader().readText()
    return TermuxResult(p.waitFor(), out, err, null, false)
}

/** What Termux would do with a script: run it in bash. Records every script so the tests can see which ones ran. */
private class ShellRunner : ScriptRunner {
    val scripts = CopyOnWriteArrayList<String>()
    val running = AtomicInteger(0)
    val maxRunning = AtomicInteger(0)
    @Volatile var delayMs = 0L
    @Volatile var intercept: ((String) -> TermuxResult?)? = null

    override suspend fun run(context: Context, script: String, workdir: String?, timeoutSec: Int): TermuxResult {
        scripts += script
        intercept?.invoke(script)?.let { return it }
        val n = running.incrementAndGet()
        maxRunning.updateAndGet { maxOf(it, n) }
        try {
            if (delayMs > 0) delay(delayMs)
            return withContext(Dispatchers.IO) { bash(script) }
        } finally {
            running.decrementAndGet()
        }
    }

    fun snapshots() = scripts.filter { it.contains("MODE=") }
    fun seals() = scripts.filter { it.contains("AURORA:UNCHANGED") && !it.contains("MODE=") }
}

private fun opts(safety: ExecSafety, readOnly: Boolean, vararg backup: String): ExecSafety.Opts {
    val o = JSONObject().put("read_only", readOnly)
    if (backup.isNotEmpty()) o.put("backup_paths", org.json.JSONArray().also { a -> backup.forEach { a.put(it) } })
    return safety.opts(o)
}

private fun ws(name: String, bigMb: Int = 0): File {
    val d = File(base, name).apply { mkdirs() }
    File(d, "keep.txt").writeText("keep\n")
    File(d, "data").mkdirs()
    File(d, "data/x.csv").writeText("1,2\n")
    if (bigMb > 0) File(d, "big.bin").writeBytes(ByteArray(bigMb * 1024 * 1024))
    return d
}

private fun cpDirs(): Int = File(base, "cp").list()?.count { it.startsWith("cp-") } ?: 0

fun main() = runBlocking<Unit> {
    base = File(System.getProperty("java.io.tmpdir"), "aurora-es-test-" + System.nanoTime()).apply { mkdirs() }
    File(base, "home").mkdirs()
    ExecSafety.resetCaches()
    ReadOnlyTrust.clear()
    val ctx = StubContext()
    var chatNo = 0
    fun fresh(runner: ShellRunner = ShellRunner()): Pair<ExecSafety, ShellRunner> {
        val chat = "chat-${++chatNo}"
        ReadOnlyTrust.forget(chat)
        return ExecSafety(ctx, chat, runner) to runner
    }

    // 1. a command that is known to only read: no script runs at all
    run {
        val w = ws("t1")
        val (s, r) = fresh()
        val p = s.prepare("grep -r keep . 2>/dev/null | head", w.path, opts(s, true))
        ok("reads: no checkpoint", p.checkpointId == null && !p.readOnly && !p.watching)
        ok("reads: no Termux call at all", r.scripts.isEmpty(), r.scripts.size.toString())
        val f = s.finish(p)
        ok("reads: nothing to seal", f.undoId == null && !f.violation && r.scripts.isEmpty())
        val p2 = s.prepare("grep -r keep . 2>/dev/null | head", w.path, opts(s, false))
        ok("reads without the claim need no checkpoint either", p2.checkpointId == null && r.scripts.isEmpty())
    }

    // 2. the command itself writes: read_only is ignored, the folder is saved, the chat is not believed again
    run {
        val w = ws("t2")
        val (s, r) = fresh()
        val chat = "chat-$chatNo"
        val p = s.prepare("cat keep.txt > out.txt", w.path, opts(s, true))
        ok("writer: saved like any other command", p.checkpointId != null && !p.readOnly && !p.watching && r.snapshots().single().contains("MODE=FULL"), r.snapshots().toString())
        ok("writer: the AI is told", p.note.contains("read_only was ignored") && p.note.contains("out.txt"), p.note)
        ok("writer: the chat is no longer trusted", ReadOnlyTrust.distrusted(chat))
        bash("echo made > out.txt", w)
        val f = s.finish(p)
        ok("writer: undo is available", f.undoId == p.checkpointId && f.note.contains("Changed") && f.note.contains("read_only was ignored"), f.note)
        ok("writer: that is not a second violation", !f.violation)
        val rev = s.revert(f.undoId!!, false)
        ok("writer: undo restores", !File(w, "out.txt").exists() && rev.contains("Restored"), rev)
    }

    // 3. a chat that was wrong once is not believed: programs are saved first too
    run {
        val w = ws("t3")
        val (s, r) = fresh()
        ReadOnlyTrust.strike("chat-$chatNo")
        val p = s.prepare("python3 analyze.py", w.path, opts(s, true))
        ok("distrusted: saved first", p.checkpointId != null && !p.readOnly && r.snapshots().single().contains("MODE=FULL"), r.snapshots().toString())
        ok("distrusted: the AI is told why", p.note.contains("earlier read_only command"), p.note)
        s.finish(p)
        val q = s.prepare("grep -r keep .", w.path, opts(s, true))
        ok("distrusted: a command that only reads still needs no checkpoint", q.checkpointId == null)
    }

    // 4. a program that really only reads, on a small folder: saved, checked, dropped
    run {
        val w = ws("t4")
        val (s, r) = fresh()
        val before = cpDirs()
        val p = s.prepare("python3 analyze.py", w.path, opts(s, true))
        ok("program, small folder: saved (so a wrong claim can be undone)", p.checkpointId != null && p.readOnly && !p.watching && r.snapshots().single().contains("MODE=AUTO"), p.note)
        ok("program, small folder: really copied", File(base, "cp/${p.checkpointId}/r1.tar").exists())
        bash("cat keep.txt data/x.csv > /dev/null", w)
        val f = s.finish(p)
        ok("program, small folder: nothing changed", f.undoId == null && !f.violation && f.note.contains("no file changed"), f.note)
        ok("program, small folder: checkpoint dropped", cpDirs() == before)
        ok("program, small folder: still trusted", !ReadOnlyTrust.distrusted("chat-$chatNo"))
    }

    // 5. a program that writes although it was called read-only, on a small folder: reported, and undoable
    run {
        val w = ws("t5")
        val (s, _) = fresh()
        val p = s.prepare("python3 analyze.py", w.path, opts(s, true))
        bash("echo changed-by-the-script-today > keep.txt; rm data/x.csv", w)
        val f = s.finish(p)
        ok("wrong claim, small folder: reported", f.violation && f.note.contains("WARNING") && f.note.contains("read_only=true"), f.note)
        ok("wrong claim, small folder: undo exists", f.undoId == p.checkpointId && f.note.contains("Undo restores"), f.note)
        ok("wrong claim, small folder: chat no longer trusted", ReadOnlyTrust.distrusted("chat-$chatNo"))
        s.revert(f.undoId!!, false)
        ok("wrong claim, small folder: restored", File(w, "keep.txt").readText() == "keep\n" && File(w, "data/x.csv").exists())
    }

    // 6. a program on a big folder: watched, not copied, and the size check is not repeated
    run {
        val w = ws("t6", bigMb = 9)
        val (s, r) = fresh()
        val p = s.prepare("python3 analyze.py", w.path, opts(s, true))
        ok("program, big folder: watched", p.checkpointId != null && p.readOnly && p.watching && r.snapshots().single().contains("MODE=AUTO"), p.note)
        ok("program, big folder: nothing copied", File(base, "cp/${p.checkpointId}").list()!!.none { it.endsWith(".tar") })
        val f = s.finish(p)
        ok("program, big folder: nothing changed", f.undoId == null && !f.violation && f.note.contains("no file changed"), f.note)
        val p2 = s.prepare("python3 analyze.py", w.path, opts(s, true))
        ok("program, big folder: next time the size check is skipped", p2.watching && r.snapshots().last().contains("MODE=WATCH"), r.snapshots().last().lines().firstOrNull { it.startsWith("MODE") } ?: "")
        s.finish(p2)
    }

    // 7. a program on a big folder that writes: found afterwards, and cannot be undone
    run {
        val w = ws("t7", bigMb = 9)
        val (s, _) = fresh()
        val p = s.prepare("python3 analyze.py", w.path, opts(s, true))
        bash("echo oops > report.txt; echo more >> keep.txt", w)
        val f = s.finish(p)
        ok("wrong claim, big folder: reported with the files", f.violation && f.note.contains("report.txt") && f.note.contains("keep.txt"), f.note)
        ok("wrong claim, big folder: says it cannot be undone", f.undoId == null && f.note.contains("cannot undo"), f.note)
        ok("wrong claim, big folder: chat no longer trusted", ReadOnlyTrust.distrusted("chat-$chatNo"))
        val q = s.prepare("python3 analyze.py", w.path, opts(s, true))
        ok("after a wrong claim the same command is saved in full", q.checkpointId != null && !q.watching && File(base, "cp/${q.checkpointId}/r1.tar").exists(), q.note)
        s.finish(q)
    }

    // 8. a folder that cannot be saved (no space...) is watched instead of refusing a command that says it reads
    run {
        val w = ws("t8")
        val (s, r) = fresh()
        var first = true
        r.intercept = { script ->
            if (first && script.contains("MODE=AUTO")) { first = false; TermuxResult(0, "AURORA:NOSPACE only 10 KB free\n", "", null, false) } else null
        }
        val p = s.prepare("python3 analyze.py", w.path, opts(s, true))
        ok("cannot save: watched instead", p.watching && p.readOnly && r.snapshots().last().contains("MODE=WATCH"), p.note)
        s.finish(p)
    }

    // 9. Termux does not answer: the command does not run
    run {
        val w = ws("t9")
        val (s, r) = fresh()
        r.intercept = { TermuxResult(null, "", "", "Termux isn't reachable", false) }
        val e = runCatching { s.prepare("python3 analyze.py", w.path, opts(s, true)) }.exceptionOrNull()
        ok("no Termux: refused", e is ToolError && e.message!!.contains("reachable"), e.toString())
        val after = runCatching { s.finishId("cp-00000000000001-aaaaaa", "", true) }.getOrNull()
        ok("no answer while sealing: says it could not verify", after != null && after.note.contains("not verified") && !after.violation, after?.note.orEmpty())
    }

    // 10. normal commands are unchanged: saved in full, no claim, nothing is watched
    run {
        val w = ws("t10")
        val (s, r) = fresh()
        val p = s.prepare("rm keep.txt", w.path, opts(s, false))
        ok("normal: saved in full", p.checkpointId != null && !p.readOnly && r.snapshots().single().contains("MODE=FULL"))
        bash("rm keep.txt", w)
        val f = s.finish(p)
        ok("normal: undo", f.undoId != null && !f.violation && f.note.contains("Changed"), f.note)
        ok("normal: nobody is distrusted for it", !ReadOnlyTrust.distrusted("chat-$chatNo"))
        val p2 = s.prepare("python3 analyze.py", w.path, opts(s, false))
        ok("normal program: saved in full", p2.checkpointId != null && !p2.readOnly && r.snapshots().last().contains("MODE=FULL"))
        s.finish(p2)
    }

    // 11. trust is kept per chat
    run {
        val w = ws("t11")
        val (a, _) = fresh(); val chatA = "chat-$chatNo"
        val (b, rb) = fresh(); val chatB = "chat-$chatNo"
        a.prepare("echo x > o.txt", w.path, opts(a, true))
        ok("one chat is distrusted, the other is not", ReadOnlyTrust.distrusted(chatA) && !ReadOnlyTrust.distrusted(chatB))
        val p = b.prepare("python3 analyze.py", w.path, opts(b, true))
        ok("the other chat still gets read_only", p.readOnly && rb.snapshots().single().contains("MODE=AUTO"))
        b.finish(p)
    }

    // 12. the AI's own backup_paths still apply
    run {
        val w = ws("t12")
        val extra = File(base, "outside-file.txt").apply { writeText("orig") }
        val (s, r) = fresh()
        val p = s.prepare("python3 analyze.py", w.path, opts(s, true, extra.path))
        ok("backup_paths are part of what is checked", r.snapshots().single().contains(extra.path.replace("'", "'\\''")), r.snapshots().single().take(300))
        s.finish(p)
    }

    // 13. parallel commands: at most two heavy scripts run at the same time
    run {
        val w = ws("t13")
        val (s, r) = fresh()
        r.delayMs = 120
        val results = coroutineScope {
            (1..6).map { i -> async(Dispatchers.Default) { s.prepare("rm file$i.txt", w.path, opts(s, false)) } }.awaitAll()
        }
        ok("six parallel commands all got a checkpoint", results.size == 6 && results.all { it.checkpointId != null }, results.map { it.checkpointId }.toString())
        ok("never more than two heavy scripts at once", r.maxRunning.get() in 1..2, "max ${r.maxRunning.get()}")
        results.forEach { s.finish(it) }
        ok("and the same for sealing", r.maxRunning.get() in 1..2, "max ${r.maxRunning.get()}")
    }

    // 14. reading a command is remembered
    run {
        val a1 = ExecSafety.memoAssess("grep -r x src | head", "/tmp/aurora-memo", emptyList())
        val a2 = ExecSafety.memoAssess("grep -r x src | head", "/tmp/aurora-memo", emptyList())
        val a3 = ExecSafety.memoAssess("grep -r x src | head", "/tmp/aurora-memo-2", emptyList())
        ok("the same command is read once", a1 === a2)
        ok("a different folder is a different reading", a1 !== a3)
    }

    // 15. what the approval card says
    run {
        val w = ws("t15")
        val (s, _) = fresh()
        fun card(cmd: String, ro: Boolean = true) = s.previewLines(cmd, w.path, opts(s, ro)).joinToString("\n") { it.text }
        ok("card: reads", card("grep -r keep . 2>/dev/null").contains("Only reads"), card("grep -r keep . 2>/dev/null"))
        ok("card: writer", card("echo x > o.txt").contains("ignored") && card("echo x > o.txt").contains("Saved first"), card("echo x > o.txt"))
        ok("card: program", card("python3 analyze.py").contains("Aurora can't tell from the command") && card("python3 analyze.py").contains("checks"), card("python3 analyze.py"))
        ok("card: no claim, writer", card("echo x > o.txt", false).contains("Saved first") && !card("echo x > o.txt", false).contains("ignored"), card("echo x > o.txt", false))
        ReadOnlyTrust.strike("chat-$chatNo")
        ok("card: distrusted chat shows a normal save", card("python3 analyze.py").contains("Saved first") && !card("python3 analyze.py").contains("Aurora can't tell"), card("python3 analyze.py"))
    }

    // 16. the tool schema carries the flag, the same in every tool that uses it
    run {
        val props = ExecSafety.extraProps().map { it.first }
        ok("schema has read_only, backup_paths, acknowledge, reason, allow_unrevertible", props == listOf("read_only", "backup_paths", "acknowledge", "reason", "allow_unrevertible"), props.toString())
    }

    // 17. the time hint only appears when saving or checking was the slow part
    run {
        ok("hint: quick command has none", ExecSafety.timeHint(100, 500, 100, false) == null)
        ok("hint: slow save suggests read_only", ExecSafety.timeHint(3000, 500, 200, false)?.contains("read_only=true") == true)
        ok("hint: slow check suggests a smaller folder", ExecSafety.timeHint(500, 500, 3000, true)?.let { it.contains("smaller cwd") && !it.contains("read_only=true") } == true)
        ok("hint: a long command is not blamed on the safety net", ExecSafety.timeHint(1500, 60_000, 1500, false) == null)
    }

    // 18. gate: read_only does not change what asks or is blocked
    run {
        val (s, _) = fresh()
        val g = s.gate("rm -rf ~", null, opts(s, true), PermissionMode.FULL_AUTO)
        ok("read_only cannot unblock a forbidden command", g != null && g.gate == Gate.BLOCK)
        val g2 = s.gate("reboot", null, opts(s, true), PermissionMode.FULL_AUTO)
        ok("read_only does not skip a risky-command notice", g2 != null && g2.gate == Gate.ALLOW)
        val e = runCatching { s.prepare("reboot", "/tmp", opts(s, true)) }.exceptionOrNull()
        ok("read_only does not skip the acknowledgement", e is ToolError && e.message!!.contains("AUR-A110"), e.toString())
    }

    base.deleteRecursively()
    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    if (failures != 0) kotlin.system.exitProcess(1)
}
