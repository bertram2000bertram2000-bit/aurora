import com.aurora.agent.safety.*
import java.io.File

private var failures = 0
private lateinit var base: File
private fun sh(script: String, env: Map<String, String?> = emptyMap()): String {
    val pb = ProcessBuilder("bash", "-c", script)
    pb.environment()["AURORA_CP_ROOT"] = File(base, "cp").path
    pb.environment()["HOME"] = File(base, "home").path
    for ((k, v) in env) if (v == null) pb.environment().remove(k) else pb.environment()[k] = v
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
    ok("a heavy folder named as a root is saved", sh("tar -tf '${File(base, "cp/$hid3/r1.tar").path}'").contains("pkg/i.js"))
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

    // 7b. several script heads in one call
    val sa = File(home, "a.py").apply { writeText("print('a')\nopen('x','w')\n") }
    val sb = File(home, "b with 'quote.sh").apply { writeText("rm -rf build\n") }
    val heads = CheckpointScripts.parseHeads(sh(CheckpointScripts.readHeads(listOf(sa.path, File(home, "missing.py").path, sb.path))), 3)
    ok("heads: first script", heads[0] == "print('a')\nopen('x','w')\n", heads[0])
    ok("heads: missing file is empty", heads[1].isEmpty(), heads[1])
    ok("heads: odd file name", heads[2] == "rm -rf build\n", heads[2])

    // 8. invalid ids never reach bash
    ok("bad id rejected", runCatching { CheckpointScripts.revert("../../etc", true) }.isFailure)

    // 9. a command that only claims to read: a small folder is saved, a big one is watched, and a wrong claim is noticed
    val rw = File(home, "readonly proj").apply { mkdirs() }
    File(rw, "keep.txt").writeText("keep\n")
    File(rw, "data").mkdirs(); File(rw, "data/x.csv").writeText("1,2\n")
    val none = CheckpointScripts.Limits(smallKb = 0)       // everything counts as big
    val auto = CheckpointScripts.Mode.AUTO
    fun watch(roots: List<String>, mode: CheckpointScripts.Mode = CheckpointScripts.Mode.WATCH, lim: CheckpointScripts.Limits = none): Pair<String, CheckpointScripts.Reply> {
        val i = CheckpointScripts.newId(); Thread.sleep(3)
        return i to CheckpointScripts.parse(sh(CheckpointScripts.snapshot(i, roots, rw.path, "python3 job.py", lim, mode)))
    }

    // 9a. small folder + AUTO: a real snapshot, so a wrong claim can be undone
    val (aid, asn) = watch(listOf(rw.path), auto, CheckpointScripts.Limits())
    ok("small folder is saved in AUTO mode", asn.ok && !asn.watching && File(base, "cp/$aid/r1.tar").exists(), asn.lines.toString())
    sh("echo oops-this-is-longer > '${rw.path}/keep.txt'")
    val aseal = CheckpointScripts.parse(sh(CheckpointScripts.seal(aid)))
    ok("saved checkpoint sees the change", !aseal.unchanged && aseal.changedRoots.isNotEmpty(), aseal.lines.toString())
    ok("and restores it", CheckpointScripts.parse(sh(CheckpointScripts.revert(aid, false))).ok && File(rw, "keep.txt").readText() == "keep\n")

    // 9b. big folder + AUTO: watched, nothing copied
    val (wid, wsn) = watch(listOf(rw.path), auto)
    ok("big folder is watched in AUTO mode", wsn.watching && !wsn.ok, wsn.lines.toString())
    ok("nothing was copied", File(base, "cp/$wid").list()!!.none { it.endsWith(".tar") })
    val wq = CheckpointScripts.parse(sh(CheckpointScripts.seal(wid)))
    ok("watch: a command that changes nothing is clean", wq.unchanged && wq.touched.isEmpty() && !wq.unverified, wq.lines.toString())
    ok("watch: the checkpoint is gone afterwards", !File(base, "cp/$wid").exists())

    // 9c. every kind of change is noticed
    fun changed(name: String, mutate: String, expect: (CheckpointScripts.Reply) -> Boolean) {
        val (i, sn) = watch(listOf(rw.path))
        Thread.sleep(50) // distinguish marker and mutation even on coarse-clock host filesystems
        sh("cd '${rw.path}' && $mutate")
        val sl = CheckpointScripts.parse(sh(CheckpointScripts.seal(i)))
        ok("watch notices: $name", sn.watching && sl.touchedCount > 0 && !sl.unchanged && expect(sl), sl.lines.toString())
        sh("cd '${rw.path}' && rm -rf new.txt moved.txt renamed.txt 2>/dev/null; echo keep > keep.txt; mkdir -p data; echo '1,2' > data/x.csv; chmod 644 keep.txt; touch -d '2001-01-01' keep.txt")
    }
    changed("a new file", "echo n > new.txt") { r -> r.touched.any { it.endsWith("new.txt") } }
    changed("an edited file", "echo more >> keep.txt") { r -> r.touched.any { it.endsWith("keep.txt") } }
    changed("a deleted file", "rm data/x.csv") { r -> r.touched.any { it.endsWith("/data") } }
    changed("a renamed file", "mv keep.txt renamed.txt") { r -> r.touched.any { it.endsWith("renamed.txt") } }
    changed("a permission change", "chmod 600 keep.txt") { r -> r.touched.any { it.endsWith("keep.txt") } }
    changed("a rewrite that keeps the old time stamp", "cp -p keep.txt k2 && echo zzz > keep.txt && touch -r k2 keep.txt && rm k2") { r -> r.touched.any { it.endsWith("keep.txt") } }
    changed("a new folder", "mkdir fresh && rmdir fresh && mkdir fresh2 && rmdir fresh2 && echo a > fresh.txt") { r -> r.touched.any { it.endsWith("fresh.txt") } }

    // 9d. dependency, cache and build folders, and git's own index refresh, are not findings
    val g = File(rw, ".git").apply { mkdirs() }; File(g, "index").writeText("i0"); File(g, "refs").mkdirs()
    val (qid, _) = watch(listOf(rw.path))
    sh("cd '${rw.path}' && mkdir -p __pycache__ node_modules/p build && echo x > __pycache__/a.pyc && echo y > node_modules/p/i.js && echo z > build/o && echo i1 > .git/index && echo lock > .git/index.lock && rm .git/index.lock")
    val qs = CheckpointScripts.parse(sh(CheckpointScripts.seal(qid)))
    ok("caches, build folders and git's index refresh are not findings", qs.unchanged && qs.touched.isEmpty(), qs.lines.toString())
    val (gid, _) = watch(listOf(rw.path))
    Thread.sleep(50) // distinguish marker and mutation even on coarse-clock host filesystems
    sh("cd '${rw.path}' && echo c > .git/refs/head1")
    val gs = CheckpointScripts.parse(sh(CheckpointScripts.seal(gid)))
    ok("a real change inside .git is a finding", gs.touched.any { it.endsWith(".git/refs/head1") }, gs.lines.toString())

    // 9e. roots that do not exist yet, or that are deleted, or are single files
    val ghost = File(home, "ghost dir/new.txt")
    val (xid, xs) = watch(listOf(ghost.path, lone.path))
    sh("mkdir -p '${ghost.parent}' && echo g > '${ghost.path}'")
    val xq = CheckpointScripts.parse(sh(CheckpointScripts.seal(xid)))
    ok("a root that appears is a finding", xs.watching && xq.touched.contains(ghost.path), xq.lines.toString())
    val (yid, _) = watch(listOf(lone.path))
    sh("rm '${lone.path}'")
    val yq = CheckpointScripts.parse(sh(CheckpointScripts.seal(yid)))
    ok("a root that disappears is a finding", yq.touched.contains(lone.path), yq.lines.toString())
    lone.writeText("keep me")
    val (zid, _) = watch(listOf(lone.path))
    val zq = CheckpointScripts.parse(sh(CheckpointScripts.seal(zid)))
    ok("an untouched single file is clean", zq.unchanged, zq.lines.toString())

    // 9f. the reply of a command that changed a lot is capped, and still says how many
    val (bid, _) = watch(listOf(rw.path))
    sh("cd '${rw.path}' && for i in \$(seq 1 60); do echo \$i > many\$i.txt; done")
    val bq = CheckpointScripts.parse(sh(CheckpointScripts.seal(bid)))
    ok("many changes: capped list, true count", bq.touched.size == 20 && bq.touchedCount >= 60, "listed ${bq.touched.size}, counted ${bq.touchedCount}")
    sh("rm -f '${rw.path}'/many*.txt")

    // 9g. a watched checkpoint is not a checkpoint: it is not listed and cannot be restored
    val (lid, _) = watch(listOf(rw.path))
    ok("watched checkpoints are not listed", CheckpointScripts.parseList(sh(CheckpointScripts.list())).none { it.id == lid })
    val lr = CheckpointScripts.parse(sh(CheckpointScripts.revert(lid, true)))
    ok("a watched checkpoint cannot be reverted", lr.missing, lr.lines.toString())
    CheckpointScripts.parse(sh(CheckpointScripts.seal(lid)))

    // 9h. bad input is refused the same way in every mode
    val (_, relative) = watch(listOf("relative/path"))
    ok("watch refuses a relative path", relative.error?.contains("absolute") == true && !relative.watching, relative.lines.toString())

    // 9i. the normal mode is unchanged: FULL never watches
    val (fid, fsn) = watch(listOf(rw.path), CheckpointScripts.Mode.FULL)
    ok("FULL mode always saves", fsn.ok && !fsn.watching && File(base, "cp/$fid/r1.tar").exists(), fsn.lines.toString())

    // 10. no usable temporary folder. A shell that is not Termux's (Shizuku's, a bare environment, a CI runner) has no TMPDIR, and
    // Termux's own tmp path cannot be created there by anyone but root. The scripts must then keep their work files beside the
    // checkpoints instead of reporting every unchanged folder as changed. TMPDIR below a regular file can never be created, as root or not.
    val blocker = File(base, "not-a-folder").apply { writeText("x") }
    val noTmp = mapOf("TMPDIR" to File(blocker, "tmp").path, "PREFIX" to null)
    val nt = File(home, "no tmp proj").apply { mkdirs() }
    File(nt, "a.txt").writeText("alpha\n"); File(nt, "d").mkdirs(); File(nt, "d/b.txt").writeText("beta\n")
    val ntBefore = tree(nt)
    val nid = CheckpointScripts.newId(); Thread.sleep(3)
    val nsn = CheckpointScripts.parse(sh(CheckpointScripts.snapshot(nid, listOf(nt.path), nt.path, "python3 job.py"), noTmp))
    ok("no tmp folder: snapshot ok", nsn.ok, nsn.lines.toString())
    val nsl = CheckpointScripts.parse(sh(CheckpointScripts.seal(nid), noTmp))
    ok("no tmp folder: an unchanged folder is seen as unchanged", nsl.unchanged, nsl.lines.toString())
    ok("no tmp folder: and its checkpoint is dropped", !File(base, "cp/$nid").exists())
    val nid2 = CheckpointScripts.newId(); Thread.sleep(3)
    CheckpointScripts.parse(sh(CheckpointScripts.snapshot(nid2, listOf(nt.path), nt.path, "python3 job.py"), noTmp))
    sh("echo changed > '${nt.path}/a.txt' && rm -rf '${nt.path}/d'")
    val nsl2 = CheckpointScripts.parse(sh(CheckpointScripts.seal(nid2), noTmp))
    ok("no tmp folder: a change is seen", !nsl2.unchanged && nsl2.changedRoots.size == 1, nsl2.lines.toString())
    val nrv = CheckpointScripts.parse(sh(CheckpointScripts.revert(nid2, false), noTmp))
    ok("no tmp folder: revert is exact", nrv.ok && nrv.exact && !nrv.partial, nrv.lines.toString())
    ok("no tmp folder: the folder is back", tree(nt) == ntBefore)
    ok("no tmp folder: the work files went beside the checkpoints", File(base, "cp/.tmp").isDirectory)
    ok("no tmp folder: and none are left", File(base, "cp/.tmp").list().orEmpty().none { it.startsWith("aurora-walk.") })

    // 10b. when even that is impossible the fingerprint must not claim "same as before"
    val nid3 = CheckpointScripts.newId(); Thread.sleep(3)
    CheckpointScripts.parse(sh(CheckpointScripts.snapshot(nid3, listOf(nt.path), nt.path, "python3 job.py"), noTmp))
    deleteTree(File(base, "cp/.tmp")); File(base, "cp/.tmp").writeText("blocked")
    val bsl = CheckpointScripts.parse(sh(CheckpointScripts.seal(nid3), noTmp))
    ok("a walk that cannot start is never reported as unchanged", !bsl.unchanged && bsl.changedRoots.size == 1, bsl.lines.toString())
    ok("and the checkpoint is kept", File(base, "cp/$nid3").exists())
    File(base, "cp/.tmp").delete()

    deleteTree(base)
    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
