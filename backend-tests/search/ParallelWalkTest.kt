import com.aurora.agent.service.DeviceState
import com.aurora.agent.service.Governor
import com.aurora.agent.service.PerfMode
import com.aurora.agent.tools.DirectFiles
import com.aurora.agent.tools.WorkspaceFs
import java.io.File
import java.nio.file.Files
import java.util.Random

/*
 * The parallel directory walk (FastSearch.kt, DirectFiles.walk + Lister): it has to return exactly what the plain
 * one-directory-at-a-time walk returns, in the same order, for any limit, around symlinks and skipped folders, and it
 * has to be faster when the storage is slow (emulated here by a per-entry delay; the real phone is not available).
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}
private fun ms(block: () -> Unit): Long { val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1_000_000 }

private fun serialPlan() = Governor.install({ DeviceState(cores = 1, screenOn = true) }, { PerfMode.AUTO })
private fun parallelPlan() = Governor.install({ DeviceState(cores = 8, screenOn = false) }, { PerfMode.MAX })

/** What the walk must return, worked out separately from the code under test. */
private fun expected(dir: File, prefix: String, out: MutableList<String>) {
    val kids = (dir.listFiles() ?: return).filter { !Files.isSymbolicLink(it.toPath()) }
    val order = compareBy<File>({ it.name.lowercase() }, { it.name })
    for (d in kids.filter { it.isDirectory }.sortedWith(order)) if (d.name !in WorkspaceFs.SKIP_DIRS) expected(d, prefix + d.name + "/", out)
    for (f in kids.filter { !it.isDirectory }.sortedWith(order)) out += prefix + f.name
}

private fun build(root: File, rnd: Random, dirs: Int, filesPer: Int) {
    val made = ArrayList<File>().apply { add(root) }
    repeat(dirs) { i ->
        val parent = made[rnd.nextInt(made.size)]
        val name = listOf("src", "Docs", "lib", "assets", "Tests", "util", "Zeta", "alpha", "build", ".git", "node_modules", "x$i")[rnd.nextInt(12)] + (if (rnd.nextBoolean()) "_$i" else "")
        val d = File(parent, name)
        if (d.mkdirs() || d.isDirectory) made += d
    }
    for (d in made) repeat(rnd.nextInt(filesPer + 1)) { f ->
        File(d, listOf("Main", "readme", "Zed", "a", "B", "data")[rnd.nextInt(6)] + f + listOf(".kt", ".txt", ".MD", "")[rnd.nextInt(4)]).writeText("x$f")
    }
}

fun main() {
    val root = File(System.getProperty("java.io.tmpdir"), "aurora-pwalk-" + System.nanoTime()).apply { mkdirs() }
    val outside = Files.createTempDirectory("aurora-pwalk-outside-").toFile()
    try {
        File(outside, "secret.txt").writeText("outside")
        build(root, Random(42), dirs = 320, filesPer = 8)
        // Things a walk must not follow, skip, or choke on.
        File(root, "empty").mkdirs()
        File(root, "deep/a/b/c/d").mkdirs(); File(root, "deep/a/b/c/d/leaf.txt").writeText("l")
        File(root, ".git/objects").mkdirs(); File(root, ".git/objects/pack.bin").writeText("g")
        File(root, "node_modules/pkg").mkdirs(); File(root, "node_modules/pkg/index.js").writeText("n")
        Files.createSymbolicLink(File(root, "link-out").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "deep/loop").toPath(), root.toPath())
        Files.createSymbolicLink(File(root, "link-file").toPath(), File(outside, "secret.txt").toPath())
        Files.createSymbolicLink(File(root, "dangling").toPath(), File(outside, "nope").toPath())

        val want = ArrayList<String>().also { expected(root, "", it) }
        println("   (info) tree: ${want.size} files")
        ok("the tree has files in many folders", want.size > 300 && want.any { it.count { c -> c == '/' } >= 4 })

        serialPlan()
        val serial = DirectFiles.walk(root, Int.MAX_VALUE).map { it.path }
        ok("the one-at-a-time walk matches the independent listing", serial == want, "serial=${serial.size} want=${want.size}")
        parallelPlan()
        val par = DirectFiles.walk(root, Int.MAX_VALUE).map { it.path }
        ok("the parallel walk returns exactly the same files in the same order", par == want, "par=${par.size} want=${want.size}")
        ok("nothing from a symlinked folder, file, loop or from skipped folders", par.none { it.startsWith("link-out") || it.startsWith("link-file") || it.startsWith("dangling") || "/loop" in it || it.startsWith(".git/") || it.startsWith("node_modules/") || "/.git/" in it })
        ok("the symlink targets were not touched", File(outside, "secret.txt").readText() == "outside")

        // The same for every limit, including 0 and beyond the end.
        val bad = ArrayList<Int>()
        for (limit in (0..12) + listOf(want.size / 2, want.size - 1, want.size, want.size + 10)) {
            val got = DirectFiles.walk(root, limit).map { it.path }
            if (got != want.take(limit)) bad += limit
        }
        ok("every limit returns the same prefix as the full walk", bad.isEmpty(), bad.toString())

        // File details come with the walk.
        run {
            val f = DirectFiles.walk(root, Int.MAX_VALUE).first { it.path == "deep/a/b/c/d/leaf.txt" }
            ok("size, date and a readable stream come with each file", f.size == 1L && f.modified > 0 && f.open().use { it.readBytes().decodeToString() } == "l" && f.key.startsWith("file:"))
        }

        // Many walks in a row, from several threads, give the same answer every time.
        run {
            val fails = java.util.concurrent.atomic.AtomicInteger()
            val ts = (1..4).map { Thread { repeat(5) { if (DirectFiles.walk(root, Int.MAX_VALUE).map { it.path } != want) fails.incrementAndGet() } } }
            ts.forEach { it.start() }; ts.forEach { it.join() }
            ok("20 overlapping parallel walks all agree", fails.get() == 0, fails.get().toString())
        }

        // Storage that is slow per entry: where the time goes on shared storage. This is an EMULATION, not a measurement of a phone.
        run {
            val slow = File(root.parentFile, "aurora-pwalk-slow-" + System.nanoTime()).apply { mkdirs() }
            try {
                for (d in 0 until 80) { val dir = File(slow, "d$d").apply { mkdirs() }; for (f in 0 until 30) File(dir, "f$f.txt").writeText("x") }
                DirectFiles.statDelayNanos = 300_000L
                serialPlan()
                var a = emptyList<String>(); var b = emptyList<String>()
                val tSerial = ms { a = DirectFiles.walk(slow, Int.MAX_VALUE).map { it.path } }
                parallelPlan()
                val tPar = ms { b = DirectFiles.walk(slow, Int.MAX_VALUE).map { it.path } }
                val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
                println("   (info, emulated 0.3 ms per entry, ${a.size} files, $cores walk threads) serial $tSerial ms, parallel $tPar ms, ${"%.1f".format(tSerial.toDouble() / maxOf(1, tPar))}x")
                ok("the emulated-slow walk gives the same files", a == b && a.size == 80 * 30)
                ok("and finishes faster than the serial one", tPar * 10 < tSerial * (if (cores >= 4) 5 else 7), "serial $tSerial, parallel $tPar")
            } finally {
                DirectFiles.statDelayNanos = 0L
                deleteTree(slow)
            }
        }

        // Stop: an interrupted parallel walk ends at once and leaves no listing running.
        run {
            val slow = File(root.parentFile, "aurora-pwalk-stop-" + System.nanoTime()).apply { mkdirs() }
            try {
                for (d in 0 until 100) { val dir = File(slow, "d$d").apply { mkdirs() }; for (f in 0 until 40) File(dir, "f$f.txt").writeText("x") }
                DirectFiles.statDelayNanos = 400_000L
                parallelPlan()
                var interrupted = false
                var ended = 0L
                val t = Thread {
                    try { DirectFiles.walk(slow, Int.MAX_VALUE) } catch (e: InterruptedException) { interrupted = true }
                    ended = System.nanoTime()
                }
                t.start()
                Thread.sleep(120)
                val at = System.nanoTime()
                t.interrupt()
                t.join(5_000)
                ok("an interrupted parallel walk throws InterruptedException", interrupted)
                ok("within 150 ms of the interrupt", (ended - at) / 1_000_000 < 150, "${(ended - at) / 1_000_000} ms")
                var busy = true
                val deadline = System.nanoTime() + 2_000_000_000L
                while (busy && System.nanoTime() < deadline) {
                    busy = Thread.getAllStackTraces().any { (th, st) -> th.name == "aurora-walk" && st.any { it.methodName == "listKids" } }
                    if (busy) Thread.sleep(20)
                }
                ok("and the look-ahead listings stop too", !busy)
                DirectFiles.statDelayNanos = 0L
                val again = DirectFiles.walk(slow, Int.MAX_VALUE)
                ok("the walker still works after a Stop", again.size == 100 * 40, again.size.toString())
            } finally {
                DirectFiles.statDelayNanos = 0L
                deleteTree(slow)
            }
        }

        // A directory that disappears or cannot be read during the walk just ends up empty.
        run {
            val gone = File(root, "vanishing").apply { mkdirs() }
            File(gone, "f.txt").writeText("x")
            parallelPlan()
            val first = DirectFiles.walk(root, Int.MAX_VALUE).map { it.path }
            deleteTree(gone)
            val second = DirectFiles.walk(root, Int.MAX_VALUE).map { it.path }
            ok("a folder removed between walks is simply absent", "vanishing/f.txt" in first && "vanishing/f.txt" !in second)
        }
    } finally {
        deleteTree(root)
        deleteTree(outside)
        DirectFiles.statDelayNanos = 0L
    }
    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    if (failures != 0) System.exit(1)
}
