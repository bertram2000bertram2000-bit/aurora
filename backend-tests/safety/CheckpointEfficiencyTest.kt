import com.aurora.agent.safety.CheckpointScripts as C
import java.io.File

fun main() {
    val base = java.nio.file.Files.createTempDirectory("aurora-efficiency-").toFile()
    val workspace = File(base, "EMHQ (1)").apply { mkdirs() }
    val cp = File(base, "checkpoints")
    fun shell(script: String): String {
        val out = File(base, "stdout"); val err = File(base, "stderr")
        val pb = ProcessBuilder("bash", "-c", script).redirectOutput(out).redirectError(err)
        pb.environment()["AURORA_CP_ROOT"] = cp.path
        pb.environment()["TMPDIR"] = base.path
        val p = pb.start(); p.waitFor()
        return out.readText()
    }
    try {
        repeat(1000) { File(workspace, "tiny$it").writeText("x") }
        val trash = File(workspace, ".trash").apply { mkdirs() }
        File(trash, "keep").writeBytes(ByteArray(2_000_000))
        val id = C.newId()
        val saved = C.parse(shell(C.snapshot(id, listOf(workspace.path, File(workspace, "tiny0").path), workspace.path, "change", C.Limits(maxTotalKb = 256))))
        check(saved.ok && saved.snapshotRoots == 1) { "Used block size, counted trash, or duplicated roots: ${saved.lines}" }
        val old = File(workspace, "tiny0").lastModified()
        Thread.sleep(50)
        File(workspace, "tiny0").writeText("y")
        // Same length; use a sub-second change so whole-second fingerprints cannot detect it.
        java.nio.file.Files.setLastModifiedTime(File(workspace, "tiny0").toPath(), java.nio.file.attribute.FileTime.fromMillis(old + if (old % 1000 < 900) 50 else -50))
        check(C.parse(shell(C.seal(id))).changedRoots.isNotEmpty()) { "Same-size edit lost" }
        check(C.parse(shell(C.revert(id, false))).ok)
        check(File(workspace, "tiny0").readText() == "x")
        check(File(trash, "keep").length() == 2_000_000L) { "Trash was lost on restore" }
        val link = File(base, "link")
        val target = File(base, "target").apply { writeText("keep") }
        java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath())
        check(C.parse(shell(C.snapshot(C.newId(), listOf(link.path), base.path, "write link"))).error != null)
        check(C.parse(shell(C.snapshot(C.newId(), listOf(link.path, target.path), base.path, "write link"))).ok)
        println("ALL PASSED (apparent bytes, root deduplication, trash, same-size edit, restore)")
    } finally { deleteTree(base) }
}
