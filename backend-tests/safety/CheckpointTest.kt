import com.aurora.agent.safety.*
import java.io.File

private var failures = 0
private lateinit var base: File
private fun sh(script: String): String {
    val pb = ProcessBuilder("bash", "-c", script)
    pb.environment()["AURORA_CP_ROOT"] = File(base, "cp").path
    pb.environment()["HOME"] = File(base, "home").path
    pb.redirectErrorStream(true)
    val p = pb.start()
    val out = p.inputStream.bufferedReader().readText()
    p.waitFor()
    return out
}
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}
private fun tree(f: File): String = sh("cd '${f.parent}' && find '${f.name}' -printf '%p %y %s %l\\n' 2>/dev/null | LC_ALL=C sort; (find '${f.name}' -type f -exec sha256sum {} + 2>/dev/null | LC_ALL=C sort)")

fun main() {
    base = File(System.getProperty("java.io.tmpdir"), "aurora-cp-test-" + System.nanoTime()).apply { mkdirs() }
    val home = File(base, "home").apply { mkdirs() }
    val ws = File(home, "proj with space").apply { mkdirs() }
    File(ws, "a.txt").writeText("alpha\n")
    File(ws, "sub").mkdirs()
    File(ws, "sub/b.bin").writeBytes(ByteArray(5000) { it.toByte() })
    sh("ln -s a.txt '${ws.path}/link'")
    val lone = File(home, "single.txt").apply { writeText("keep me") }
    val missing = File(home, "new dir/created.txt")
    val before = tree(ws)

    // 1. a command that changes, deletes and creates things
    val id = CheckpointScripts.newId()
    ok("id valid", CheckpointScripts.validId(id))
    val snap = CheckpointScripts.parse(sh(CheckpointScripts.snapshot(id, listOf(ws.path, lone.path, missing.path), ws.path, "python3 job.py")))
    ok("snapshot ok", snap.ok && snap.snapshotRoots == 3, snap.lines.toString())
    sh("cd '${ws.path}' && echo changed > a.txt && rm -rf sub && echo new > fresh.txt && rm link && mkdir -p '${missing.parent}' && echo hi > '${missing.path}' && echo gone > '${lone.path}'")
    val sealed = CheckpointScripts.parse(sh(CheckpointScripts.seal(id)))
    ok("seal sees change", !sealed.unchanged && sealed.changedRoots.size == 3, sealed.lines.toString())
    val rev = CheckpointScripts.parse(sh(CheckpointScripts.revert(id, false)))
    ok("revert ok", rev.ok && rev.exact && !rev.partial, rev.lines.toString())
    ok("workspace identical after revert", tree(ws) == before)
    ok("single file restored", lone.readText() == "keep me")
    ok("created file removed", !missing.exists())
    ok("replaced content kept", rev.kept.isNotEmpty() && rev.kept.all { File(it).exists() }, rev.kept.toString())
    val again = CheckpointScripts.parse(sh(CheckpointScripts.revert(id, false)))
    ok("second revert is a no-op", again.already)

    // 2. unchanged command drops its checkpoint
    val id2 = CheckpointScripts.newId()
    CheckpointScripts.parse(sh(CheckpointScripts.snapshot(id2, listOf(ws.path), ws.path, "ls")))
    val s2 = CheckpointScripts.parse(sh(CheckpointScripts.seal(id2)))
    ok("unchanged detected", s2.unchanged)
    ok("unchanged checkpoint removed", !File(base, "cp/$id2").exists())

    // 3. refuses to overwrite a later change, unless forced
    val id3 = CheckpointScripts.newId()
    CheckpointScripts.parse(sh(CheckpointScripts.snapshot(id3, listOf(ws.path), ws.path, "echo")))
    sh("echo one > '${ws.path}/a.txt'")
    CheckpointScripts.parse(sh(CheckpointScripts.seal(id3)))
    sh("echo two-later-edit > '${ws.path}/a.txt'")
    val r3 = CheckpointScripts.parse(sh(CheckpointScripts.revert(id3, false)))
    ok("later change refused", r3.later.isNotEmpty() && !r3.ok, r3.lines.toString())
    ok("file untouched by refused revert", File(ws, "a.txt").readText() == "two-later-edit\n")
    val r3f = CheckpointScripts.parse(sh(CheckpointScripts.revert(id3, true)))
    ok("forced revert works", r3f.ok && File(ws, "a.txt").readText() == "alpha\n", r3f.lines.toString())

    // 4. size limit is refused, not skipped
    val id4 = CheckpointScripts.newId()
    val big = CheckpointScripts.parse(sh(CheckpointScripts.snapshot(id4, listOf(ws.path), ws.path, "x", CheckpointScripts.Limits(maxTotalKb = 1))))
    ok("too big refused", big.tooBig != null && !big.ok, big.lines.toString())
    ok("too big leaves nothing behind", !File(base, "cp/$id4").exists())

    // 4b. dependency/cache/build folders are neither saved nor restored: a revert leaves them as they are
    val proj = File(home, "node proj").apply { mkdirs() }
    File(proj, "main.py").writeText("v1\n")
    File(proj, "node_modules/pkg").mkdirs(); File(proj, "node_modules/pkg/i.js").writeText("dep1")
    File(proj, "sub/__pycache__").mkdirs(); File(proj, "sub/__pycache__/x.pyc").writeText("pyc1")
    val hid1 = CheckpointScripts.newId()
    val hs1 = CheckpointScripts.parse(sh(CheckpointScripts.snapshot(hid1, listOf(proj.path), proj.path, "npm install")))
    ok("snapshot with heavy folders ok", hs1.ok, hs1.lines.toString())
    val tarList = sh("tar -tf '${File(base, "cp/$hid1/r1.tar").path}'")
    ok("heavy folders not in the archive", !tarList.contains("node_modules") && !tarList.contains("__pycache__") && tarList.contains("main.py"), tarList)
    sh("cd '${proj.path}' && echo v2 > main.py && echo more > added.txt && echo dep2 > node_modules/pkg/i.js && echo new > node_modules/new.js && rm -rf sub/__pycache__ && mkdir sub/build && echo b > sub/build/o")
    val hq1 = CheckpointScripts.parse(sh(CheckpointScripts.seal(hid1)))
    ok("seal sees real change", !hq1.unchanged, hq1.lines.toString())
    val hr1 = CheckpointScripts.parse(sh(CheckpointScripts.revert(hid1, false)))
    ok("revert with heavy folders ok", hr1.ok && hr1.exact, hr1.lines.toString())
    ok("source restored", File(proj, "main.py").readText() == "v1\n" && !File(proj, "added.txt").exists())
    ok("node_modules left as it is", File(proj, "node_modules/pkg/i.js").readText().trim() == "dep2" && File(proj, "node_modules/new.js").exists())
    ok("created build folder carried over", File(proj, "sub/build/o").exists())
    // only-heavy changes: nothing to undo
    val hid2 = CheckpointScripts.newId()
    CheckpointScripts.parse(sh(CheckpointScripts.snapshot(hid2, listOf(proj.path), proj.path, "pip install")))
    sh("echo z > '${proj.path}/node_modules/z.js'; mkdir -p '${proj.path}/.venv'; echo q > '${proj.path}/.venv/q'")
    val hq2 = CheckpointScripts.parse(sh(CheckpointScripts.seal(hid2)))
    ok("changes only inside heavy folders count as unchanged", hq2.unchanged, hq2.lines.toString())
    // a root that IS a heavy folder is saved in full
    val nm = File(proj, "node_modules")
    val hid3 = CheckpointScripts.newId()
    CheckpointScripts.parse(sh(CheckpointScripts.snapshot(hid3, listOf(nm.path), proj.path, "rm -rf node_modules")))
    ok("a heavy folder named as a root is saved", sh("tar -tf '${File(base, "cp/$hid3/r1.tar").path}'").contains("node_modules/pkg/i.js"))
    sh("rm -rf '${nm.path}'")
    CheckpointScripts.parse(sh(CheckpointScripts.seal(hid3)))
    val hr3 = CheckpointScripts.parse(sh(CheckpointScripts.revert(hid3, false)))
    ok("deleted node_modules restored when named", hr3.ok && File(nm, "pkg/i.js").readText().trim() == "dep2", hr3.lines.toString())

    // 5. broad roots are never replaced
    val id5 = CheckpointScripts.newId()
    CheckpointScripts.parse(sh(CheckpointScripts.snapshot(id5, listOf(File(home, "x.txt").path), home.path, "x")))
    File(base, "cp/$id5/meta").writeText("present\t${home.path}\n")
    val r5 = CheckpointScripts.parse(sh(CheckpointScripts.revert(id5, true)))
    ok("home folder never replaced", r5.error?.contains("refusing") == true || r5.lines.any { it.contains("refusing") }, r5.lines.toString())

    // 6. odd names and quotes
    val odd = File(home, "it's \"odd\" name.txt").apply { writeText("odd") }
    val id6 = CheckpointScripts.newId()
    val s6 = CheckpointScripts.parse(sh(CheckpointScripts.snapshot(id6, listOf(odd.path), home.path, "cmd with 'quotes' and \$(subst) `ticks`")))
    ok("odd names snapshot", s6.ok, s6.lines.toString())
    odd.writeText("changed")
    CheckpointScripts.parse(sh(CheckpointScripts.seal(id6)))
    val r6 = CheckpointScripts.parse(sh(CheckpointScripts.revert(id6, false)))
    ok("odd names revert", r6.ok && odd.readText() == "odd", r6.lines.toString())

    // 7. listing and pruning
    val l = CheckpointScripts.parseList(sh(CheckpointScripts.list()))
    ok("list shows checkpoints", l.any { it.id == id } && l.first { it.id == id }.state == "reverted", l.toString())
    repeat(5) {
        val i = CheckpointScripts.newId(); Thread.sleep(3)
        CheckpointScripts.parse(sh(CheckpointScripts.snapshot(i, listOf(lone.path), home.path, "p$it", CheckpointScripts.Limits(keep = 3))))
    }
    val kept = File(base, "cp").list()!!.count { it.startsWith("cp-") }
    ok("pruned to the newest 3", kept == 3, "kept=$kept")

    // 8. invalid ids never reach bash
    ok("bad id rejected", runCatching { CheckpointScripts.revert("../../etc", true) }.isFailure)

    base.deleteRecursively()
    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
