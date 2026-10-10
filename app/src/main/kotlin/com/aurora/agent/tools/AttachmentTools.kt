package com.aurora.agent.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.aurora.agent.model.Attachment
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ToolResult
import com.aurora.agent.model.formatBytes
import com.aurora.agent.model.newId
import com.aurora.agent.tools.FileReaders.Outcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * read_attachment: opens the files the user attached to this chat, whatever their type and size. It needs no workspace
 * folder and asks no permission, because it only reads what the user attached. Text comes back a page at a time with line
 * numbers, archives list their entries, Word, Excel, PowerPoint and OpenDocument files come out as text, and PDFs come back
 * as page pictures. Nothing is refused for its size: text is read in pages, and the readers write text copies to disk
 * rather than holding a file in memory.
 *
 * The parsing lives in FileReaders (plain Kotlin, tested on a computer). This class finds the file, copies it where the
 * platform needs a real file, picks the reader, and renders PDF pages.
 */
class AttachmentTools(
    context: Context,
    /** The files attached to this chat, oldest first. Read when a call runs, so files attached later are seen. */
    private val attachments: () -> List<Attachment>,
) : ToolRuntime {

    private val appContext = context.applicationContext

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "read_attachment",
            "Open a file the user attached to this chat, of any type and size; nothing is refused for being big. Without name, " +
                "lists the attached files. With name: a text or code file comes back with line numbers, a page at a time " +
                "(start_line and max_lines; the reply says where the next page starts); a zip, tar or tar.gz archive lists its " +
                "entries (also paged), and with path returns one entry's text (paged the same way); a Word, Excel, PowerPoint " +
                "or OpenDocument file (docx, xlsx, pptx, odt, ods, odp, epub) comes back as text, paged the same way; a PDF " +
                "comes back as page pictures (pages, e.g. \"1-5\", up to 8 at a time). Use it whenever an attached file's " +
                "contents are needed and are not already in the conversation. It never changes anything.",
            schema(
                "name" to prop("string", "File name of an attached file, as listed in the chat. Leave it out to list the files."),
                "path" to prop("string", "For an archive: the entry to read, as the listing shows it."),
                "start_line" to prop(
                    "integer",
                    "Where to start, 1-based: the line of a text file, or the entry number of an archive listing. Default 1.",
                ),
                "max_lines" to prop("integer", "Lines to show, up to 5000. Default 2000. A page also stops at about 48,000 characters."),
                "pages" to prop("string", "For a PDF: the pages to show, e.g. \"1-5\", \"12\" or \"6-\". Default \"1-5\"."),
                required = emptyList(),
            ),
        ),
    )

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val name = argOf(call.args, "name")?.trim().orEmpty()
        return if (name.isEmpty()) "Listing attached files" else "Opening $name"
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> = emptyList()

    override suspend fun undo(undoId: String): String = "Nothing to undo."

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult {
        val args = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrNull()
            ?: return failed("The arguments were not valid JSON.")
        val all = attachments().distinctBy { it.id }
        val name = args.optString("name").trim()
        if (name.isEmpty()) return list(all)
        val att = find(all, name)
            ?: return failed("No attached file is named \"$name\". Attached: ${all.joinToString { it.name }.ifEmpty { "none" }}.")
        return withContext(Dispatchers.IO) {
            try {
                openAttachment(att, args)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ToolError) {
                failed(e.message ?: "${att.name} can't be opened.")
            } catch (e: Exception) {
                failed("Couldn't open ${att.name}: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun failed(message: String) = ToolResult(output = message, isError = true, summary = message.take(80))

    private fun list(all: List<Attachment>): ToolResult {
        if (all.isEmpty()) return ToolResult("No files are attached in this chat.", summary = "No attached files")
        val lines = all.joinToString("\n") { "- ${it.name} (${kindOf(it)}, ${formatBytes(it.sizeBytes)})" }
        return ToolResult(
            "Files attached in this chat:\n$lines\nCall read_attachment with name set to one of these.",
            summary = "${all.size} attached files",
        )
    }

    private fun kindOf(a: Attachment): String =
        a.name.substringAfterLast('.', "").uppercase().takeIf { it.isNotEmpty() && it.length <= 5 } ?: a.kind.name

    /** The last attachment with that name (a name repeated in the chat means the newest), then a name in any case, then an id. */
    private fun find(all: List<Attachment>, name: String): Attachment? =
        all.lastOrNull { it.name == name }
            ?: all.lastOrNull { it.name.equals(name, ignoreCase = true) }
            ?: all.lastOrNull { it.id == name }

    private fun openAttachment(att: Attachment, args: JSONObject): ToolResult {
        val ext = att.name.substringAfterLast('.', "").lowercase()
        if (att.kind == AttachmentKind.IMAGE || ext in IMAGE_EXTENSIONS) {
            return ToolResult(
                "${att.name} is a picture. Pictures are sent to the model with the message they were attached to, so there is nothing to open.",
                summary = att.name,
            )
        }
        if (att.kind == AttachmentKind.AUDIO || att.kind == AttachmentKind.VIDEO || ext in MEDIA_EXTENSIONS) {
            throw ToolError("${att.name} is audio or video. read_attachment doesn't open those yet.")
        }
        val file = cached(att)
        val head = file.inputStream().use { it.readNBytes(HEAD_BYTES) }
        return when {
            att.kind == AttachmentKind.PDF || FileReaders.isPdf(head) -> pdf(att, file, args)
            ext in FileReaders.OFFICE_EXTENSIONS && FileReaders.isZip(head) -> office(att, file, ext, args)
            ext in OLDER_OFFICE -> throw ToolError("${att.name} is an older Office file (.$ext). Save it as .${ext}x and attach that instead.")
            FileReaders.isZip(head) -> zipArchive(att, file, args)
            FileReaders.isGzip(head) -> compressed(att, file, args)
            FileReaders.isTar(head) -> tarArchive(att, file, gzipped = false, args = args)
            FileReaders.isSevenZip(head) -> throw ToolError("${att.name} is a 7z archive, which read_attachment can't open yet. Ask the user for a zip or tar.gz.")
            FileReaders.isRar(head) -> throw ToolError("${att.name} is a RAR archive, which read_attachment can't open yet. Ask the user for a zip or tar.gz.")
            !FileReaders.looksText(head) -> throw ToolError(binary(att.name))
            else -> shown(att.name, file, args)
        }
    }

    private fun zipArchive(att: Attachment, file: File, args: JSONObject): ToolResult {
        val path = args.optString("path").trim()
        if (path.isEmpty()) return listing(att.name, "zip", FileReaders.zipList(file), args)
        val label = "$path in ${att.name}"
        val target = derive(file, "zip:$path") { part ->
            when (FileReaders.zipEntryTo(file, path, part)) {
                Outcome.MISSING -> throw ToolError(noEntry(att.name, path))
                Outcome.BINARY -> throw ToolError(binary(label))
                Outcome.DONE -> Unit
            }
        }
        return shown(label, target, args)
    }

    private fun compressed(att: Attachment, file: File, args: JSONObject): ToolResult {
        val lower = att.name.lowercase()
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) return tarArchive(att, file, gzipped = true, args = args)
        // A single gzipped file: its text, under the name it had before .gz.
        val target = derive(file, "gz") { part ->
            if (FileReaders.gunzipTo(file, part) == Outcome.BINARY) throw ToolError(binary(att.name))
        }
        return shown(att.name, target, args)
    }

    private fun tarArchive(att: Attachment, file: File, gzipped: Boolean, args: JSONObject): ToolResult {
        fun open() = if (gzipped) FileReaders.openGzip(file) else FileReaders.openPlain(file)
        val path = args.optString("path").trim()
        val kind = if (gzipped) "tar.gz" else "tar"
        if (path.isEmpty()) return listing(att.name, kind, open().use { FileReaders.tarList(it) }, args)
        val label = "$path in ${att.name}"
        val target = derive(file, "tar:$gzipped:$path") { part ->
            when (FileReaders.tarEntryTo(open(), path, part)) {
                Outcome.MISSING -> throw ToolError(noEntry(att.name, path))
                Outcome.BINARY -> throw ToolError(binary(label))
                Outcome.DONE -> Unit
            }
        }
        return shown(label, target, args)
    }

    private fun office(att: Attachment, file: File, ext: String, args: JSONObject): ToolResult {
        val target = derive(file, "office") { part ->
            if (FileReaders.officeTo(file, ext, part) == Outcome.MISSING) throw ToolError("${att.name} has no readable text in it.")
        }
        return shown(att.name, target, args)
    }

    private fun noEntry(name: String, path: String) =
        "$name has no entry \"$path\". Call read_attachment without path to see its entries."

    private fun binary(label: String) =
        "$label is a binary file. read_attachment shows text files only."

    /**
     * An archive's entries, a page at a time: [start_line] is the number of the first entry shown. The header and the
     * footer say how many there are and where to go on.
     */
    private fun listing(name: String, kind: String, entries: List<ArchiveEntry>, args: JSONObject): ToolResult {
        val folders = entries.count { it.folder }
        val files = entries.size - folders
        val unpacked = entries.sumOf { maxOf(it.size, 0L) }
        val start = args.optInt("start_line", 1).coerceAtLeast(1)
        val max = args.optInt("max_lines", 2_000).coerceIn(1, 5_000)
        val out = StringBuilder("$name ($kind): $files files, $folders folders, ${formatBytes(unpacked)} unpacked.\n")
        var shownTo = start - 1
        var shown = 0
        for (i in start..entries.size) {
            if (shown >= max || out.length >= FileReaders.PAGE_BUDGET) break
            val e = entries[i - 1]
            out.append("  ").append(e.path)
            if (!e.folder && e.size >= 0) out.append("  ").append(if (e.size == 0L) "empty" else formatBytes(e.size))
            out.append('\n')
            shownTo = i
            shown++
        }
        if (start > entries.size) {
            out.append("There are ${entries.size} entries; start_line $start is past the end.\n")
        } else if (shownTo < entries.size) {
            out.append("… showing entries $start–$shownTo of ${entries.size}. Call again with start_line=${shownTo + 1} for more.\n")
        }
        out.append("To read one, call read_attachment with name \"$name\" and path set to its path.")
        return ToolResult(out.toString(), summary = "${entries.size} entries in $name")
    }

    /** A page of a text file, or of a text copy made from an archive or office file. */
    private fun shown(label: String, file: File, args: JSONObject): ToolResult {
        val start = args.optInt("start_line", 1)
        val max = args.optInt("max_lines", 2_000).coerceIn(1, 5_000)
        return ToolResult(FileReaders.page(file, start, max), summary = "Read $label")
    }

    /**
     * Renders the pages asked for as JPEG pictures, each returned as a tool image, so any model that reads pictures can read the page.
     * Pages are drawn at a readable width, capped in height so a tall page stays within what a model takes.
     */
    private fun pdf(att: Attachment, file: File, args: JSONObject): ToolResult =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            val renderer = try {
                PdfRenderer(descriptor)
            } catch (e: SecurityException) {
                throw ToolError("${att.name} is password-protected, so it can't be opened.")
            }
            try {
                val total = renderer.pageCount
                if (total == 0) throw ToolError("${att.name} has no pages.")
                val spec = args.optString("pages").trim().ifEmpty { "1-5" }
                val range = FileReaders.pageRange(spec, total)
                    ?: throw ToolError("pages must look like \"1-5\", \"12\" or \"6-\", not \"$spec\".")
                if (range.isEmpty()) throw ToolError("${att.name} has $total pages, so pages $spec are past the end.")
                val last = minOf(range.last, range.first + MAX_PAGES - 1)
                val dir = File(appContext.filesDir, "tool-images").apply { mkdirs() }
                val pictures = (range.first..last).map { page -> renderPage(renderer, page, att.name, dir) }
                val more = if (last < total) " For more, call again with pages set, e.g. \"${last + 1}-${minOf(total, last + MAX_PAGES)}\"." else ""
                ToolResult(
                    "${att.name} has $total pages. Pages ${range.first}–$last are attached as pictures.$more The pictures show the text as printed.",
                    summary = "${att.name}: pages ${range.first}–$last of $total",
                    images = pictures,
                )
            } finally {
                renderer.close()
            }
        }

    private fun renderPage(renderer: PdfRenderer, page: Int, name: String, dir: File): Attachment {
        val pdfPage = renderer.openPage(page - 1)
        try {
            val scale = minOf(PAGE_WIDTH / pdfPage.width, PAGE_MAX_HEIGHT / pdfPage.height)
            val bitmap = Bitmap.createBitmap(
                (pdfPage.width * scale).toInt().coerceAtLeast(1),
                (pdfPage.height * scale).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            try {
                bitmap.eraseColor(Color.WHITE)
                pdfPage.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                val file = File(dir, "pdf-${newId()}-p$page.jpg")
                FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                return Attachment(newId(), Uri.fromFile(file).toString(), "$name, page $page", "image/jpeg", file.length(), AttachmentKind.IMAGE)
            } finally {
                bitmap.recycle()
            }
        } finally {
            pdfPage.close()
        }
    }

    private fun cacheDir(): File = File(appContext.cacheDir, "attachments").apply { mkdirs() }

    private fun digest(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(32)

    /**
     * A real file for the attachment, copied out of the content provider once. The readers need random access, which a
     * content stream doesn't give. The key is the URI and size, so a re-attached file gets a fresh copy.
     */
    private fun cached(att: Attachment): File {
        val dir = cacheDir()
        val key = digest("${att.uri}|${att.sizeBytes}")
        val ext = att.name.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }.take(8)
        val file = File(dir, if (ext.isEmpty()) key else "$key.$ext")
        if (file.isFile && file.length() > 0) return file
        val input = appContext.contentResolver.openInputStream(Uri.parse(att.uri))
            ?: throw ToolError("Couldn't open ${att.name}. It may have been removed from the phone.")
        val part = File(dir, "${file.name}.${newId()}.part")
        input.use { source -> FileOutputStream(part).use { target -> source.copyTo(target) } }
        if (!part.renameTo(file)) {
            part.copyTo(file, overwrite = true)
            part.delete()
        }
        return file
    }

    /**
     * A text copy derived from [src] (an archive entry, an office file), made once and kept. [build] writes into a temporary
     * file that is renamed into place only when [build] returns normally, so a failed build leaves nothing behind.
     */
    private fun derive(src: File, label: String, build: (File) -> Unit): File {
        val name = digest(src.name + "|" + label) + ".txt"
        val target = File(cacheDir(), name)
        if (target.isFile) return target
        val part = File(cacheDir(), "$name.${newId()}.part")
        try {
            build(part)
        } catch (e: Throwable) {
            part.delete()
            throw e
        }
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        return target
    }

    private companion object {
        const val HEAD_BYTES = 8_192
        const val MAX_PAGES = 8
        const val PAGE_WIDTH = 1200f
        const val PAGE_MAX_HEIGHT = 1800f
        val OLDER_OFFICE = setOf("doc", "xls", "ppt")
        val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif")
        val MEDIA_EXTENSIONS = setOf("mp3", "wav", "m4a", "ogg", "flac", "aac", "opus", "mp4", "mov", "mkv", "webm", "avi", "3gp")
    }
}
