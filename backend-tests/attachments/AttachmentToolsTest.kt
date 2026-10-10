import com.aurora.agent.model.Attachment
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ToolResult
import com.aurora.agent.model.classifyAttachment
import com.aurora.agent.tools.AttachmentTools
import android.content.Context
import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/*
 * read_attachment end to end on the computer: the tool finds the attachment by name, copies it out of the "content provider"
 * (here, a file), picks the reader and formats the result. Android is stood in for by backend-tests/attachments/StubsAndroid*.kt,
 * so this checks the flow and the messages, not how Android draws or renders anything. PDF pages come from a fake renderer.
 */
private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}
private fun has(name: String, text: String, part: String) = ok(name, text.contains(part), "missing \"$part\" in: ${text.take(400)}")

private val root: File = Files.createTempDirectory("attachment-tool").toFile()

private class TestContext(dir: File) : Context() {
    override val filesDir: File = File(dir, "files").apply { mkdirs() }
    override val cacheDir: File = File(dir, "cache").apply { mkdirs() }
    override val contentResolver: ContentResolver = ContentResolver()
}

private val context = TestContext(root)

private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8)

private fun file(name: String, data: ByteArray): Attachment {
    val f = File(root, "src-" + System.nanoTime() + "-" + name).apply { writeBytes(data) }
    val mime = "application/octet-stream"
    return Attachment("id-" + System.nanoTime(), Uri.fromFile(f).toString(), name, mime, data.size.toLong(), classifyAttachment(name, mime))
}

private fun zipBytes(entries: List<Pair<String, ByteArray?>>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { z ->
        for ((path, data) in entries) {
            z.putNextEntry(ZipEntry(path))
            if (data != null) z.write(data)
            z.closeEntry()
        }
    }
    return out.toByteArray()
}

private fun tarBytes(entries: List<Pair<String, String>>): ByteArray {
    val out = ByteArrayOutputStream()
    for ((name, text) in entries) {
        val data = bytes(text)
        val h = ByteArray(512)
        fun put(off: Int, s: String) = s.toByteArray(Charsets.UTF_8).copyInto(h, off)
        put(0, name)
        put(124, String.format("%011o", data.size.toLong()) + "\u0000")
        h[156] = '0'.code.toByte()
        put(257, "ustar\u0000")
        out.write(h)
        out.write(data)
        out.write(ByteArray((512 - data.size % 512) % 512))
    }
    out.write(ByteArray(1024))
    return out.toByteArray()
}

private fun docxBytes(text: String) = zipBytes(listOf("word/document.xml" to bytes("<w:document><w:body><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:body></w:document>")))

private fun run(attachments: List<Attachment>, args: String): ToolResult {
    val tool = AttachmentTools(context) { attachments }
    return runBlocking { tool.execute(ModelEvent.ToolCall("call-1", "read_attachment", args)) }
}

fun main() {
    val notes = file("notes.md", bytes("alpha\nbeta\n"))
    val bundle = file("bundle.zip", zipBytes(listOf("a.txt" to bytes("hello\nworld\n"), "dir/" to null, "dir/b.bin" to byteArrayOf(1, 2, 3))))
    val report = file("report.docx", docxBytes("Hello &amp; welcome"))
    val tgz = file("bundle.tar.gz", ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(tarBytes(listOf("one.txt" to "first", "two.txt" to "second"))) } }.toByteArray())
    val photo = file("photo.png", bytes("not really a png"))
    val song = file("song.mp3", bytes("ID3"))
    val pdf = file("a.pdf", bytes("%PDF-1.4\n%fake\n"))
    val old = file("letter.doc", byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte()))
    val seven = file("pack.7z", byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0, 4))
    val binary = file("tool.bin", byteArrayOf(0x7F, 0x45, 0, 0x4C, 0x46))
    val unknownText = file("setup.xyz", bytes("mode=fast\nlevel=3\n"))
    val all = listOf(notes, bundle, report, tgz, photo, song, pdf, old, seven, binary, unknownText)

    // ---- listing and finding
    val listing = run(all, "{}")
    ok("list: not an error", !listing.isError)
    has("list: names each file with its type", listing.output, "- bundle.zip (ZIP, ")
    has("list: says how to open one", listing.output, "Call read_attachment with name set to one of these.")
    val none = run(emptyList(), "{}")
    has("list: nothing attached", none.output, "No files are attached in this chat.")
    val missing = run(all, "{\"name\":\"nope.txt\"}")
    ok("missing name is an error", missing.isError)
    has("missing name lists what is attached", missing.output, "Attached: notes.md")
    val twice = run(listOf(file("same.md", bytes("older\n")), file("same.md", bytes("newer\n"))), "{\"name\":\"same.md\"}")
    has("a repeated name opens the newest", twice.output, "     1\tnewer")
    ok("a bad argument is an error, not a crash", run(all, "{not json").isError)

    // ---- text
    val text = run(all, "{\"name\":\"notes.md\"}")
    eqText("text: numbered lines", text.output, "     1\talpha\n     2\tbeta\n")
    ok("text: summary names the file", text.summary == "Read notes.md", text.summary)
    val paged = run(all, "{\"name\":\"notes.md\",\"start_line\":2,\"max_lines\":1}")
    has("text: paged from start_line", paged.output, "     2\tbeta")
    ok("text: an unknown extension that is text is read", run(all, "{\"name\":\"setup.xyz\"}").output.contains("mode=fast"))
    ok("binary content is refused with its size", run(all, "{\"name\":\"tool.bin\"}").let { it.isError && it.output.contains("binary file") })

    // ---- zip
    val zipList = run(all, "{\"name\":\"bundle.zip\"}")
    has("zip: counts files and folders", zipList.output, "bundle.zip (zip): 2 files, 1 folders")
    has("zip: lists an entry with its size", zipList.output, "  dir/b.bin  3 B")
    has("zip: says how to read one", zipList.output, "path set to its path")
    val zipEntry = run(all, "{\"name\":\"bundle.zip\",\"path\":\"a.txt\"}")
    eqText("zip: an entry's text", zipEntry.output, "     1\thello\n     2\tworld\n")
    ok("zip: a missing entry is an error", run(all, "{\"name\":\"bundle.zip\",\"path\":\"zzz\"}").isError)

    // ---- office
    has("docx: the text, entities decoded", run(all, "{\"name\":\"report.docx\"}").output, "     1\tHello & welcome")

    // ---- tar.gz
    has("tar.gz: lists entries through gzip", run(all, "{\"name\":\"bundle.tar.gz\"}").output, "bundle.tar.gz (tar.gz): 2 files")
    has("tar.gz: reads an entry", run(all, "{\"name\":\"bundle.tar.gz\",\"path\":\"two.txt\"}").output, "     1\tsecond")

    // ---- formats it refuses, with a way forward
    has("old .doc: asks for the newer format", run(all, "{\"name\":\"letter.doc\"}").output, "Save it as .docx")
    has("7z: says it is not supported yet", run(all, "{\"name\":\"pack.7z\"}").output, "7z archive")

    // ---- media
    has("pictures are already in the chat", run(all, "{\"name\":\"photo.png\"}").output, "is a picture")
    has("audio is not opened", run(all, "{\"name\":\"song.mp3\"}").output, "audio or video. read_attachment doesn't open those yet")

    // ---- PDF pages (fake renderer: three pages)
    val pdfDefault = run(all, "{\"name\":\"a.pdf\"}")
    ok("pdf: not an error", !pdfDefault.isError, pdfDefault.output)
    has("pdf: says how many pages", pdfDefault.output, "a.pdf has 3 pages. Pages 1–3 are attached as pictures.")
    ok("pdf: one picture per page", pdfDefault.images.size == 3, "got ${pdfDefault.images.size}")
    ok("pdf: pictures are named by page", pdfDefault.images.map { it.name } == listOf("a.pdf, page 1", "a.pdf, page 2", "a.pdf, page 3"))
    ok("pdf: pictures are JPEG files in the app's folder", pdfDefault.images.all { it.mime == "image/jpeg" && it.uri.contains("tool-images") })
    val pdfPart = run(all, "{\"name\":\"a.pdf\",\"pages\":\"2-\"}")
    ok("pdf: a page range", pdfPart.images.map { it.name } == listOf("a.pdf, page 2", "a.pdf, page 3"), pdfPart.output)
    val pdfSingle = run(all, "{\"name\":\"a.pdf\",\"pages\":\"2\"}")
    ok("pdf: one page", pdfSingle.images.size == 1)
    ok("pdf: past the end is an error", run(all, "{\"name\":\"a.pdf\",\"pages\":\"9\"}").isError)
    ok("pdf: a bad page spec is an error", run(all, "{\"name\":\"a.pdf\",\"pages\":\"two\"}").isError)

    bigTests()

    println(if (failures > 0) "\n$failures FAILED" else "ALL PASSED")
    root.deleteRecursively()
    if (failures > 0) System.exit(1)
}

/** No size limit: files far past the old 4 MB caps are read in pages, and every reply stays within the tool result cap. */
private fun bigTests() {
    val lines = StringBuilder()
    for (i in 1..1_500_000) lines.append("line ").append(i).append('\n')
    val big = file("big.log", bytes(lines.toString()))
    val tail = run(listOf(big), "{\"name\":\"big.log\",\"start_line\":1400000,\"max_lines\":2}")
    ok("big text: not an error", !tail.isError, tail.output)
    has("big text: pages from a line far in", tail.output, "1400000\tline 1400000\n")
    has("big text: says the total and where to go on", tail.output, "of 1500000. Call again with start_line=1400002 for more.")

    val rows = StringBuilder()
    for (i in 1..1_000_000) rows.append("row ").append(i).append('\n')
    val bigZip = file("big.zip", zipBytes(listOf("data/rows.txt" to bytes(rows.toString()))))
    val entry = run(listOf(bigZip), "{\"name\":\"big.zip\",\"path\":\"data/rows.txt\",\"start_line\":999999,\"max_lines\":2}")
    ok("big zip entry: not an error", !entry.isError, entry.output)
    has("big zip entry: pages from the end of a 6 MB entry", entry.output, "1000000\trow 1000000\n")

    val wide = run(listOf(file("wide.txt", bytes("x".repeat(5_000) + "\nshort\n"))), "{\"name\":\"wide.txt\"}")
    has("long line: cut and said", wide.output, "(3000 more characters)")
    ok("long line: the first 2000 characters are shown", wide.output.contains("     1\t" + "x".repeat(2_000) + " …"))
    has("long line: the next line still follows", wide.output, "     2\tshort\n")

    val wideLines = (1..3_000).joinToString("") { "%05d ".format(it) + "y".repeat(93) + "\n" }
    val paged = run(listOf(file("wide-lines.txt", bytes(wideLines))), "{\"name\":\"wide-lines.txt\"}")
    has("budget: the footer says where to go on", paged.output, "of 3000. Call again with start_line=")
    ok("budget: the reply stays under the tool result cap", paged.output.length < 60_000, "length ${paged.output.length}")

    val many = zipBytes((1..5_000).map { "entries/item-%05d.txt".format(it) to null })
    val manyFile = file("many.zip", many)
    val listed = run(listOf(manyFile), "{\"name\":\"many.zip\"}")
    has("listing: pages after the budget", listed.output, "showing entries 1–")
    has("listing: says where to go on", listed.output, "Call again with start_line=")
    val later = run(listOf(manyFile), "{\"name\":\"many.zip\",\"start_line\":4999,\"max_lines\":5}")
    has("listing: a later page", later.output, "  entries/item-04999.txt  empty")
    ok("listing: the last page has no footer", !later.output.contains("showing entries"), later.output)
}

private fun eqText(name: String, got: String, want: String) =
    ok(name, got == want, "got=${got.replace("\n", "\\n")} want=${want.replace("\n", "\\n")}")
