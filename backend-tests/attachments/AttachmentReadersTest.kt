import com.aurora.agent.model.Attachment
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.AttachCheck
import com.aurora.agent.model.Modality
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.checkAttachment
import com.aurora.agent.tools.FileReaders
import com.aurora.agent.tools.FileReaders.Outcome
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/*
 * read_attachment's readers (FileReaders): what a file is from its first bytes, paged text, zip / tar / gzip entries,
 * office and OpenDocument text written as text files, streaming XML, and checkAttachment's rule for files a model can't
 * read natively. Fixtures are built here, so nothing depends on files on disk.
 */
private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}
private fun <T> eq(name: String, got: T, want: T) = ok(name, got == want, "got=${got.toString().take(300)} want=${want.toString().take(300)}")

private val tmp: File = Files.createTempDirectory("attachment-readers").toFile()
private var counter = 0
private fun nextFile(ext: String = "txt") = File(tmp, "f-${counter++}.$ext")

private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8)

private fun textFile(text: String): File = nextFile().apply { writeBytes(bytes(text)) }

/** Pages a text given as a string. */
private fun pageOf(text: String, start: Int = 1, max: Int = 2_000, budget: Int = FileReaders.PAGE_BUDGET, cap: Int = FileReaders.LINE_CAP) =
    FileReaders.page(textFile(text), start, max, budget, cap)

private fun zipFile(name: String, entries: List<Pair<String, ByteArray?>>): File {
    val f = File(tmp, name)
    ZipOutputStream(f.outputStream()).use { z ->
        for ((path, data) in entries) {
            z.putNextEntry(ZipEntry(path))
            if (data != null) z.write(data)
            z.closeEntry()
        }
    }
    return f
}

/** One ustar header block. Type '5' is a folder, '0' a file, 'L' a GNU long name. */
private fun tarHeader(name: String, size: Long, type: Char): ByteArray {
    val h = ByteArray(512)
    fun put(off: Int, s: String) = s.toByteArray(Charsets.UTF_8).copyInto(h, off)
    put(0, name.take(100))
    put(100, "0000644\u0000")
    put(124, String.format("%011o", size) + "\u0000")
    put(148, "        ")
    h[156] = type.code.toByte()
    put(257, "ustar\u0000")
    put(263, "00")
    return h
}

private fun padTo512(b: ByteArray): ByteArray = b + ByteArray((512 - b.size % 512) % 512)

private fun tarBytes(entries: List<Triple<String, ByteArray, Char>>): ByteArray {
    val out = ByteArrayOutputStream()
    for ((name, data, type) in entries) {
        if (name.length > 100) {
            val longData = bytes(name + "\u0000")
            out.write(tarHeader("././@LongLink", longData.size.toLong(), 'L'))
            out.write(padTo512(longData))
            out.write(tarHeader(name.take(100), data.size.toLong(), type))
        } else {
            out.write(tarHeader(name, data.size.toLong(), type))
        }
        out.write(padTo512(data))
    }
    out.write(ByteArray(1024))
    return out.toByteArray()
}

private fun attachment(name: String, kind: AttachmentKind, size: Long = 1000) =
    Attachment("id-$name", "content://x/$name", name, "application/octet-stream", size, kind)

private fun model(inputs: Set<Modality>?) = ModelInfo(id = "m", name = "Test model", providerId = "x", inputs = inputs)

/** The text of an office file, as read_attachment would page it. */
private fun officeOut(file: File, ext: String): Pair<Outcome, String> {
    val target = nextFile()
    val outcome = FileReaders.officeTo(file, ext, target)
    return outcome to (if (outcome == Outcome.DONE) FileReaders.page(target) else "")
}

fun main() {
    // ---- what a file is, from its first bytes
    ok("zip magic", FileReaders.isZip(byteArrayOf(0x50, 0x4B, 3, 4, 0, 0)))
    ok("empty zip magic", FileReaders.isZip(byteArrayOf(0x50, 0x4B, 5, 6) + ByteArray(18)))
    ok("zip magic needs both bytes", !FileReaders.isZip(bytes("PX\u0003\u0004")))
    ok("gzip magic", FileReaders.isGzip(byteArrayOf(0x1F, 0x8B.toByte(), 8)))
    ok("pdf magic", FileReaders.isPdf(bytes("%PDF-1.7\n")))
    ok("7z magic", FileReaders.isSevenZip(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0)))
    ok("rar magic", FileReaders.isRar(bytes("Rar!\u001A\u0007")))
    ok("tar magic", FileReaders.isTar(ByteArray(257) + bytes("ustar\u0000") + ByteArray(250)))
    ok("plain text is not tar", !FileReaders.isTar(bytes("hello")))
    ok("text has no NUL", FileReaders.looksText(bytes("héllo wörld\n")))
    ok("NUL means not text", !FileReaders.looksText(byteArrayOf(72, 0, 73)))

    // ---- paged text
    eq("page: whole short text", pageOf("a\nb\nc\n"), "     1\ta\n     2\tb\n     3\tc\n")
    eq(
        "page: a window with the next start",
        pageOf("a\nb\nc\n", max = 2),
        "     1\ta\n     2\tb\n… showing lines 1–2 of 3. Call again with start_line=3 for more.\n",
    )
    eq(
        "page: from start_line",
        pageOf("a\nb\nc\n", start = 2, max = 1),
        "     2\tb\n… showing lines 2–2 of 3. Call again with start_line=3 for more.\n",
    )
    eq("page: CRLF lines lose the CR", pageOf("x\r\ny"), "     1\tx\n     2\ty\n")
    eq("page: empty file", pageOf(""), "The file is empty.\n")
    ok("page: start past the end says so", pageOf("a\nb", start = 9).contains("The text has 2 lines; start_line 9 is past the end."))
    eq(
        "page: a long line is cut and the cut is said",
        pageOf("x".repeat(2_500) + "\n"),
        "     1\t" + "x".repeat(2_000) + " … (500 more characters)\n",
    )
    val budgeted = pageOf(("y".repeat(99) + "\n").repeat(1_000), budget = 1_000)
    ok("page: stops at the character budget", budgeted.contains("showing lines 1–10 of 1000. Call again with start_line=11 for more."), budgeted.takeLast(120))
    ok("page: a budget page is short", budgeted.length < 1_200, "length ${budgeted.length}")
    ok("page: far lines are reached", pageOf((1..100_000).joinToString("") { "line $it\n" }, start = 99_999, max = 2).contains("99999\tline 99999\n"))
    ok("page: a file with a final line but no newline", pageOf("a\nb") == "     1\ta\n     2\tb\n")
    eq("pages: a range", FileReaders.pageRange("1-5", 23), 1..5)
    eq("pages: one page", FileReaders.pageRange("3", 23), 3..3)
    eq("pages: open end", FileReaders.pageRange("6-", 10), 6..10)
    eq("pages: clipped at the end", FileReaders.pageRange("20-30", 23), 20..23)
    ok("pages: past the end is empty", FileReaders.pageRange("25", 23)!!.isEmpty())
    ok("pages: words are not a range", FileReaders.pageRange("first", 23) == null)
    ok("pages: backwards is not a range", FileReaders.pageRange("5-2", 23) == null)
    ok("pages: zero is not a page", FileReaders.pageRange("0", 23) == null)
    eq("pages: spaces around the dash", FileReaders.pageRange(" 2 - 4 ", 23), 2..4)

    // ---- zip
    val zip = zipFile(
        "bundle.zip",
        listOf("a.txt" to bytes("hello\nworld\n"), "dir/" to null, "dir/b.bin" to byteArrayOf(1, 2, 3), "bin.dat" to byteArrayOf(0, 1, 2)),
    )
    val zipListing = FileReaders.zipList(zip)
    eq("zip: entry count", zipListing.size, 4)
    ok("zip: folders are marked", zipListing.first { it.path == "dir/" }.folder)
    eq("zip: file sizes", zipListing.first { it.path == "dir/b.bin" }.size, 3L)
    val zipOut = nextFile()
    eq("zip: an entry is copied as text", FileReaders.zipEntryTo(zip, "a.txt", zipOut), Outcome.DONE)
    eq("zip: the entry pages back", FileReaders.page(zipOut), "     1\thello\n     2\tworld\n")
    eq("zip: a missing entry", FileReaders.zipEntryTo(zip, "nope.txt", nextFile()), Outcome.MISSING)
    eq("zip: a binary entry is refused", FileReaders.zipEntryTo(zip, "bin.dat", nextFile()), Outcome.BINARY)

    // ---- tar, plain and gzip-compressed, with a long name
    val longName = "deeply/nested/" + "folder/".repeat(15) + "report-final-version.txt"
    val tar = tarBytes(
        listOf(
            Triple("one.txt", bytes("first file"), '0'),
            Triple("sub/", ByteArray(0), '5'),
            Triple(longName, bytes("long name content"), '0'),
            Triple("two.txt", bytes("second"), '0'),
        ),
    )
    val tarFile = File(tmp, "bundle.tar").apply { writeBytes(tar) }
    val tarListing = FileReaders.tarList(FileReaders.openPlain(tarFile))
    eq("tar: names in order", tarListing.map { it.path }, listOf("one.txt", "sub/", longName, "two.txt"))
    ok("tar: folder flag", tarListing[1].folder && !tarListing[0].folder)
    eq("tar: sizes", tarListing.map { it.size }, listOf(10L, 0L, 17L, 6L))
    val two = nextFile()
    eq("tar: read a file after a folder", FileReaders.tarEntryTo(FileReaders.openPlain(tarFile), "two.txt", two), Outcome.DONE)
    eq("tar: that file pages back", FileReaders.page(two), "     1\tsecond\n")
    val longOut = nextFile()
    FileReaders.tarEntryTo(FileReaders.openPlain(tarFile), longName, longOut)
    eq("tar: read a long-named entry", FileReaders.page(longOut), "     1\tlong name content\n")
    eq("tar: missing entry", FileReaders.tarEntryTo(FileReaders.openPlain(tarFile), "absent", nextFile()), Outcome.MISSING)
    val gzTar = File(tmp, "bundle.tar.gz")
    GZIPOutputStream(gzTar.outputStream()).use { it.write(tar) }
    eq("tar.gz: same listing through gzip", FileReaders.tarList(FileReaders.openGzip(gzTar)).map { it.path }, listOf("one.txt", "sub/", longName, "two.txt"))
    val gz = File(tmp, "notes.txt.gz")
    GZIPOutputStream(gz.outputStream()).use { it.write(bytes("zipped text")) }
    val gzOut = nextFile()
    eq("gzip: a single file is copied as text", FileReaders.gunzipTo(gz, gzOut), Outcome.DONE)
    eq("gzip: it pages back", FileReaders.page(gzOut), "     1\tzipped text\n")
    val notTar = File(tmp, "garbage.tar").apply { writeBytes(bytes("this is not a tar archive at all, just words ".repeat(20))) }
    ok("tar: garbage is refused, not misread", runCatching { FileReaders.tarList(FileReaders.openPlain(notTar)) }.isFailure)

    // ---- streaming XML and entities
    val docXml = "<?xml version=\"1.0\"?><!-- note --><w:document><w:body>" +
        "<w:p><w:r><w:t>Hello &amp; welcome</w:t></w:r></w:p>" +
        "<w:p><w:r><w:t xml:space=\"preserve\">Line </w:t></w:r><w:r><w:br/></w:r><w:r><w:t>two</w:t></w:r></w:p><w:p/>" +
        "<w:p><w:r><w:t><![CDATA[a < b]]></w:t></w:r></w:p>" +
        "</w:body></w:document>"
    val docx = zipFile("report.docx", listOf("[Content_Types].xml" to bytes("<x/>"), "word/document.xml" to bytes(docXml)))
    eq(
        "docx: paragraphs, breaks, CDATA",
        officeOut(docx, "docx"),
        Outcome.DONE to "     1\tHello & welcome\n     2\tLine\n     3\ttwo\n     4\ta < b\n",
    )
    val entities = zipFile(
        "entities.docx",
        listOf("word/document.xml" to bytes("<w:document><w:p><w:r><w:t>&lt;b&gt; &#233; &#x1F600; &amp;amp; &bogus;</w:t></w:r></w:p></w:document>")),
    )
    eq(
        "entities: named, decimal, hexadecimal, unknown",
        officeOut(entities, "docx").second,
        "     1\t<b> é 😀 &amp; &bogus;\n",
    )
    eq("entities: decodeEntity on a number out of range", FileReaders.decodeEntity("#x110000"), null)
    eq("entities: decodeEntity on a name", FileReaders.decodeEntity("lt"), "<")

    // ---- office files (zip archives with XML parts)
    val pptx = zipFile(
        "deck.pptx",
        listOf(
            "ppt/slides/slide10.xml" to bytes("<p:sld><a:p><a:r><a:t>Tenth</a:t></a:r></a:p></p:sld>"),
            "ppt/slides/slide2.xml" to bytes("<p:sld><a:p><a:r><a:t>Second</a:t></a:r></a:p></p:sld>"),
        ),
    )
    eq(
        "pptx: slides in numeric order, one blank line between",
        officeOut(pptx, "pptx").second,
        "     1\tSlide 2\n     2\tSecond\n     3\t\n     4\tSlide 10\n     5\tTenth\n",
    )
    val xlsx = zipFile(
        "sheet.xlsx",
        listOf(
            "xl/sharedStrings.xml" to bytes("<sst><si><t>Name</t></si><si><r><t>Ri</t></r><r><t>ch</t></r></si></sst>"),
            "xl/worksheets/sheet1.xml" to bytes(
                "<worksheet><sheetData>" +
                    "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c></row>" +
                    "<row r=\"2\"><c r=\"A2\"><v>42</v></c><c r=\"B2\" t=\"inlineStr\"><is><t>x &amp; y</t></is></c><c r=\"C2\"/></row>" +
                    "<row r=\"3\" spans=\"1:1\"/>" +
                    "</sheetData></worksheet>",
            ),
        ),
    )
    eq(
        "xlsx: cells keep their addresses",
        officeOut(xlsx, "xlsx").second,
        "     1\tSheet 1\n     2\tA1: Name | B1: Rich\n     3\tA2: 42 | B2: x & y\n",
    )
    val odt = zipFile(
        "letter.odt",
        listOf("content.xml" to bytes("<office:document-content><text:p>Hi <text:s/>there</text:p><text:h>Title</text:h></office:document-content>")),
    )
    eq("odt: spaces and headings", officeOut(odt, "odt").second, "     1\tHi  there\n     2\tTitle\n")
    val epub = zipFile(
        "book.epub",
        listOf(
            "OEBPS/ch2.xhtml" to bytes("<html><head><title>Ignored</title></head><body><p>Chapter two</p></body></html>"),
            "OEBPS/ch1.xhtml" to bytes("<p>Chapter one</p>"),
            "OEBPS/style.css" to bytes("p{}"),
        ),
    )
    eq(
        "epub: pages in archive order, title skipped",
        officeOut(epub, "epub").second,
        "     1\tChapter two\n     2\t\n     3\tChapter one\n",
    )
    eq(
        "office: an archive with no text parts is missing",
        FileReaders.officeTo(zipFile("empty.docx", listOf("x.bin" to bytes("x"))), "docx", nextFile()),
        Outcome.MISSING,
    )

    // ---- checkAttachment: files the model can't read natively go through read_attachment, not a block
    val textOnly = model(setOf(Modality.TEXT))
    val vision = model(setOf(Modality.TEXT, Modality.IMAGE))
    val withPdf = model(setOf(Modality.TEXT, Modality.IMAGE, Modality.PDF))
    val unknownCaps = model(null)
    ok("zip is not blocked on a text-only model", checkAttachment(attachment("bundle.zip", AttachmentKind.OTHER), textOnly) is AttachCheck.Ok)
    ok("zip is not blocked with no model", checkAttachment(attachment("bundle.zip", AttachmentKind.OTHER), null) is AttachCheck.Ok)
    ok("pdf passes on a model with PDF input", checkAttachment(attachment("a.pdf", AttachmentKind.PDF), withPdf) is AttachCheck.Ok)
    ok("pdf passes on an image-only model (read as pages)", checkAttachment(attachment("a.pdf", AttachmentKind.PDF), vision) is AttachCheck.Ok)
    ok("pdf is blocked on a text-only model", checkAttachment(attachment("a.pdf", AttachmentKind.PDF), textOnly) is AttachCheck.Blocked)
    ok("image is still blocked on a text-only model", checkAttachment(attachment("a.png", AttachmentKind.IMAGE), textOnly) is AttachCheck.Blocked)
    ok("text is never blocked", checkAttachment(attachment("a.csv", AttachmentKind.TEXT), textOnly) is AttachCheck.Ok)
    ok("unknown capabilities block nothing", checkAttachment(attachment("a.pdf", AttachmentKind.PDF), unknownCaps) is AttachCheck.Ok)

    tmp.deleteRecursively()
    if (failures > 0) { println("\n$failures FAILED"); System.exit(1) }
    println("ALL PASSED")
}
