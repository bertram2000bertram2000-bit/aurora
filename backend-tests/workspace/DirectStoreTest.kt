import com.aurora.agent.service.DeviceState
import com.aurora.agent.service.Governor
import com.aurora.agent.service.PerfMode
import com.aurora.agent.tools.DirectStore
import com.aurora.agent.tools.ToolError
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/*
 * DirectStore.kt: plain file access to a workspace folder (used when "All files access" is granted).
 * It must behave like the picker-based path for everything a model can ask of it, and it must never be talked
 * into touching anything outside the workspace, whatever symbolic links the folder holds. The speed claims
 * are about overlapping the per-entry cost of shared storage, emulated here with a delay per stat; the real
 * phone's storage is not available in this environment.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

/** Runs [block] and returns the ToolError message it threw, or null if it didn't throw one. */
private fun refused(block: () -> Unit): String? = try { block(); null } catch (e: ToolError) { e.message }

private fun ms(block: () -> Unit): Long { val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1_000_000 }

private fun tmp(prefix: String): File = Files.createTempDirectory(prefix).toFile()

private fun link(at: File, target: File) { Files.createSymbolicLink(at.toPath(), target.toPath()) }

fun main() {
    Governor.install({ DeviceState(cores = 8, screenOn = false) }, { PerfMode.MAX })
    val base = tmp("directstore")
    try {
        val root = File(base, "ws").apply { mkdirs() }
        val outside = File(base, "outside").apply { mkdirs() }
        File(outside, "secret.txt").writeText("TOP SECRET")
        File(outside, "sub").mkdirs()
        File(outside, "sub/deep.txt").writeText("deep secret")
        val st = DirectStore(root)

        // ------------------------------------------------------------ basics
        st.write(listOf("a", "b", "c.txt"), "hello\nworld\n".toByteArray())
        ok("write creates missing parent folders", File(root, "a/b/c.txt").readText() == "hello\nworld\n")
        val e = st.stat(listOf("a", "b", "c.txt"))
        ok("stat file", e != null && e.kind == DirectStore.Kind.FILE && e.size == 12L && e.name == "c.txt", e?.kind.toString())
        ok("stat folder", st.stat(listOf("a", "b"))?.isDir == true)
        ok("stat root is a folder", st.stat(emptyList())?.isDir == true)
        ok("stat missing is null", st.stat(listOf("a", "nope")) == null)
        ok("stat below a file is null, not an error", st.stat(listOf("a", "b", "c.txt", "x")) == null)
        ok("modified time is reported", (e?.modified ?: 0L) > 1_000_000_000_000L)
        ok("read whole file", String(st.read(listOf("a", "b", "c.txt"))) == "hello\nworld\n")
        ok("read with limit", String(st.read(listOf("a", "b", "c.txt"), 5)) == "hello")
        ok("read limit larger than file", String(st.read(listOf("a", "b", "c.txt"), 1000)) == "hello\nworld\n")
        ok("read known=true skips the stat but reads the same", String(st.read(listOf("a", "b", "c.txt"), known = true)) == "hello\nworld\n")

        st.write(listOf("a", "b", "c.txt"), "x".toByteArray())
        ok("overwrite truncates a longer file", File(root, "a/b/c.txt").readText() == "x")
        val bin = ByteArray(300_000) { (it * 31).toByte() }
        st.write(listOf("big.bin"), bin)
        ok("binary round trip (300 KB)", st.read(listOf("big.bin")).contentEquals(bin))
        st.write(listOf("empty"), ByteArray(0))
        ok("empty file round trip", st.read(listOf("empty")).isEmpty() && st.stat(listOf("empty"))?.size == 0L)

        val names = listOf("with space.txt", "ünï©ödé.md", "emoji-😀.txt", "-dash", ".hidden", "UPPER.TXT", "a.b.c.d", "tab\there", "quote'\"s")
        var allNames = true
        for (n in names) {
            st.write(listOf("odd", n), n.toByteArray())
            if (String(st.read(listOf("odd", n))) != n) allNames = false
        }
        ok("odd file names round trip", allNames)
        ok("listing returns every odd name exactly", st.list(listOf("odd")).map { it.name }.toSet() == names.toSet())

        ok("createEmpty makes an empty file", run { st.createEmpty(listOf("fresh", "f")); st.stat(listOf("fresh", "f"))?.size == 0L })
        ok("createEmpty refuses an existing file and keeps it", run {
            st.write(listOf("keep"), "data".toByteArray())
            val m = refused { st.createEmpty(listOf("keep")) }
            m != null && m.contains("already exists") && File(root, "keep").readText() == "data"
        })
        st.mkdir(listOf("m1", "m2", "m3"))
        ok("mkdir makes nested folders", File(root, "m1/m2/m3").isDirectory)
        ok("mkdir on an existing folder is fine", refused { st.mkdir(listOf("m1", "m2")) } == null)
        ok("mkdir over a file is refused", refused { st.mkdir(listOf("keep", "x")) }?.contains("is a file") == true)

        // ------------------------------------------------------------ errors in plain words
        ok("read missing", refused { st.read(listOf("nope.txt")) }?.contains("doesn't exist") == true)
        ok("read a folder", refused { st.read(listOf("a")) }?.contains("is a folder") == true)
        ok("write over a folder", refused { st.write(listOf("a"), ByteArray(1)) }?.contains("is a folder") == true)
        ok("write below a file", refused { st.write(listOf("keep", "x", "y"), ByteArray(1)) }?.contains("is a file, not a folder") == true)
        ok("ensureParent on the root", refused { st.ensureParent(emptyList(), false) }?.contains("workspace root") == true)
        ok("ensureParent missing folder is named", refused { st.ensureParent(listOf("zz", "f"), false) }?.contains("Folder \"zz\" doesn't exist") == true)
        ok("ensureParent create makes it", run { st.ensureParent(listOf("zz", "f"), true); File(root, "zz").isDirectory })
        ok("list missing folder", refused { st.list(listOf("nope")) }?.contains("doesn't exist") == true)

        // ------------------------------------------------------------ names
        ok("'..' is refused even if a caller forgot to resolve it", refused { st.read(listOf("..", "outside", "secret.txt")) } != null)
        ok("'.' is refused", refused { st.read(listOf(".")) } != null)
        ok("a name with a slash is refused", refused { st.write(listOf("a/b"), ByteArray(1)) } != null)
        ok("a name with NUL is refused", refused { st.write(listOf("bad\u0000name"), ByteArray(1)) }?.contains("valid file name") == true)
        ok("an empty name is refused", refused { st.write(listOf(""), ByteArray(1)) } != null)
        val tooLong = "x".repeat(300)
        ok("a 300-byte name is refused in plain words", refused { st.write(listOf(tooLong), ByteArray(1)) }?.contains("too long") == true)
        val longOk = "y".repeat(255)
        ok("a 255-byte name works", run { st.write(listOf(longOk), "ok".toByteArray()); String(st.read(listOf(longOk))) == "ok" })
        val multi = "é".repeat(130) // 260 bytes in UTF-8, only 130 chars
        ok("name length is counted in bytes, not characters", refused { st.write(listOf(multi), ByteArray(1)) }?.contains("too long") == true)

        // ------------------------------------------------------------ symbolic links never lead out
        link(File(root, "evil-dir"), outside)
        link(File(root, "evil-file"), File(outside, "secret.txt"))
        link(File(root, "evil-dangling"), File(outside, "does-not-exist"))
        File(root, "inner").mkdirs()
        link(File(root, "inner/up"), root.parentFile) // a link to the folder above the workspace
        fun untouched() = File(outside, "secret.txt").readText() == "TOP SECRET" && File(outside, "sub/deep.txt").readText() == "deep secret" &&
            (outside.list()?.sorted() == listOf("secret.txt", "sub"))
        ok("stat of a link says so", refused { st.stat(listOf("evil-dir")) }?.contains("symbolic link") == true)
        ok("stat below a folder link is refused", refused { st.stat(listOf("evil-dir", "secret.txt")) }?.contains("symbolic link") == true)
        ok("read below a folder link is refused", refused { st.read(listOf("evil-dir", "secret.txt")) }?.contains("symbolic link") == true)
        ok("read of a file link is refused", refused { st.read(listOf("evil-file")) }?.contains("symbolic link") == true)
        ok("read of a file link with known=true still can't follow it", refused { st.read(listOf("evil-file"), known = true) }?.contains("symbolic link") == true)
        ok("openRead of a file link is refused", refused { st.openRead(listOf("evil-file")).close() }?.contains("symbolic link") == true)
        ok("write through a file link is refused", refused { st.write(listOf("evil-file"), "pwned".toByteArray()) }?.contains("symbolic link") == true)
        ok("write through a folder link is refused", refused { st.write(listOf("evil-dir", "new.txt"), "pwned".toByteArray()) }?.contains("symbolic link") == true)
        ok("write through a dangling link is refused and creates nothing outside", refused { st.write(listOf("evil-dangling"), "pwned".toByteArray()) }?.contains("symbolic link") == true &&
            !File(outside, "does-not-exist").exists())
        ok("write below a nested link to the parent folder is refused", refused { st.write(listOf("inner", "up", "outside", "secret.txt"), "pwned".toByteArray()) }?.contains("symbolic link") == true)
        ok("mkdir through a link is refused", refused { st.mkdir(listOf("evil-dir", "newdir")) }?.contains("symbolic link") == true && !File(outside, "newdir").exists())
        ok("list of a folder link is refused", refused { st.list(listOf("evil-dir")) }?.contains("symbolic link") == true)
        ok("move of a link is refused", refused { st.move(listOf("evil-dir"), listOf("moved")) }?.contains("symbolic link") == true)
        ok("move into a folder link is refused", refused { st.move(listOf("keep"), listOf("evil-dir", "keep")) }?.contains("symbolic link") == true && !File(outside, "keep").exists())
        ok("listing leaves links out", st.list(emptyList()).none { it.name.startsWith("evil-") } && st.list(listOf("inner")).isEmpty())
        ok("outside folder untouched so far", untouched())
        ok("delete removes a link itself, never what it points to", run {
            st.delete(listOf("evil-dir")); st.delete(listOf("evil-file")); st.delete(listOf("evil-dangling"))
            !Files.exists(File(root, "evil-dir").toPath(), LinkOption.NOFOLLOW_LINKS) && untouched()
        })
        ok("delete of a folder holding a link to outside removes the link, not the target", run {
            link(File(root, "inner/up2"), outside)
            st.delete(listOf("inner"))
            !File(root, "inner").exists() && untouched()
        })
        ok("delete below a folder link is refused", run {
            link(File(root, "again"), outside)
            val m = refused { st.delete(listOf("again", "secret.txt")) }
            st.delete(listOf("again"))
            m?.contains("symbolic link") == true && untouched()
        })
        ok("a folder replaced by a link between two tool calls is caught by the next call", run {
            // What a folder is, is remembered only for the life of one DirectStore (one tool call), so a link
            // swapped in between calls can't be mistaken for the folder that was there before.
            st.write(listOf("swap", "f.txt"), "inside".toByteArray())
            deleteTree(File(root, "swap"))
            link(File(root, "swap"), outside)
            val fresh = DirectStore(root)
            refused { fresh.read(listOf("swap", "secret.txt")) }?.contains("symbolic link") == true
        })
        deleteTree(File(root, "swap"))
        ok("outside folder untouched at the end", untouched())

        // ------------------------------------------------------------ move
        st.write(listOf("src", "one.txt"), "1".toByteArray())
        st.write(listOf("src", "deep", "two.txt"), "2".toByteArray())
        st.move(listOf("src", "one.txt"), listOf("dst", "new", "uno.txt"))
        ok("move creates the target's folders and moves the file", File(root, "dst/new/uno.txt").readText() == "1" && !File(root, "src/one.txt").exists())
        st.move(listOf("src"), listOf("moved-src"))
        ok("move a folder with its content", File(root, "moved-src/deep/two.txt").readText() == "2" && !File(root, "src").exists())
        ok("a moved folder isn't remembered at its old place", st.stat(listOf("src", "deep")) == null && st.stat(listOf("moved-src", "deep"))?.isDir == true)
        ok("a file can be created at the old place after the move", run { st.write(listOf("src", "again.txt"), "again".toByteArray()); File(root, "src/again.txt").exists() })
        ok("move onto an existing file is refused and nothing changes", run {
            val m = refused { st.move(listOf("moved-src", "deep", "two.txt"), listOf("dst", "new", "uno.txt")) }
            m?.contains("already exists") == true && File(root, "dst/new/uno.txt").readText() == "1" && File(root, "moved-src/deep/two.txt").readText() == "2"
        })
        ok("move onto an existing folder is refused", refused { st.move(listOf("moved-src"), listOf("dst")) }?.contains("already exists") == true)
        ok("move of a missing file", refused { st.move(listOf("ghost"), listOf("x")) }?.contains("doesn't exist") == true)
        ok("move the root is refused", refused { st.move(emptyList(), listOf("x")) }?.contains("root") == true)
        ok("rename in place", run { st.move(listOf("dst", "new", "uno.txt"), listOf("dst", "new", "one.txt")); File(root, "dst/new/one.txt").readText() == "1" })
        ok("move below a file is refused", refused { st.move(listOf("dst", "new", "one.txt"), listOf("keep", "x", "y")) }?.contains("is a file, not a folder") == true)
        // isCaseRename: two names that are one file (a hard link here, case-insensitive storage on the phone)
        File(root, "case").mkdirs()
        File(root, "case/Readme.md").writeText("r")
        Files.createLink(File(root, "case/README.MD").toPath(), File(root, "case/Readme.md").toPath())
        ok("isCaseRename: same entry, different case", st.isCaseRename(listOf("case", "Readme.md"), listOf("case", "README.MD")))
        ok("isCaseRename: not when equal", !st.isCaseRename(listOf("case", "Readme.md"), listOf("case", "Readme.md")))
        ok("isCaseRename: not when the names differ by more than case", !st.isCaseRename(listOf("case", "Readme.md"), listOf("case", "Other.md")))
        File(root, "case/readme.md").writeText("different file")
        ok("isCaseRename: not when it is a different file that merely looks alike", !st.isCaseRename(listOf("case", "Readme.md"), listOf("case", "readme.md")))
        ok("isCaseRename: not for different depth", !st.isCaseRename(listOf("case"), listOf("case", "x")))
        // the copy fallback used when a rename can't cross a mount
        File(root, "cx").mkdirs()
        File(root, "cx/f.txt").writeText("cf")
        st.copyThenDelete(File(root, "cx/f.txt").toPath(), File(root, "cx/g.txt").toPath(), false)
        ok("copyThenDelete moves a file", File(root, "cx/g.txt").readText() == "cf" && !File(root, "cx/f.txt").exists())
        ok("copyThenDelete refuses folders in plain words", refused { st.copyThenDelete(File(root, "cx").toPath(), File(root, "cy").toPath(), true) }?.contains("across storage volumes") == true)
        ok("copyThenDelete won't overwrite", run {
            File(root, "cx/h.txt").writeText("h")
            val m = try { st.copyThenDelete(File(root, "cx/h.txt").toPath(), File(root, "cx/g.txt").toPath(), false); null } catch (t: ToolError) { t.message }
            m != null && File(root, "cx/g.txt").readText() == "cf" && File(root, "cx/h.txt").exists()
        })

        // ------------------------------------------------------------ delete
        st.write(listOf("del", "x", "y", "z.txt"), "z".toByteArray())
        st.write(listOf("del", "x", "w.txt"), "w".toByteArray())
        st.delete(listOf("del", "x", "w.txt"))
        ok("delete a file", !File(root, "del/x/w.txt").exists() && File(root, "del/x/y/z.txt").exists())
        st.delete(listOf("del"))
        ok("delete a folder tree", !File(root, "del").exists())
        ok("a deleted folder isn't remembered", st.stat(listOf("del", "x")) == null)
        ok("delete missing", refused { st.delete(listOf("del")) }?.contains("doesn't exist") == true)
        ok("delete the root is refused", refused { st.delete(emptyList()) }?.contains("root") == true)

        // ------------------------------------------------------------ reading files whose size is only a hint
        val proc = DirectStore(File("/proc/self"))
        if (File("/proc/self/status").exists()) {
            ok("a file that reports size 0 but has content is read in full (procfs)", String(proc.read(listOf("status"))).contains("Name:"))
            ok("…and honours the limit", proc.read(listOf("status"), 100).size == 100)
        }
        ok("an appended file is read to its current end", run {
            val f = File(root, "grow.log"); f.writeText("a".repeat(100))
            val before = st.read(listOf("grow.log")).size
            f.appendText("b".repeat(50))
            before == 100 && st.read(listOf("grow.log")).size == 150
        })

        // ------------------------------------------------------------ listing
        val bigDir = File(root, "big").apply { mkdirs() }
        val n = 2_400
        for (i in 0 until n) File(bigDir, "f%05d.txt".format(i)).writeText("x".repeat(i % 7))
        for (i in 0 until 40) File(bigDir, "d%02d".format(i)).mkdirs()
        link(File(bigDir, "zlink"), outside)

        Governor.install({ DeviceState(cores = 1, screenOn = true) }, { PerfMode.AUTO })
        val serial = st.list(listOf("big")).sortedBy { it.name }
        Governor.install({ DeviceState(cores = 8, screenOn = false) }, { PerfMode.MAX })
        val par = st.list(listOf("big")).sortedBy { it.name }
        ok("listing: ${serial.size} entries, links left out", serial.size == n + 40 && serial.none { it.name == "zlink" }, "${serial.size}")
        ok("listing: parallel result identical to serial", serial.map { Triple(it.name, it.kind, it.size) } == par.map { Triple(it.name, it.kind, it.size) })
        ok("listing: types and sizes right", serial.first { it.name == "f00006.txt" }.size == 6L && serial.first { it.name == "d07" }.isDir)

        // slow shared storage: each stat takes ~190 µs (the audit's FUSE figure); the walk overlaps them
        setDelay(190_000L)
        try {
            Governor.install({ DeviceState(cores = 1, screenOn = true) }, { PerfMode.AUTO })
            val tSerial = ms { st.list(listOf("big")) }
            Governor.install({ DeviceState(cores = 8, screenOn = false) }, { PerfMode.MAX })
            val tPar = ms { st.list(listOf("big")) }
            println("info listing ${n + 41} entries at 190 µs per stat (emulated): serial $tSerial ms, parallel $tPar ms")
            ok("listing: overlapping the per-entry cost is clearly faster (emulated storage)", tPar * 2 < tSerial, "serial=$tSerial par=$tPar")
            val small = File(root, "small").apply { mkdirs() }
            repeat(40) { File(small, "s$it").writeText("s") }
            Governor.install({ DeviceState(cores = 8, screenOn = false) }, { PerfMode.MAX })
            val tSmall = ms { st.list(listOf("small")) }
            ok("a small folder isn't split across threads (no pool overhead)", tSmall >= 40 * 190 / 1000 - 2, "took $tSmall ms")
        } finally {
            setDelay(0L)
        }

        // Stop: an interrupted listing quits instead of running to the end
        setDelay(190_000L)
        try {
            val t = Thread {
                try { st.list(listOf("big")); println("FAIL interrupted listing ran to the end"); failures++ } catch (e: InterruptedException) { println("ok   interrupted listing stops") }
            }
            Governor.install({ DeviceState(cores = 1, screenOn = true) }, { PerfMode.AUTO })
            t.start(); Thread.sleep(60); t.interrupt(); t.join(3000)
            ok("interrupted listing thread ended", !t.isAlive)
        } finally {
            setDelay(0L)
        }
    } finally {
        deleteTree(base)
    }
    println(if (failures == 0) "ALL OK" else "FAILURES: $failures")
    if (failures != 0) System.exit(1)
}

private fun setDelay(nanos: Long) { DirectStore.statDelayNanos = nanos }
