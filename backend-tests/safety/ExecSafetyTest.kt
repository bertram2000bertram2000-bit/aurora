import android.content.Context
import android.content.StubContext
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.safety.*
import com.aurora.agent.service.TermuxResult
import com.aurora.agent.tools.Gate
import com.aurora.agent.tools.ToolError
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private var checks = 0
private fun ok(name: String, value: Boolean) { check(value) { name }; checks++; println("ok $name") }

fun main() = runBlocking {
    val base = java.nio.file.Files.createTempDirectory("aurora-safety-").toFile()
    val workspace = File(base, "EMHQ (1)").apply { mkdirs() }
    File(base, "EMHQ").apply { mkdirs(); File(this, "unrelated.bin").writeText("do not copy") }
    File(workspace, "data.txt").writeText("before")
    File(workspace, "analysis.py").writeText("print('read only')\n")
    val scripts = CopyOnWriteArrayList<String>()
    val active = AtomicInteger(); val maximum = AtomicInteger()
    val runner = object : ScriptRunner {
        override suspend fun run(context: Context, script: String, workdir: String?, timeoutSec: Int): TermuxResult {
            scripts += script
            val n = active.incrementAndGet(); maximum.updateAndGet { maxOf(it, n) }
            return try {
                delay(10)
                withContext(Dispatchers.IO) {
                    val out = File.createTempFile("out", ".txt", base)
                    val err = File.createTempFile("err", ".txt", base)
                    val pb = ProcessBuilder("bash", "-c", script).redirectOutput(out).redirectError(err)
                    pb.environment()["AURORA_CP_ROOT"] = File(base, "cp").path
                    pb.environment()["TMPDIR"] = base.path
                    val p = pb.start(); val rc = p.waitFor()
                    TermuxResult(rc, out.readText(), err.readText(), null, false).also { out.delete(); err.delete() }
                }
            } finally { active.decrementAndGet() }
        }
    }
    val s = ExecSafety(StubContext(), "same-chat", runner)
    fun opts(readOnly: Boolean) = s.opts(JSONObject().put("read_only", readOnly))
    try {
        for (cmd in listOf("grep -r before .", "du -sh .", "find . -type f", "strings data.txt", "python3 -c 'print(42)'")) {
            scripts.clear()
            val p = s.prepare(cmd, workspace.path, opts(true)); val f = s.finish(p)
            ok("no checkpoint/scans: $cmd", p.checkpointId == null && f.undoId == null && scripts.isEmpty())
        }
        val writer = s.prepare("echo after > data.txt", workspace.path, opts(true))
        ok("visible write gets Undo", writer.checkpointId != null && writer.note.contains("read_only was ignored"))
        ok("file edit saves only that file", writer.assessment.roots == listOf(File(workspace, "data.txt").path))
        File(workspace, "data.txt").writeText("after-longer")
        val done = s.finish(writer)
        ok("write sealed", done.undoId == writer.checkpointId)
        s.revert(done.undoId!!, false)
        ok("restore works", File(workspace, "data.txt").readText() == "before")
        scripts.clear()
        val later = s.prepare("python3 analysis.py", workspace.path, opts(true))
        s.finish(later)
        ok("same chat still accepts read-only analysis", later.checkpointId == null)
        ok("only a script head is read; no full-tree IO", scripts.size == 1 && scripts.single().contains("head -c") && !scripts.single().contains("MODE="))
        File(workspace, "write.sh").writeText("echo new > result.txt\n")
        val scriptWrite = s.prepare("bash write.sh", workspace.path, opts(true))
        ok("inspected script with a visible write is saved", scriptWrite.checkpointId != null)
        scripts.clear()
        val unknown = s.prepare("custom-analyzer --summary", workspace.path, opts(true))
        ok("opaque read-only claim never measures tree", unknown.checkpointId == null && scripts.isEmpty())
        ok("no false verification claim", !unknown.note.contains("verified"))
        val ordinary = s.prepare("python3 analysis.py", workspace.path, opts(false))
        ok("unmarked unknown program still has backup", ordinary.checkpointId != null)
        val risky = runCatching { s.prepare("reboot", workspace.path, opts(true)) }.exceptionOrNull()
        ok("read-only preserves risk acknowledgement", risky is ToolError && risky.message!!.contains("AUR-A110"))
        ok("read-only preserves destructive block", s.gate("rm -rf ~", workspace.path, opts(true), PermissionMode.FULL_AUTO)?.gate == Gate.BLOCK)
        val quoted = s.assess("cd \"${workspace.path}\"; python3 analysis.py", workspace.path, opts(false))
        ok("quoted path never invents EMHQ sibling", quoted.roots == listOf(workspace.path))
        maximum.set(0)
        val prepared = coroutineScope { (1..6).map { i -> async { s.prepare("touch file$i", workspace.path, opts(false)) } }.awaitAll() }
        ok("checkpoint work serialized", maximum.get() == 1 && prepared.all { it.checkpointId != null })
        prepared.forEach { s.finish(it) }
        ok("seal work serialized", maximum.get() == 1)
        println("ALL PASSED ($checks checks)")
    } finally { deleteTree(base) }
}
