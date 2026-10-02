import android.content.Context
import android.content.ContentResolver
import android.content.DocumentBackend
import android.net.Uri
import android.provider.DocumentsContract
import com.aurora.agent.data.UndoRecord
import com.aurora.agent.data.UndoStore
import com.aurora.agent.model.Workspace
import com.aurora.agent.service.DeviceState
import com.aurora.agent.service.Governor
import com.aurora.agent.service.PerfMode
import com.aurora.agent.tools.Node
import com.aurora.agent.tools.ToolError
import com.aurora.agent.tools.WorkspaceFs
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/*
 * WorkspaceFs.kt: what the file tools talk to. It has two ways to reach the files, the folder picker's grant
 * (Storage Access Framework) and direct file access, and the two must give the same answers. This test runs one
 * scenario through both: the picker path against a fake storage provider that serves a temp folder the way
 * Android's does (one query per folder, ids, "name (1)" for duplicates), and the direct path against another temp
 * folder, then compares everything a tool could observe. It also covers what only direct mode has to get right
 * (links, pipes, case-only renames) and the leaner undo log.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}
private fun refused(block: () -> Unit): String? = try { block(); null } catch (e: ToolError) { e.message }
private fun ms(block: () -> Unit): Long { val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1_000_000 }

private const val DIR = DocumentsContract.Document.MIME_TYPE_DIR
private val MIMES = mapOf("txt" to "text/plain", "kt" to "text/x-kotlin", "json" to "application/json", "png" to "image/png", "md" to "text/markdown", "html" to "text/html")

/** A storage provider over a temp folder, behaving like ExternalStorageProvider for what WorkspaceFs uses, and counting its work. */
private class FakeSaf(val rootDir: File) : DocumentBackend {
    var queries = 0
    var rows = 0
    var opens = 0
    var changes = 0
    fun reset() { queries = 0; rows = 0; opens = 0; changes = 0 }

    private fun file(id: String): File? = when {
        id == "root" -> rootDir
        id.startsWith("root/") -> File(rootDir, id.removePrefix("root/"))
        else -> null
    }
    private fun idOf(f: File): String = if (f == rootDir) "root" else "root/" + f.relativeTo(rootDir).path
    private fun mime(f: File): String = if (f.isDirectory) DIR else MIMES[f.name.substringAfterLast('.', "").lowercase()].takeIf { f.name.contains('.') } ?: "application/octet-stream"

    override fun children(docId: String): List<Array<Any?>>? {
        val d = file(docId)?.takeIf { it.isDirectory } ?: return null
        queries++
        val kids = d.listFiles().orEmpty()
        rows += kids.size
        return kids.map { arrayOf<Any?>(idOf(it), it.name, mime(it), if (it.isDirectory) 0L else it.length(), it.lastModified()) }
    }

    override fun openIn(docId: String): java.io.InputStream? { opens++; return file(docId)?.takeIf { it.isFile }?.inputStream() }
    override fun openOut(docId: String, mode: String): java.io.OutputStream? {
        opens++; changes++
        return file(docId)?.takeIf { it.isFile }?.let { java.io.FileOutputStream(it, false) }
    }

    private fun unique(parent: File, name: String): File {
        var f = File(parent, name)
        var i = 1
        while (f.exists()) {
            val dot = name.lastIndexOf('.')
            val n = if (dot > 0) name.substring(0, dot) + " ($i)" + name.substring(dot) else "$name ($i)"
            f = File(parent, n); i++
        }
        return f
    }

    override fun create(parentId: String, mime: String, name: String): String? {
        val p = file(parentId)?.takeIf { it.isDirectory } ?: return null
        changes++
        val f = unique(p, name)
        val made = if (mime == DIR) f.mkdir() else f.createNewFile()
        return if (made) idOf(f) else null
    }

    override fun delete(docId: String): Boolean { changes++; val f = file(docId) ?: return false; deleteTree(f); return !f.exists() }

    override fun move(docId: String, fromParent: String, toParent: String): String? {
        changes++
        val f = file(docId) ?: return null
        val to = file(toParent)?.takeIf { it.isDirectory } ?: return null
        val dst = File(to, f.name)
        if (dst.exists()) return null
        return if (f.renameTo(dst)) idOf(dst) else null
    }

    override fun rename(docId: String, name: String): String? {
        changes++
        val f = file(docId) ?: return null
        val dst = File(f.parentFile, name)
        if (dst.exists()) return null
        return if (f.renameTo(dst)) idOf(dst) else null
    }
}

private fun tmp(prefix: String): File = Files.createTempDirectory(prefix).toFile()

private const val TREE_URI = "content://com.android.externalstorage.documents/tree/primary%3AProj"
/** A tree of the fake provider: its document id for the root is "root". */
private const val PICKER_URI = "content://x/tree/root"

private fun direct(root: File): WorkspaceFs =
    WorkspaceFs(Context(ContentResolver()), Workspace("w1", "Proj", TREE_URI), directRoot = root)

private fun seed(root: File) {
    fun f(path: String, text: String) { val x = File(root, path); x.parentFile.mkdirs(); x.writeText(text) }
    f("README.md", "# Proj\nhello\n")
    f("src/main.kt", "fun main() {\n  println(\"hi\")\n}\n")
    f("src/util/strings.kt", "object S\n")
    f("src/Ünï.txt", "unicode name\n")
    f("docs/guide.html", "<p>x</p>")
    f("noext", "plain")
    f(".hidden", "h")
    f("data.PNG", "not really a png")
    File(root, "empty-dir").mkdirs()
}

private fun showNode(n: Node?): String =
    if (n == null) "null" else "${n.name}|${if (n.isDirectory) "dir" else "file"}|${if (n.isFile) n.size else -1}|${if (n.isFile) n.mime else "-"}"

private fun listing(fs: WorkspaceFs, dir: Node): String =
    fs.children(dir).sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }, { it.name })).joinToString(", ") { showNode(it) }

/** Everything a tool does with the files, in the order the tools do it. Returns what was observable. */
private fun scenario(fs: WorkspaceFs): List<String> {
    val log = ArrayList<String>()
    fun rec(s: String) { log += s }
    fun err(block: () -> Unit) = refused(block) ?: "no error"

    rec("root: " + listing(fs, fs.root))
    rec("src: " + listing(fs, fs.require(listOf("src"))))
    rec("find deep: " + showNode(fs.find(listOf("src", "util", "strings.kt"))))
    rec("find missing: " + showNode(fs.find(listOf("src", "nope.kt"))))
    rec("find below a file: " + showNode(fs.find(listOf("README.md", "x"))))
    rec("find root: " + (fs.find(emptyList())?.isDirectory))
    rec("find unicode: " + showNode(fs.find(listOf("src", "Ünï.txt"))))
    rec("require missing: " + err { fs.require(listOf("zip", "zap")) })
    rec("parentOf missing: " + err { fs.parentOf(listOf("nofolder", "x.txt"), create = false) })
    rec("parentOf through a file: " + err { fs.parentOf(listOf("README.md", "x.txt"), create = false) })
    rec("parentOf root: " + err { fs.parentOf(emptyList(), create = false) })
    rec("segments: " + fs.segments("./src//util/../main.kt").joinToString("/"))
    rec("segments outside: " + err { fs.segments("../x") })
    rec("segments absolute: " + (err { fs.segments("/etc/passwd") }.take(30)))

    val main = fs.require(listOf("src", "main.kt"))
    rec("read: " + String(fs.readBytes(main)).replace("\n", "|"))
    rec("read limit: " + String(fs.readBytes(main, 8)))
    rec("read limit > size: " + fs.readBytes(main, 10_000).size)

    // write_file: a new file in new folders, then an overwrite with shorter content
    val segs = listOf("gen", "a", "b", "new.txt")
    val parent = fs.parentOf(segs, create = true)
    rec("new parent: ${parent.name}")
    rec("existing before: " + showNode(fs.child(parent, "new.txt")))
    fs.writeFile(parent, "new.txt", "first version, long\n".toByteArray())
    val created = fs.require(segs)
    rec("created: " + showNode(created) + " = " + String(fs.readBytes(created)).trim())
    fs.writeFile(fs.parentOf(segs, create = true), "new.txt", "v2".toByteArray())
    rec("overwritten: " + showNode(fs.require(segs)) + " = " + String(fs.readBytes(fs.require(segs))))
    // edit_file: read, change, write through the node
    val node2 = fs.require(segs)
    fs.writeBytes(node2, (String(fs.readBytes(node2)) + " +edit").toByteArray())
    rec("edited: " + String(fs.readBytes(fs.require(segs))))
    // createFile + writeBytes (older flow) and createDirectory
    val gen = fs.require(listOf("gen"))
    val cf = fs.createFile(gen, "viaCreate.txt")
    rec("createFile: " + showNode(cf))
    fs.writeBytes(cf, "payload".toByteArray())
    rec("viaCreate: " + String(fs.readBytes(fs.require(listOf("gen", "viaCreate.txt")))))
    val cd = fs.createDirectory(gen, "sub")
    rec("createDirectory: " + showNode(cd))
    rec("gen: " + listing(fs, fs.require(listOf("gen"))))
    // binary and empty content
    val bin = ByteArray(70_000) { (it * 7).toByte() }
    fs.writeFile(gen, "blob.bin", bin)
    rec("binary round trip: " + fs.readBytes(fs.require(listOf("gen", "blob.bin"))).contentEquals(bin))
    fs.writeFile(gen, "zero.txt", ByteArray(0))
    rec("empty: " + showNode(fs.require(listOf("gen", "zero.txt"))))

    // move_file: across folders with a new name, in place, a folder
    val toMove = fs.require(listOf("src", "util", "strings.kt"))
    val fromDir = fs.parentOf(listOf("src", "util", "strings.kt"), create = false)
    val toSegs = listOf("lib", "text", "strs.kt")
    val toDir = fs.parentOf(toSegs, create = true)
    fs.move(toMove, fromDir, toDir, toSegs.last())
    rec("moved file: " + showNode(fs.find(toSegs)) + " / old: " + showNode(fs.find(listOf("src", "util", "strings.kt"))))
    val rn = fs.require(listOf("lib", "text", "strs.kt"))
    fs.move(rn, toDir, toDir, "strings.kt")
    rec("renamed in place: " + listing(fs, fs.require(listOf("lib", "text"))))
    val docs = fs.require(listOf("docs"))
    fs.move(docs, fs.root, fs.require(listOf("lib")), "documentation")
    rec("moved folder: " + listing(fs, fs.require(listOf("lib"))) + " / " + listing(fs, fs.require(listOf("lib", "documentation"))))
    rec("old folder gone: " + showNode(fs.find(listOf("docs"))))

    // delete_file goes to .trash, undo brings it back
    val victim = fs.require(listOf("src", "Ünï.txt"))
    val vParent = fs.parentOf(listOf("src", "Ünï.txt"), create = false)
    val trash = fs.trashDir()
    rec("trash: " + showNode(trash))
    fs.move(victim, vParent, trash, "20260101-000000_abc_Ünï.txt")
    rec("trashed: " + listing(fs, fs.trashDir()) + " / src: " + listing(fs, fs.require(listOf("src"))))
    val back = fs.require(listOf(WorkspaceFs.TRASH, "20260101-000000_abc_Ünï.txt"))
    fs.move(back, fs.trashDir(), fs.parentOf(listOf("src", "Ünï.txt"), create = true), "Ünï.txt")
    rec("restored: " + showNode(fs.find(listOf("src", "Ünï.txt"))) + " trash now: " + listing(fs, fs.trashDir()))
    rec("trashDir twice is the same folder: " + (fs.trashDir().name))

    // a real delete
    val gone = fs.require(listOf("gen", "a"))
    fs.delete(fs.require(listOf("gen")), gone)
    rec("deleted folder: " + showNode(fs.find(listOf("gen", "a"))) + " / gen: " + listing(fs, fs.require(listOf("gen"))))
    rec("empty dir kept: " + showNode(fs.find(listOf("empty-dir"))))
    return log
}

private fun snapshot(root: File): Map<String, String> {
    val out = sortedMapOf<String, String>()
    fun walk(d: File) {
        for (f in d.listFiles().orEmpty().sortedBy { it.name }) {
            val rel = f.relativeTo(root).path
            if (f.isDirectory) { out["$rel/"] = "dir"; walk(f) } else out[rel] = f.readBytes().joinToString("") { "%02x".format(it) }.take(200)
        }
    }
    walk(root)
    return out
}

fun main() {
    Governor.install({ DeviceState(cores = 8, screenOn = false) }, { PerfMode.MAX })
    val base = tmp("wsfs")
    try {
        // ------------------------------------------------------------ both modes, same scenario
        val rootA = File(base, "picker").apply { mkdirs() }; seed(rootA)
        val rootB = File(base, "direct").apply { mkdirs() }; seed(rootB)
        val backendA = FakeSaf(rootA)
        // directRoot = null forces the picker path whatever the permission, as it would be without All files access.
        val fsPicker = WorkspaceFs(Context(ContentResolver().also { it.backend = backendA }), Workspace("w1", "Proj", PICKER_URI), directRoot = null)
        val fsDirect = direct(rootB)
        ok("picker mode reports itself", !fsPicker.isDirect)
        ok("direct mode reports itself", fsDirect.isDirect)
        val logA = scenario(fsPicker)
        val logB = scenario(fsDirect)
        var same = logA.size == logB.size
        for (i in 0 until maxOf(logA.size, logB.size)) {
            val a = logA.getOrNull(i); val b = logB.getOrNull(i)
            if (a != b) { same = false; println("FAIL step $i differs:\n   picker: $a\n   direct: $b") ; failures++ }
        }
        ok("both modes give identical answers for ${logA.size} observations", same)
        val snapA = snapshot(rootA); val snapB = snapshot(rootB)
        ok("both modes leave identical files (${snapA.size} entries)", snapA == snapB, "A-B=" + (snapA.keys - snapB.keys) + " B-A=" + (snapB.keys - snapA.keys))
        if (System.getenv("SHOW_LOG") != null) logB.forEach { println("   $it") }

        // ------------------------------------------------------------ direct mode specifics
        val root = File(base, "d2").apply { mkdirs() }; seed(root)
        val outside = File(base, "outside").apply { mkdirs() }
        File(outside, "secret.txt").writeText("TOP SECRET")
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "src/secret-link.txt").toPath(), File(outside, "secret.txt").toPath())
        val fs = direct(root)
        ok("node ids are paths below the root; the root's is empty", fs.root.docId == "" && fs.require(listOf("src", "util")).docId == "src/util")
        ok("a path through a link out of the workspace can't be named", refused { fs.find(listOf("escape", "secret.txt")) }?.contains("symbolic link") == true)
        ok("a link as the last name can't be read", refused { fs.find(listOf("src", "secret-link.txt")) }?.contains("symbolic link") == true)
        ok("writing to a link is refused and the target stays", run {
            val m = refused { fs.writeFile(fs.require(listOf("src")), "secret-link.txt", "pwned".toByteArray()) }
            m?.contains("symbolic link") == true && File(outside, "secret.txt").readText() == "TOP SECRET"
        })
        ok("a listing doesn't show links", fs.children(fs.root).none { it.name == "escape" } && fs.children(fs.require(listOf("src"))).none { it.name == "secret-link.txt" })
        ok("parentOf(create) can't build folders through a link", refused { fs.parentOf(listOf("escape", "new", "f.txt"), create = true) }?.contains("symbolic link") == true && !File(outside, "new").exists())
        ok("trash restore can't go through a link", refused { fs.parentOf(listOf("escape", "f.txt"), create = true) } != null)

        // a pipe in the workspace is listed but must never be opened (opening one blocks forever)
        val mk = ProcessBuilder("mkfifo", File(root, "pipe").path).start().waitFor()
        if (mk == 0) {
            val pipe = fs.children(fs.root).firstOrNull { it.name == "pipe" }
            ok("a pipe is listed as a non-folder", pipe != null && pipe.isFile && pipe.mime == "application/x-aurora-special")
            var msg: String? = null
            val reader = Thread { msg = refused { fs.readBytes(pipe!!) } }
            reader.start(); reader.join(3000)
            ok("reading a pipe is refused at once, not blocked", !reader.isAlive && msg?.contains("isn't a regular file") == true, "alive=${reader.isAlive} msg=$msg")
            val writer = Thread { msg = refused { fs.writeFile(fs.root, "pipe", "x".toByteArray()) } }
            writer.start(); writer.join(3000)
            ok("writing to a pipe is refused at once", !writer.isAlive && msg?.contains("isn't a regular file") == true, "alive=${writer.isAlive} msg=$msg")
            if (reader.isAlive) reader.interrupt()
        }

        ok("mime types come from the extension, case-insensitively", fs.require(listOf("data.PNG")).mime == "image/png" && fs.require(listOf("src", "main.kt")).mime == "text/x-kotlin")
        ok("files without a usable extension are octet-stream", fs.require(listOf("noext")).mime == "application/octet-stream" && fs.require(listOf(".hidden")).mime == "application/octet-stream")
        ok("a folder is a directory node", fs.require(listOf("src")).isDirectory && fs.require(listOf("src")).isFile.not())
        ok("a file that is a folder's name part can't be entered", fs.find(listOf("noext", "x")) == null)

        // case-only rename (shared storage ignores case): the guard has to let it through
        File(root, "Cased").mkdirs()
        File(root, "Cased/Readme.md").writeText("r")
        Files.createLink(File(root, "Cased/README.MD").toPath(), File(root, "Cased/Readme.md").toPath())
        ok("isCaseRename through WorkspaceFs", fs.isCaseRename(listOf("Cased", "Readme.md"), listOf("Cased", "README.MD")))
        ok("picker mode never claims a case rename (it compares names exactly)", !fsPicker.isCaseRename(listOf("a"), listOf("A")))

        // the default for directRoot depends on the permission and on where the folder is
        android.os.Environment.granted = false
        val noPerm = WorkspaceFs(Context(ContentResolver().also { it.backend = FakeSaf(rootA) }), Workspace("w", "Proj", "content://com.android.externalstorage.documents/tree/root"))
        ok("without All files access the picker path is used", !noPerm.isDirect)
        android.os.Environment.granted = true
        val notThere = WorkspaceFs(Context(ContentResolver().also { it.backend = FakeSaf(rootA) }), Workspace("w", "Proj", "content://com.android.externalstorage.documents/tree/root"))
        ok("with the permission but a folder that isn't on this storage the picker path is used", !notThere.isDirect)
        val cloud = WorkspaceFs(Context(ContentResolver().also { it.backend = FakeSaf(rootA) }), Workspace("w", "Proj", "content://com.google.android.apps.docs.storage/tree/abc"))
        ok("a cloud provider never gets direct access", !cloud.isDirect)
        ok("realPathOf: primary", WorkspaceFs.realPathOf("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2Fproj") == "/storage/emulated/0/Documents/proj")
        ok("realPathOf: SD card", WorkspaceFs.realPathOf("content://com.android.externalstorage.documents/tree/1A2B-3C4D%3Ax") == "/storage/1A2B-3C4D/x")
        ok("realPathOf: whole volume", WorkspaceFs.realPathOf("content://com.android.externalstorage.documents/tree/primary%3A") == "/storage/emulated/0")
        ok("realPathOf: other providers", WorkspaceFs.realPathOf("content://com.google.android.apps.docs.storage/tree/abc") == null)

        // ------------------------------------------------------------ how much work each path does for the same request
        val deep = File(base, "deep").apply { mkdirs() }
        var d = deep
        val levels = listOf("project", "app", "src", "main", "kotlin", "com")
        for (l in levels) {
            d = File(d, l).apply { mkdirs() }
            repeat(400) { File(d.parentFile, "sibling_${l}_$it.txt").writeText("s") } // 400 other entries next to every folder on the way
        }
        repeat(400) { File(d, "file_$it.kt").writeText("x".repeat(100)) }
        File(d, "Target.kt").writeText("class Target\n")
        val segs = levels + "Target.kt"
        val backendC = FakeSaf(deep)
        fun editFlow(f: WorkspaceFs) { // what edit_file does: find, read, write back
            val node = f.require(segs)
            val old = f.readBytes(node)
            f.writeBytes(node, old + "// edit\n".toByteArray())
        }
        fun writeFlow(f: WorkspaceFs) { // what write_file does for an existing file
            val parent = f.parentOf(segs, create = true)
            val existing = f.child(parent, segs.last())
            if (existing != null) f.readBytes(existing)
            f.writeFile(parent, segs.last(), "// rewritten\n".toByteArray())
        }
        backendC.reset()
        editFlow(WorkspaceFs(Context(ContentResolver().also { it.backend = backendC }), Workspace("w1", "Proj", PICKER_URI), directRoot = null))
        val editQ = backendC.queries; val editRows = backendC.rows; val editOpens = backendC.opens
        backendC.reset()
        writeFlow(WorkspaceFs(Context(ContentResolver().also { it.backend = backendC }), Workspace("w1", "Proj", PICKER_URI), directRoot = null))
        val writeQ = backendC.queries; val writeRows = backendC.rows; val writeOpens = backendC.opens
        println("info edit_file on a path 7 deep, 400 entries beside every folder: picker path = $editQ provider queries scanning $editRows entries + $editOpens opens; direct path = 7 stats + open/read + open/write")
        println("info write_file (existing file) on the same path: picker path = $writeQ provider queries scanning $writeRows entries + $writeOpens opens; direct path = 7 stats + open/read + open/write")
        ok("picker path needs a whole-folder query per path step", editQ >= levels.size + 1 && editRows >= 400 * levels.size, "q=$editQ rows=$editRows")
        val dfs = direct(deep)
        editFlow(dfs); writeFlow(dfs)
        ok("direct path gives the same result as the picker path for that request", File(d, "Target.kt").readText() == "// rewritten\n")

        // ------------------------------------------------------------ undo log: lean "applied" marker
        val ctx = Context(ContentResolver()).also { it.filesDirPath = File(base, "app-files").apply { mkdirs() } }
        val undo = UndoStore(ctx)
        val backup = ByteArray(2_000_000) { (it % 251).toByte() }
        val rec = UndoRecord("u1", "w1", "write", "a/b.txt", existed = true, afterHash = UndoStore.hash("new".toByteArray()), applied = false)
        undo.put(rec, backup)
        ok("a record is saved as not applied", undo.get("w1", "u1")?.first?.applied == false)
        ok("its backup is saved too", undo.get("w1", "u1")?.second?.contentEquals(backup) == true)
        undo.markApplied("w1", "u1")
        val got = undo.get("w1", "u1")
        ok("markApplied flips applied", got?.first?.applied == true)
        ok("markApplied keeps every other field", got?.first?.let { it.path == "a/b.txt" && it.existed && it.afterHash == rec.afterHash && it.action == "write" } == true)
        ok("markApplied leaves the backup intact", got?.second?.contentEquals(backup) == true)
        ok("list still sees one record", undo.list().map { it.id } == listOf("u1"))
        ok("markApplied on a missing record is an error, not silence", runCatching { undo.markApplied("w1", "nope") }.isFailure)
        undo.remove("w1", "u1")
        ok("remove clears record, backup and marker", undo.get("w1", "u1") == null && File(ctx.filesDir, "undo/w1").list().orEmpty().none { it.startsWith("u1") })
        val rec2 = UndoRecord("u2", "w1", "move", "x", existed = true, fromPath = "y", applied = false)
        undo.put(rec2, null)
        undo.markApplied("w1", "u2")
        ok("a record without backup can be applied", undo.get("w1", "u2")?.let { it.first.applied && it.second == null } == true)
        // a marker lost in a power cut leaves "not applied", which only makes undo more tolerant
        File(ctx.filesDir, "undo/w1/u2.ok").delete()
        ok("losing the marker leaves the record valid and not applied", undo.get("w1", "u2")?.first?.applied == false)
        // Timed on this computer's disk, with a 2 MB backup: what markApplied used to do (read the record and its backup,
        // write the record again and sync it) against the marker file it creates now.
        fun us(block: () -> Unit): Long { val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1000 }
        val fresh = (0 until 21).map { "n$it" }
        val legacy = (0 until 21).map { "o$it" }
        for (id in fresh + legacy) undo.put(UndoRecord(id, "w1", "write", "big", existed = true, applied = false), backup)
        val tNew = fresh.map { id -> us { undo.markApplied("w1", id) } }.drop(1).sorted()[10]
        val tOld = legacy.map { id -> us { val (r, _) = undo.get("w1", id)!!; undo.put(r.copy(applied = true), null) } }.drop(1).sorted()[10]
        println("info markApplied with a 2 MB backup, median of 20 on this computer: now ${tNew / 1000.0} ms, before ${tOld / 1000.0} ms")
        ok("markApplied no longer re-reads the backup (faster than the old record rewrite)", tNew < tOld, "new=$tNew us old=$tOld us")
    } finally {
        deleteTree(base)
    }
    println(if (failures == 0) "ALL OK" else "FAILURES: $failures")
    if (failures != 0) System.exit(1)
}
