import com.aurora.agent.safety.CheckpointScripts
import com.aurora.agent.safety.CheckpointScripts as C
import java.io.File

/*
 * The single-pass, parallel checkpoint (snapshot -> command -> seal -> revert) on trees that exercise every corner:
 * wide folders that are archived by several tars at once, odd file names, links, permissions, empty folders, trees that
 * are narrow and deep or flat, parallelism that differs between snapshot and seal, checkpoints written by 1.12 (one
 * archive, name/ prefix), missing archive parts and unreadable files. Runs as an unprivileged user when started as root,
 * because root ignores permissions and would hide exactly the failures that matter on a phone.
 */

private var failures = 0
private lateinit var base: File
private val asNobody: List<String> =
    if (System.getProperty("user.name") == "root" && File("/usr/bin/setpriv").exists()) listOf("setpriv", "--reuid=65534", "--regid=65534", "--clear-groups") else emptyList()

private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

/** Runs [script] in bash (as nobody when started as root), with [jobs] as the governor's parallel width. */
private fun sh(script: String, jobs: Int? = null): String {
    val pb = ProcessBuilder(asNobody + listOf("bash", "-c", script))
    pb.environment()["AURORA_CP_ROOT"] = File(base, "cp").path
    pb.environment()["HOME"] = File(base, "home").path
    pb.environment()["TMPDIR"] = File(base, "tmp").path
    if (jobs != null) pb.environment()["AURORA_JOBS"] = jobs.toString() else pb.environment().remove("AURORA_JOBS")
    pb.redirectErrorStream(true)
    val p = pb.start()
    val out = p.inputStream.bufferedReader().readText()
    p.waitFor()
    return out
}

private fun snap(id: String, roots: List<String>, jobs: Int?, limits: C.Limits = C.Limits()) = C.parse(sh(C.snapshot(id, roots, roots.first(), "cmd", limits), jobs))
private fun seal(id: String, jobs: Int?) = C.parse(sh(C.seal(id), jobs))
private fun revert(id: String, jobs: Int?, force: Boolean = false) = C.parse(sh(C.revert(id, force), jobs))

/*
 * The folders the checkpoint does not save and merely carries over as they are (CheckpointScripts' HX list).
 * Carrying them over renames directories, and on some filesystems (f2fs on Android 16, for one) a rename refreshes
 * the renamed directory's own mtime — so those mtimes are not part of what a restore promises, and are excluded
 * from the signature too. Their existence and contents are checked separately where they matter.
 */
private const val HX_NAMES = "node_modules .gradle build __pycache__ .venv venv .cache .pytest_cache .mypy_cache .next .dart_tool .trash .aurora-trash"
private val HX_TERM = HX_NAMES.split(' ').joinToString(" -o ") { "-name '$it'" }

/** Everything about a folder that a restore must reproduce: names, types, modes, sizes, times, link targets and contents. */
private fun sig(root: File): String = sh(
    "cd '${root.path}' && { find . -mindepth 1 \\( -type d \\( $HX_TERM \\) ! -samefile . -prune \\) -o -mindepth 1 -printf '%p\\t%y\\t%m\\t%s\\t%T@\\t%l\\0' | LC_ALL=C sort -z | sha256sum; " +
        "find . \\( -type d \\( $HX_TERM \\) ! -samefile . -prune \\) -o -type f -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum | sha256sum; stat -c '%a' .; }",
).trim()

private fun metaLines(root: File): List<String> = sh(
    "cd '${root.path}' && find . -mindepth 1 \\( -type d \\( $HX_TERM \\) ! -samefile . -prune \\) -o -mindepth 1 -printf '%p\\t%y\\t%m\\t%s\\t%T@\\t%l\\0' | LC_ALL=C sort -z | tr '\\0' '\\n'",
).lines()

private fun whatDiffers(a: List<String>, b: List<String>): String = (a - b.toSet()).take(4).joinToString(" | ") { "now: $it" } + " ### " + (b - a.toSet()).take(4).joinToString(" | ") { "was: $it" }

private fun count(root: File): Int = sh("find '${root.path}' | wc -l").trim().toInt()

private fun parts(id: String, n: Int = 1): List<String> = File(base, "cp/$id").list()!!.filter { it.matches(Regex("r$n(\\.p[0-9]+)?\\.tar")) }.sorted()

fun main() {
    base = File(System.getProperty("java.io.tmpdir"), "aurora-wide-test-" + System.nanoTime()).apply { mkdirs() }
    for (d in listOf("cp", "home", "tmp")) File(base, d).mkdirs()
    ProcessBuilder("chmod", "-R", "a+rwx", base.path).start().waitFor()
    val home = File(base, "home")
    try {
        println("   (info) running as ${if (asNobody.isEmpty()) System.getProperty("user.name") else "nobody (unprivileged)"}")

        // ---------------------------------------------------------------------------------------------- 1. a wide, awkward tree
        val ws = File(home, "wide proj")
        val setupOut = sh(
            """
            mkdir -p '${ws.path}' && cd '${ws.path}'
            for a in 1 2 3 4 5 6; do for b in 1 2 3 4 5; do mkdir -p "m${'$'}a/pkg${'$'}b/sub"; for f in $(seq 1 14); do printf 'file %s %s %s\n' "${'$'}a" "${'$'}b" "${'$'}f" > "m${'$'}a/pkg${'$'}b/F${'$'}f.kt"; printf 'deep %s\n' "${'$'}f" > "m${'$'}a/pkg${'$'}b/sub/D${'$'}f.txt"; done; done; done
            printf 'newline in name\n' > "$(printf 'new\nline.txt')"
            printf 'tab\n' > "$(printf 'tab\there.txt')"
            printf 'q\n' > "it's.txt"; printf 'dq\n' > 'say "hi".txt'; printf 'dash\n' > ./-dash.txt; printf 'u\n' > 'ünï cödé.txt'; printf 'sp\n' > 'with space.txt'; printf 'pct\n' > '%s%d.txt'; printf 'bs\n' > 'back\slash.txt'
            printf '#!/bin/sh\necho build\n' > build.sh; cp build.sh build; chmod 755 build            # a FILE named like a heavy folder
            printf 'v\n' > venv
            mkdir -p empty emptier/inner; ln -s F1.kt m1/pkg1/link-file; ln -s m1 link-dir; ln -s /nonexistent dangling; ln -s "$(printf 'tar\nget')" newline-link
            mkdir -p locked/inner && printf 'ro\n' > locked/ro.txt && printf 'ro2\n' > locked/inner/ro2.txt && chmod 444 locked/ro.txt && chmod 555 locked/inner locked
            mkdir -p .gradle/out node_modules/x; printf 'o\n' > .gradle/out/o.class; printf 'n\n' > node_modules/x/i.js
            if ln m2/pkg2/F3.kt m2/pkg2/hardlink.kt 2>/dev/null; then echo HARDLINK_CREATED; else echo "HARDLINK_REFUSED (link(2) denied here)"; fi
            touch -d '2001-02-03 04:05:06.789' m1/pkg1/F1.kt emptier emptier/inner m3
            true
            """.trimIndent(),
        )
        val files = count(ws)
        if (files < 10) println(setupOut)
        // Hard links are refused (EACCES) on some hardened filesystems (Android 16 app data, for one): the fixture
        // cannot exist there, so its check is skipped instead of failing a product that never creates hard links itself.
        val hardlinkFixture = setupOut.contains("HARDLINK_CREATED")
        println("   (info) tree: $files entries")
        ok("the test tree is wide", files > 900, files.toString())
        val before = sig(ws)
        val beforeMeta = metaLines(ws)

        val id = C.newId()
        val s = snap(id, listOf(ws.path), jobs = 4)
        ok("snapshot of a wide folder succeeds", s.ok && s.snapshotRoots == 1, s.lines.toString())
        val pieces = parts(id)
        ok("it was archived in several parts, the folders last (r1.tar)", pieces.size >= 3 && "r1.tar" in pieces && pieces.any { it.startsWith("r1.p") }, pieces.toString())
        ok("the layout marker lists the number of parts", File(base, "cp/$id/dl1").readText().trim().toIntOrNull() == pieces.count { it.startsWith("r1.p") }, File(base, "cp/$id/dl1").readText())
        ok("no work files are left behind", File(base, "cp/$id").list()!!.none { it.startsWith("walk") || it.endsWith(".err") }, File(base, "cp/$id").list()!!.toList().toString())
        ok("the walk's temporary folders are gone", File(base, "tmp").list()!!.none { it.startsWith("aurora-walk") }, File(base, "tmp").list()!!.toList().toString())
        ok("the fingerprint is the new, NUL-separated version", File(base, "cp/$id/fp-version").readText().trim() == "3")
        ok("heavy folders are not in the archives", sh("for f in '${base.path}/cp/$id'/r1*.tar; do tar -tf \"\$f\"; done").let { l -> !l.contains("node_modules") && !l.contains(".gradle") })
        ok("a FILE named build is in the archives (only folders are heavy)", sh("for f in '${base.path}/cp/$id'/r1*.tar; do tar -tf \"\$f\"; done").lines().contains("./build"))

        // The command: changes, deletions, additions and a folder turned into a file.
        sh(
            """
            cd '${ws.path}' && chmod -R u+w locked
            echo changed > m1/pkg1/F1.kt; rm -rf m2 m3/pkg2; echo new > brand-new.txt; mkdir fresh && echo f > fresh/x
            rm link-dir dangling; chmod 600 build.sh; rm -rf empty; rm -rf emptier/inner && printf 'now a file\n' > emptier/inner
            echo grown >> venv; rm 'with space.txt'; printf 'z\n' > node_modules/x/new.js
            """.trimIndent(),
        )
        val sl = seal(id, jobs = 1)   // a different width than the snapshot: the fingerprint must not depend on it
        ok("seal (1 job) sees the change", !sl.unchanged && sl.changedRoots.isNotEmpty(), sl.lines.toString())
        val rv = revert(id, jobs = 2)
        ok("revert succeeds and is exact", rv.ok && rv.exact && !rv.partial, rv.lines.toString())
        ok("every name, type, mode, size, time, link and content is back", sig(ws) == before, whatDiffers(metaLines(ws), beforeMeta))
        ok("the read-only folders came back read-only and complete", sh("cd '${ws.path}/locked' && stat -c %a . inner && cat ro.txt inner/ro2.txt").lines().take(2) == listOf("555", "555"))
        ok("the heavy folders were left as the command made them", File(ws, "node_modules/x/new.js").exists() && File(ws, ".gradle/out/o.class").exists())
        if (hardlinkFixture) {
            ok("the hard link came back as a file with the same content", File(ws, "m2/pkg2/hardlink.kt").readText() == File(ws, "m2/pkg2/F3.kt").readText())
        } else {
            ok("the hard link came back as a file with the same content (skipped: this filesystem refuses hard links)", true)
        }
        ok("a second revert is a no-op", revert(id, 2).already)
        sh("chmod -R u+w '${ws.path}/locked'")

        // ---------------------------------------------------------------------------------------------- 2. fingerprints do not depend on the parallel width
        val id2 = C.newId()
        snap(id2, listOf(ws.path), jobs = 8)
        val widths = listOf(1, 2, 3, 5, 8, null)
        ok("an unchanged tree seals as unchanged whatever the width (${widths.joinToString { it?.toString() ?: "default" }})", widths.all { w ->
            val i = C.newId(); Thread.sleep(2)
            snap(i, listOf(ws.path), jobs = 8)
            seal(i, w).unchanged
        })
        sh("echo x >> '${ws.path}/m4/pkg3/sub/D7.txt'")
        ok("and a one-byte change deep inside is seen at every width", widths.all { w ->
            val i = C.newId(); Thread.sleep(2)
            val before2 = snap(i, listOf(ws.path), jobs = 8)
            sh("echo y >> '${ws.path}/m4/pkg3/sub/D7.txt'")
            val r = !seal(i, w).unchanged
            r && before2.ok
        })

        // ---------------------------------------------------------------------------------------------- 3. shapes of trees
        fun roundTrip(name: String, root: File, make: String, mutate: String, jobs: Int = 4) {
            sh(make)
            val sg = sig(root)
            val i = C.newId(); Thread.sleep(2)
            val sn = snap(i, listOf(root.path), jobs)
            sh(mutate)
            val sl2 = seal(i, jobs)
            val rr = revert(i, jobs)
            ok("round trip: $name", sn.ok && !sl2.unchanged && rr.ok && rr.exact && sig(root) == sg, "${sn.lines} ${sl2.lines} ${rr.lines}")
        }
        val deep = File(home, "deep chain")
        roundTrip("narrow and deep (14 levels, one file each)", deep, "mkdir -p '${deep.path}' && cd '${deep.path}' && p=.; for i in \$(seq 1 14); do p=\$p/d\$i; mkdir -p \$p; echo \$i > \$p/f.txt; done", "rm -rf '${deep.path}/d1/d2/d3' && echo x > '${deep.path}/d1/new'")
        val flat = File(home, "flat dir")
        roundTrip("one flat folder of 1,500 files", flat, "mkdir -p '${flat.path}' && cd '${flat.path}' && for i in \$(seq 1 1500); do echo \$i > f\$i.txt; done", "rm '${flat.path}'/f1?.txt && echo n > '${flat.path}/n.txt'")
        val empty = File(home, "empty root")
        roundTrip("an empty folder", empty, "mkdir -p '${empty.path}'", "echo x > '${empty.path}/x'")
        val onlyHeavy = File(home, "only heavy")
        roundTrip("a folder holding nothing but heavy folders", onlyHeavy, "mkdir -p '${onlyHeavy.path}/node_modules/a' '${onlyHeavy.path}/build' && echo a > '${onlyHeavy.path}/node_modules/a/i'", "mkdir '${onlyHeavy.path}/src' && echo s > '${onlyHeavy.path}/src/s.txt'")
        ok("and its heavy folders survived the round trip", File(onlyHeavy, "build").isDirectory && File(onlyHeavy, "node_modules/a/i").isFile)
        val manyDirs = File(home, "many dirs")
        roundTrip("700 folders with one file each", manyDirs, "mkdir -p '${manyDirs.path}' && cd '${manyDirs.path}' && for i in \$(seq 1 700); do mkdir d\$i && echo \$i > d\$i/f; done", "rm -rf '${manyDirs.path}'/d7?? && echo n > '${manyDirs.path}/d1/g'")
        for (j in listOf(1, 8)) roundTrip("the wide tree again at $j job(s)", ws, "chmod -R u+w '${ws.path}/locked'", "rm -rf '${ws.path}/m5' && echo x > '${ws.path}/x.txt'", jobs = j)
        sh("chmod -R u+w '${ws.path}/locked'")

        // ---------------------------------------------------------------------------------------------- 4. a small folder and a mix of roots in one checkpoint
        val small = File(home, "small proj")
        sh("mkdir -p '${small.path}/sub' && echo a > '${small.path}/a.txt' && echo b > '${small.path}/sub/b.txt'")
        val lone = File(home, "lone.txt"); sh("echo lone > '${lone.path}'")
        val ghost = File(home, "ghost dir/new.txt")
        val smallSig = sig(small)
        val id4 = C.newId()
        val s4 = snap(id4, listOf(small.path, lone.path, ghost.path), jobs = 4)
        val marks = File(base, "cp/$id4").list()!!.filter { it.startsWith("dl") }
        ok("a small folder is one archive (the folders and files together)", s4.ok && s4.snapshotRoots == 3 && marks.size == 1 && File(base, "cp/$id4/${marks[0]}").readText().trim() == "0" && File(base, "cp/$id4").list()!!.none { it.contains(".p") }, s4.lines.toString() + File(base, "cp/$id4").list()!!.toList())
        sh("echo x > '${small.path}/a.txt'; rm -rf '${small.path}/sub'; echo gone > '${lone.path}'; mkdir -p '${ghost.parent}' && echo g > '${ghost.path}'")
        val r4 = revert(id4, 4, force = true)
        ok("folder, file and a root that did not exist all come back", r4.ok && r4.exact && sig(small) == smallSig && lone.readText() == "lone\n" && !ghost.exists(), r4.lines.toString())

        // ---------------------------------------------------------------------------------------------- 5. checkpoints written by 1.12 still restore
        val old = File(home, "old style")
        sh("mkdir -p '${old.path}/sub' && echo one > '${old.path}/a.txt' && echo two > '${old.path}/sub/b.txt' && mkdir -p '${old.path}/node_modules' && echo n > '${old.path}/node_modules/i'")
        val oldSig = sig(old)
        val oid = C.newId()
        val ocp = File(base, "cp/$oid").apply { mkdirs() }
        ProcessBuilder("chmod", "-R", "a+rwx", ocp.path).start().waitFor()
        val hx = "node_modules .gradle build __pycache__ .venv venv .cache .pytest_cache .mypy_cache .next .dart_tool .trash .aurora-trash"
        val legacyFp = "cd '${old.path}' && find . \\( -type d \\( ${hx.split(' ').joinToString(" -o ") { "-name '$it'" }} \\) ! -samefile . -prune \\) -o \\( -type d -printf '%P\\td\\n' \\) -o \\( -printf '%P\\t%y\\t%s\\t%T@\\t%l\\t%m\\n' \\) 2>/dev/null | LC_ALL=C sort | sha256sum | cut -d' ' -f1"
        val legacyHash = sh(legacyFp).trim()
        sh("cd '${old.parent}' && tar --format=pax -C '${old.parent}' -cpf '${ocp.path}/r1.tar' ${hx.split(' ').joinToString(" ") { "--exclude='*/$it'" }} -- '${old.name}'")
        File(ocp, "meta").writeText("present\t${old.path}\n")
        File(ocp, "before").writeText("fp\t${old.path}\t$legacyHash\n")
        File(ocp, "fp-version").writeText("2\n")
        File(ocp, "info").writeText("time\t1\ncwd\t${old.path}\ncmd\told\n")
        ProcessBuilder("chmod", "-R", "a+rwx", ocp.path).start().waitFor()
        sh("rm -rf '${old.path}/sub' && echo three > '${old.path}/a.txt' && echo n2 > '${old.path}/node_modules/i2'")
        val ro = revert(oid, 4, force = true)
        ok("a one-archive checkpoint from 1.12 restores exactly", ro.ok && ro.exact && File(old, "a.txt").readText() == "one\n" && File(old, "sub/b.txt").readText() == "two\n", ro.lines.toString())
        ok("and left the heavy folder alone", File(old, "node_modules/i2").exists())
        ok("the seal of a version-2 checkpoint still uses its own fingerprint", run {
            val sid = C.newId()
            val d = File(base, "cp/$sid").apply { mkdirs() }
            File(d, "before").writeText("fp\t${old.path}\t${sh(legacyFp.replace(old.path, old.path)).trim()}\n")
            File(d, "fp-version").writeText("2\n")
            seal(sid, 4).unchanged
        })

        // ---------------------------------------------------------------------------------------------- 6. failures are loud and clean up after themselves
        val id6 = C.newId()
        sh("mkdir -p '${ws.path}' && chmod -R u+w '${ws.path}/locked'")
        val s6 = snap(id6, listOf(ws.path), jobs = 4)
        sh("echo changed > '${ws.path}/m1/pkg1/F2.kt'; echo x > '${ws.path}/m1/pkg1/new'")
        File(base, "cp/$id6/r1.p2.tar").delete()
        val r6 = revert(id6, 4, force = true)
        ok("a missing archive part is reported, not silently skipped", s6.ok && r6.error?.contains("could not restore") == true && !r6.ok, r6.lines.toString())
        ok("and the folder is put back as the command left it", File(ws, "m1/pkg1/F2.kt").readText() == "changed\n" && File(ws, "m1/pkg1/new").exists(), r6.lines.toString())

        sh("chmod 000 '${ws.path}/m1/pkg1/F4.kt'")
        val id7 = C.newId()
        val s7 = snap(id7, listOf(ws.path), jobs = 4)
        ok("a file that cannot be read fails the snapshot (nothing is promised that cannot be undone)", !s7.ok && s7.error?.contains("incomplete snapshot") == true || asNobody.isEmpty(), s7.lines.toString())
        ok("and leaves no checkpoint behind", asNobody.isEmpty() || !File(base, "cp/$id7").exists())
        sh("chmod 644 '${ws.path}/m1/pkg1/F4.kt'; chmod 000 '${ws.path}/m2/pkg3/sub' 2>/dev/null")
        val id8 = C.newId()
        val s8 = snap(id8, listOf(ws.path), jobs = 4)
        ok("a folder that cannot be listed fails the snapshot", asNobody.isEmpty() || (!s8.ok && s8.error?.contains("could not measure") == true), s8.lines.toString())
        ok("and leaves nothing behind", asNobody.isEmpty() || !File(base, "cp/$id8").exists())
        sh("chmod 755 '${ws.path}/m2/pkg3/sub' 2>/dev/null; true")

        val id9 = C.newId()
        val s9 = snap(id9, listOf(ws.path), jobs = 4, limits = C.Limits(maxTotalKb = 1))
        ok("the size limit still refuses a big folder", s9.tooBig != null && !s9.ok && !File(base, "cp/$id9").exists(), s9.lines.toString())
    } finally {
        ProcessBuilder("chmod", "-R", "a+rwx", base.path).redirectErrorStream(true).start().waitFor()
        deleteTree(base)
    }
    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    if (failures != 0) System.exit(1)
}
