package com.aurora.agent.tools

import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Reader
import java.io.Writer
import java.util.Collections
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

/*
 * The readers behind read_attachment. Nothing here holds a whole file in memory: archive entries, office files and gzip
 * streams are written once as plain text into a file, and text is then read a page at a time from that file. Only the JDK
 * is used, with no Android types, so the same code runs on the phone and in the host tests (backend-tests/attachments).
 */

/** One entry of an archive: its path inside it, its size as stored (-1 when unknown), and whether it is a folder. */
data class ArchiveEntry(val path: String, val size: Long, val folder: Boolean)

object FileReaders {

    /** Lines longer than this are cut, and the cut is said. */
    const val LINE_CAP = 2_000

    /** Most characters one page adds to a tool result, so a page always fits. */
    const val PAGE_BUDGET = 48_000

    /** The first bytes checked for NUL, which is how text is told from binary. */
    private const val TEXT_CHECK_BYTES = 8_192

    enum class Outcome { DONE, MISSING, BINARY }

    // ------------------------------------------------------------ what a file is, from its first bytes

    fun startsWith(head: ByteArray, magic: IntArray): Boolean =
        head.size >= magic.size && magic.indices.all { (head[it].toInt() and 0xFF) == magic[it] }

    fun isZip(head: ByteArray): Boolean =
        startsWith(head, intArrayOf(0x50, 0x4B, 0x03, 0x04)) || startsWith(head, intArrayOf(0x50, 0x4B, 0x05, 0x06))

    fun isGzip(head: ByteArray): Boolean = startsWith(head, intArrayOf(0x1F, 0x8B))
    fun isPdf(head: ByteArray): Boolean = startsWith(head, intArrayOf(0x25, 0x50, 0x44, 0x46))
    fun isSevenZip(head: ByteArray): Boolean = startsWith(head, intArrayOf(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C))
    fun isRar(head: ByteArray): Boolean = startsWith(head, intArrayOf(0x52, 0x61, 0x72, 0x21))

    /** A POSIX/ustar tar header block (the first 512 bytes of the archive). */
    fun isTar(head: ByteArray): Boolean = head.size >= 262 && String(head, 257, 5, Charsets.US_ASCII) == "ustar"

    /** True when the first 8 KB have no NUL byte. */
    fun looksText(head: ByteArray): Boolean {
        val n = minOf(head.size, TEXT_CHECK_BYTES)
        for (i in 0 until n) if (head[i] == 0.toByte()) return false
        return true
    }

    fun openPlain(file: File): InputStream = BufferedInputStream(FileInputStream(file))

    fun openGzip(file: File): InputStream = GZIPInputStream(BufferedInputStream(FileInputStream(file)))

    /**
     * Copies a stream into [target] as text, closing the stream. BINARY when a NUL byte appears in the first 8 KB, in which
     * case the target holds only what was written before it was seen and the caller discards it.
     */
    private fun copyText(input: InputStream, target: File): Outcome {
        input.use { src ->
            FileOutputStream(target).use { out ->
                val buf = ByteArray(65_536)
                var pos = 0L
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    val checked = (TEXT_CHECK_BYTES - pos).coerceIn(0L, n.toLong()).toInt()
                    for (i in 0 until checked) if (buf[i] == 0.toByte()) return Outcome.BINARY
                    out.write(buf, 0, n)
                    pos += n
                }
            }
        }
        return Outcome.DONE
    }

    // ------------------------------------------------------------ zip

    fun zipList(file: File): List<ArchiveEntry> = ZipFile(file).use { zip ->
        Collections.list(zip.entries()).map { ArchiveEntry(it.name, it.size, it.isDirectory) }
    }

    /** Copies one entry's text into [target]. MISSING when the archive has no such entry. */
    fun zipEntryTo(file: File, path: String, target: File): Outcome = ZipFile(file).use { zip ->
        val entry = zip.getEntry(path) ?: return@use Outcome.MISSING
        copyText(zip.getInputStream(entry), target)
    }

    // ------------------------------------------------------------ tar (plain or gzip-compressed)

    fun tarList(input: InputStream): List<ArchiveEntry> {
        val out = ArrayList<ArchiveEntry>()
        tarWalk(input) { name, size, type, _ ->
            out += ArchiveEntry(name, size, type == '5')
            true
        }
        return out
    }

    /** Copies one tar entry's text into [target]. MISSING when there is no such entry. Closes [input]. */
    fun tarEntryTo(input: InputStream, path: String, target: File): Outcome = input.use { stream ->
        var found = Outcome.MISSING
        tarWalk(stream) { name, _, type, data ->
            if (name != path || type == '5') return@tarWalk true
            found = copyText(data, target)
            false
        }
        found
    }

    /** Gunzips a single-file .gz into [target] as text. */
    fun gunzipTo(file: File, target: File): Outcome = copyText(openGzip(file), target)

    private fun tarWalk(input: InputStream, visit: (name: String, size: Long, type: Char, data: InputStream) -> Boolean) {
        val header = ByteArray(512)
        var longName: String? = null
        while (true) {
            if (!readBlock(input, header)) return
            if (header.all { it == 0.toByte() }) return
            val size = octal(header, 124, 12)
            val type = (header[156].toInt() and 0xFF).toChar()
            val padded = (size + 511) / 512 * 512
            when (type) {
                'L' -> { // GNU long name: the data is the name of the next entry
                    if (size > 4_096) throw IOException("Not a readable tar archive.")
                    val raw = ByteArray(size.toInt())
                    readBlock(input, raw)
                    longName = String(raw, Charsets.UTF_8).trimEnd('\u0000')
                    skipFully(input, padded - size)
                    continue
                }
                'x', 'g' -> { // pax headers: skipped
                    skipFully(input, padded)
                    continue
                }
            }
            val name = longName ?: ustarName(header)
            longName = null
            val data = BoundedInput(input, size)
            val more = visit(name, size, type, data)
            skipFully(input, padded - (size - data.remaining))
            if (!more) return
        }
    }

    private fun readBlock(input: InputStream, buf: ByteArray): Boolean {
        var got = 0
        while (got < buf.size) {
            val n = input.read(buf, got, buf.size - got)
            if (n < 0) return false
            got += n
        }
        return true
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        val junk = ByteArray(8_192)
        while (left > 0) {
            val n = input.read(junk, 0, minOf(left, junk.size.toLong()).toInt())
            if (n < 0) return
            left -= n
        }
    }

    private fun octal(b: ByteArray, off: Int, len: Int): Long {
        var value = 0L
        var started = false
        for (i in off until off + len) {
            val c = b[i].toInt()
            if (c == 0 || c == ' '.code) {
                if (started) break else continue
            }
            if (c < '0'.code || c > '7'.code) throw IOException("Not a readable tar archive.")
            started = true
            value = value * 8 + (c - '0'.code)
        }
        return value
    }

    private fun ustarName(h: ByteArray): String {
        val name = cstring(h, 0, 100)
        val prefix = if (isTar(h)) cstring(h, 345, 155) else ""
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    private fun cstring(b: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && b[end] != 0.toByte()) end++
        return String(b, off, end - off, Charsets.UTF_8)
    }

    /** Gives at most [remaining] bytes of an entry, and never closes the archive underneath. */
    private class BoundedInput(private val input: InputStream, size: Long) : InputStream() {
        var remaining: Long = size

        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = input.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            if (len == 0) return 0
            val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun close() {}
    }

    // ------------------------------------------------------------ Word, Excel, PowerPoint, OpenDocument, EPUB

    val OFFICE_EXTENSIONS = setOf("docx", "xlsx", "pptx", "odt", "ods", "odp", "epub")

    /**
     * Writes the text of an office or OpenDocument file into [target]. MISSING when the archive has no text parts.
     * Excel writes each cell with its address (A1: value); formulas show their saved values.
     */
    fun officeTo(file: File, ext: String, target: File): Outcome = ZipFile(file).use { zip ->
        fun part(name: String): InputStream? = zip.getEntry(name)?.let { zip.getInputStream(it) }
        fun numbered(regex: Regex): List<Pair<Int, String>> =
            Collections.list(zip.entries()).mapNotNull { e ->
                regex.matchEntire(e.name)?.let { m -> m.groupValues[1].toInt() to e.name }
            }.sortedBy { it.first }

        val lines = Lines(BufferedWriter(OutputStreamWriter(FileOutputStream(target), Charsets.UTF_8)))
        try {
            when (ext) {
                "docx" -> part("word/document.xml")?.let { parse(it, TextOut(lines)) }
                "pptx" -> for ((n, name) in numbered(Regex("ppt/slides/slide(\\d+)\\.xml"))) {
                    lines.text("Slide $n")
                    lines.newline()
                    part(name)?.let { parse(it, TextOut(lines)) }
                    lines.endPart()
                }
                "xlsx" -> {
                    val shared = part("xl/sharedStrings.xml")?.let { sharedStrings(it) } ?: emptyList()
                    for ((n, name) in numbered(Regex("xl/worksheets/sheet(\\d+)\\.xml"))) {
                        lines.text("Sheet $n")
                        lines.newline()
                        part(name)?.let { parse(it, SheetOut(shared, lines)) }
                        lines.endPart()
                    }
                }
                "epub" -> for (e in Collections.list(zip.entries())) {
                    if (e.name.endsWith(".xhtml", true) || e.name.endsWith(".html", true)) {
                        parse(zip.getInputStream(e), TextOut(lines))
                        lines.endPart()
                    }
                }
                else -> part("content.xml")?.let { parse(it, TextOut(lines)) } // odt, ods, odp
            }
        } finally {
            lines.close()
        }
        if (lines.wrote) Outcome.DONE else Outcome.MISSING
    }

    private fun parse(stream: InputStream, handler: XmlHandler) {
        stream.use { parseXml(InputStreamReader(it, Charsets.UTF_8), handler) }
    }

    /** Writes text lines: trims spaces at line ends and starts, and keeps one blank line between parts. */
    private class Lines(private val out: Writer) {
        var wrote = false
            private set
        private var atLineStart = true
        private var blankNext = false
        private val pending = StringBuilder()

        fun text(s: CharSequence) {
            for (ch in s) {
                when (ch) {
                    ' ', '\t' -> pending.append(ch)
                    '\n', '\r' -> pending.append(' ')
                    else -> {
                        if (blankNext) {
                            if (wrote) out.write('\n'.code)
                            blankNext = false
                        }
                        if (atLineStart) pending.setLength(0)
                        if (pending.isNotEmpty()) {
                            out.append(pending)
                            pending.setLength(0)
                        }
                        out.write(ch.code)
                        wrote = true
                        atLineStart = false
                    }
                }
            }
        }

        fun newline() {
            pending.setLength(0)
            if (!atLineStart) {
                out.write('\n'.code)
                atLineStart = true
            }
        }

        fun endPart() {
            newline()
            blankNext = true
        }

        fun close() = out.close()
    }

    /** Paragraph text of a Word, PowerPoint, OpenDocument or EPUB part. */
    private class TextOut(private val lines: Lines) : XmlHandler {
        private var skipping = 0
        private var blockDepth = 0
        private var inText = 0
        private var cellsInRow = 0

        override fun start(name: String, attrs: String, selfClosing: Boolean) {
            if (name in SKIP_TEXT) {
                if (!selfClosing) skipping++
                return
            }
            if (name in LINE_ELEMENTS) {
                lines.newline()
                if (!selfClosing) blockDepth++
            }
            when (name) {
                "br", "line-break" -> lines.newline()
                "tab" -> lines.text("\t")
                "s" -> lines.text(" ") // OpenDocument: one space
                "t", "v" -> if (!selfClosing) inText++
                "tr", "table-row" -> cellsInRow = 0
                "tc", "table-cell" -> if (cellsInRow++ > 0) lines.text("\t")
            }
        }

        override fun end(name: String) {
            when {
                name in SKIP_TEXT -> if (skipping > 0) skipping--
                name in LINE_ELEMENTS -> {
                    lines.newline()
                    if (blockDepth > 0) blockDepth--
                }
                name == "t" || name == "v" -> if (inText > 0) inText--
            }
        }

        override fun text(value: String) {
            if (skipping > 0) return
            if (inText == 0 && blockDepth == 0 && value.isBlank()) return
            lines.text(value)
        }

        companion object {
            val SKIP_TEXT = setOf("instrText", "delText", "script", "style", "head", "title")
            val LINE_ELEMENTS = setOf("p", "h", "h1", "h2", "h3", "h4", "h5", "h6", "li", "div", "tr", "table-row")
        }
    }

    /** One line per non-empty row of an Excel sheet: "A1: value | B1: value". */
    private class SheetOut(private val shared: List<String>, private val lines: Lines) : XmlHandler {
        private val cells = ArrayList<String>()
        private val cell = StringBuilder()
        private var inCell = false
        private var ref = ""
        private var type = ""
        private var captureV = false
        private var captureT = false

        override fun start(name: String, attrs: String, selfClosing: Boolean) {
            when (name) {
                "row" -> cells.clear()
                "c" -> if (!selfClosing) {
                    inCell = true
                    ref = attribute(attrs, "r").orEmpty()
                    type = attribute(attrs, "t").orEmpty()
                    cell.setLength(0)
                }
                "v" -> if (inCell) captureV = true
                "t" -> if (inCell) captureT = true
            }
        }

        override fun end(name: String) {
            when (name) {
                "v" -> captureV = false
                "t" -> captureT = false
                "c" -> if (inCell) {
                    val value = if (type == "s") cell.toString().trim().toIntOrNull()?.let { shared.getOrNull(it) }
                    else cell.toString()
                    if (!value.isNullOrEmpty()) cells += if (ref.isEmpty()) value else "$ref: $value"
                    inCell = false
                }
                "row" -> if (cells.isNotEmpty()) {
                    lines.text(cells.joinToString(" | "))
                    lines.newline()
                }
            }
        }

        override fun text(value: String) {
            if (inCell && (captureV || captureT)) cell.append(value)
        }
    }

    /** The strings of an xlsx shared-string table, in index order. Rich-text runs are joined; phonetic runs skipped. */
    private class SharedOut(private val strings: MutableList<String>) : XmlHandler {
        private var cur: StringBuilder? = null
        private var inT = 0
        private var inPhonetic = 0

        override fun start(name: String, attrs: String, selfClosing: Boolean) {
            when (name) {
                "si" -> {
                    if (selfClosing) strings += "" else cur = StringBuilder()
                }
                "t" -> if (!selfClosing) inT++
                "rPh" -> if (!selfClosing) inPhonetic++
            }
        }

        override fun end(name: String) {
            when (name) {
                "si" -> {
                    strings += cur?.toString().orEmpty()
                    cur = null
                }
                "t" -> if (inT > 0) inT--
                "rPh" -> if (inPhonetic > 0) inPhonetic--
            }
        }

        override fun text(value: String) {
            val b = cur ?: return
            if (inT > 0 && inPhonetic == 0) b.append(value)
        }
    }

    private fun sharedStrings(stream: InputStream): List<String> {
        val out = ArrayList<String>()
        parse(stream, SharedOut(out))
        return out
    }

    private fun attribute(attrs: String, name: String): String? =
        Regex("\\b$name=\"([^\"]*)\"").find(attrs)?.groupValues?.get(1)

    // ------------------------------------------------------------ streaming XML

    interface XmlHandler {
        /** An element opened. [attrs] is the raw text inside the tag. [end] follows only for elements with an end tag. */
        fun start(name: String, attrs: String, selfClosing: Boolean)
        fun end(name: String)
        /** Character data, with entities decoded. CDATA comes through unchanged. */
        fun text(value: String)
    }

    /** Reads XML one event at a time, so a large part never sits in memory. Prefixes are dropped from element names. */
    fun parseXml(input: Reader, handler: XmlHandler) {
        val src = CharSource(input)
        val text = StringBuilder()
        while (true) {
            val c = src.next()
            if (c < 0) break
            when (c) {
                '<'.code -> {
                    flushText(text, handler)
                    markup(src, handler)
                }
                '&'.code -> text.append(entity(src))
                else -> text.append(c.toChar())
            }
        }
        flushText(text, handler)
    }

    private fun flushText(text: StringBuilder, handler: XmlHandler) {
        if (text.isEmpty()) return
        handler.text(text.toString())
        text.setLength(0)
    }

    private fun markup(src: CharSource, h: XmlHandler) {
        when (src.peek()) {
            '/'.code -> {
                src.next()
                h.end(localName(readUntil(src, '>'.code).trim()))
            }
            '?'.code -> {
                src.next()
                readThrough(src, "?>")
            }
            '!'.code -> {
                src.next()
                when (src.peek()) {
                    '-'.code -> readThrough(src, "-->")
                    '['.code -> {
                        readThrough(src, "[CDATA[")
                        h.text(readThrough(src, "]]>"))
                    }
                    else -> readThrough(src, ">") // DOCTYPE and other declarations
                }
            }
            else -> {
                val name = readName(src)
                val attrs = StringBuilder()
                var quote = -1
                while (true) {
                    val c = src.next()
                    if (c < 0) break
                    if (quote >= 0) {
                        if (c == quote) quote = -1
                    } else if (c == '"'.code || c == '\''.code) {
                        quote = c
                    } else if (c == '>'.code) {
                        break
                    }
                    attrs.append(c.toChar())
                }
                val a = attrs.toString()
                h.start(localName(name), a, a.trimEnd().endsWith("/"))
            }
        }
    }

    private fun localName(name: String): String = name.substringAfterLast(':')

    private fun readName(src: CharSource): String {
        val sb = StringBuilder()
        while (true) {
            val c = src.peek()
            if (c < 0 || c == '>'.code || c == '/'.code || c <= ' '.code) break
            sb.append(src.next().toChar())
        }
        return sb.toString()
    }

    private fun readUntil(src: CharSource, stop: Int): String {
        val sb = StringBuilder()
        while (true) {
            val c = src.next()
            if (c < 0 || c == stop) break
            sb.append(c.toChar())
        }
        return sb.toString()
    }

    /** Reads up to and including [end], returning what came before it. */
    private fun readThrough(src: CharSource, end: String): String {
        val sb = StringBuilder()
        while (true) {
            val c = src.next()
            if (c < 0) break
            sb.append(c.toChar())
            if (sb.endsWith(end)) return sb.substring(0, sb.length - end.length)
        }
        return sb.toString()
    }

    /** Reads an entity after its '&'. Unknown entities come back as written. */
    private fun entity(src: CharSource): String {
        val sb = StringBuilder()
        while (sb.length < 12) {
            val c = src.next()
            if (c < 0) break
            if (c == ';'.code) return decodeEntity(sb.toString()) ?: "&$sb;"
            if (c == '<'.code || c == '&'.code || c <= ' '.code) {
                src.back()
                break
            }
            sb.append(c.toChar())
        }
        return "&$sb"
    }

    private val NAMED_ENTITIES = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ")

    /** The text of one entity body (the part between & and ;), or null when it is not one. */
    fun decodeEntity(body: String): String? {
        val codePoint = when {
            body.startsWith("#x") || body.startsWith("#X") -> body.substring(2).toIntOrNull(16)
            body.startsWith("#") -> body.substring(1).toIntOrNull()
            else -> null
        }
        if (codePoint != null) return if (codePoint in 0..0x10FFFF) String(Character.toChars(codePoint)) else null
        return NAMED_ENTITIES[body]
    }

    // ------------------------------------------------------------ paged text

    /**
     * Shows lines of a text file as read_attachment does: each line starts with its 1-based number and a tab. Starts at
     * [start], shows at most [max] lines and [budget] characters, and cuts lines longer than [lineCap]. Counts the whole
     * file, so the footer can say how many lines there are and where to continue.
     */
    fun page(file: File, start: Int = 1, max: Int = 2_000, budget: Int = PAGE_BUDGET, lineCap: Int = LINE_CAP): String {
        val from = start.coerceAtLeast(1)
        val out = StringBuilder()
        var total = 0
        var shown = 0
        var shownTo = 0
        file.reader(Charsets.UTF_8).use { r ->
            val lines = LineReader(CharSource(r))
            while (true) {
                val line = lines.next(lineCap) ?: break
                total++
                if (total < from || shown >= max || out.length >= budget) continue
                val text = if (line.extra > 0) "${line.text} … (${line.extra} more characters)" else line.text
                out.append(total.toString().padStart(6)).append('\t').append(text).append('\n')
                shown++
                shownTo = total
            }
        }
        if (total == 0) return "The file is empty.\n"
        if (from > total) return "The text has $total lines; start_line $start is past the end.\n"
        if (shownTo < total) {
            out.append("… showing lines $from–$shownTo of $total. Call again with start_line=${shownTo + 1} for more.\n")
        }
        return out.toString()
    }

    /**
     * Pages named as "5" (one page), "1-5" or "6-" (to the end), 1-based. Null when the text isn't a page range; an empty
     * range when the pages are past the last one of [total].
     */
    fun pageRange(spec: String, total: Int): IntRange? {
        val m = Regex("^(\\d+)\\s*(?:-\\s*(\\d*))?$").matchEntire(spec.trim()) ?: return null
        val first = m.groupValues[1].toIntOrNull() ?: return null
        val hasDash = spec.contains('-')
        val last = if (!hasDash) first else m.groupValues[2].toIntOrNull() ?: total
        if (first < 1 || last < first) return null
        return if (first > total) IntRange.EMPTY else first..minOf(last, total)
    }
}

/** Characters of a reader, read in blocks, with one step back. */
private class CharSource(private val reader: Reader) {
    private val buf = CharArray(8_192)
    private var len = 0
    private var pos = 0

    fun peek(): Int {
        if (pos >= len) {
            len = reader.read(buf)
            pos = 0
            if (len <= 0) {
                len = 0
                return -1
            }
        }
        return buf[pos].code
    }

    fun next(): Int {
        val c = peek()
        if (c >= 0) pos++
        return c
    }

    /** Undoes the last [next]. Only valid right after it. */
    fun back() {
        pos--
    }
}

private class Line(val text: String, val extra: Int)

/** Reads lines, keeping at most [cap] characters of each and counting the rest. A CR before the LF is not part of the line. */
private class LineReader(private val src: CharSource) {
    fun next(cap: Int): Line? {
        if (src.peek() < 0) return null
        val sb = StringBuilder()
        var count = 0
        var prev = -1
        while (true) {
            val c = src.next()
            if (c < 0 || c == '\n'.code) break
            if (sb.length < cap) sb.append(c.toChar())
            count++
            prev = c
        }
        if (prev == '\r'.code) {
            count--
            if (sb.length > count) sb.setLength(count)
        }
        return Line(sb.toString(), count - sb.length)
    }
}
