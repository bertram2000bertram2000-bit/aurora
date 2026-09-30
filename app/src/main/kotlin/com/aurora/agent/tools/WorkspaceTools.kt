package com.aurora.agent.tools

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.aurora.agent.data.UndoRecord
import com.aurora.agent.data.UndoStore
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ToolResult
import com.aurora.agent.model.Workspace
import com.aurora.agent.model.formatBytes
import com.aurora.agent.model.newId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** File tools over one workspace folder. Every change is recorded so it can be undone. */
class WorkspaceTools(
    context: Context,
    private val workspace: Workspace,
    private val undoStore: UndoStore,
) : ToolRuntime {

    private val appContext = context.applicationContext

    /**
     * Tool definitions. Their text and order never change, so providers can cache them as part of
     * the prompt prefix. Each description says what the tool does, its limits, and when to use it.
     */
    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "list_dir",
            "List a folder in the workspace. Folders end with '/', files show their size. " +
                "Use depth 2 or 3 to get an overview of a project in one call instead of listing folder by folder. " +
                "The folders .git, node_modules, build, .gradle, .idea and .trash are shown but not descended into. " +
                "Output stops after 800 entries.",
            schema(
                "path" to prop("string", "Folder to list, relative to the workspace root. Default \".\" (the root)."),
                "depth" to prop("integer", "Levels to descend, 1 to 4. Default 1."),
                required = emptyList(),
            ),
        ),
        ToolSpec(
            "read_file",
            "Read a text file from the workspace. Every output line starts with its line number and a tab; " +
                "that prefix is not part of the file and must never be copied into edit_file's old_string. " +
                "Returns up to 2000 lines by default; for longer files continue with start_line. " +
                "Binary files (images, archives, APKs) are rejected with their size and type. " +
                "Read a file before editing it. When you need several files, read them in the same turn; calls run in parallel.",
            schema(
                "path" to prop("string", "File path relative to the workspace root, e.g. \"src/main.kt\"."),
                "start_line" to prop("integer", "First line to return, 1-based. Default 1."),
                "max_lines" to prop("integer", "Maximum number of lines to return, up to 5000. Default 2000."),
                required = listOf("path"),
            ),
        ),
        ToolSpec(
            "search_files",
            "Search the workspace. The query is matched against file names and against every line of text files: " +
                "a case-insensitive substring by default, or a regular expression when regex is true. " +
                "Results list matching file names first, then content hits as 'path:line: text'. " +
                "Skips binary files, files over 1 MB, and the .git, node_modules, build, .gradle, .idea and .trash folders. " +
                "Stops after 200 hits or 4000 files; narrow it with path or a more specific query. " +
                "Prefer this over opening many files to find something.",
            schema(
                "query" to prop("string", "Text to find, or a regular expression if regex is true."),
                "path" to prop("string", "Folder to search in, relative to the workspace root. Default \".\"."),
                "regex" to prop("boolean", "Treat query as a regular expression. Default false."),
                required = listOf("query"),
            ),
        ),
        ToolSpec(
            "write_file",
            "Create a new file, or replace an existing file's entire contents. Missing parent folders are created. " +
                "The content you pass becomes the whole file; nothing is merged. " +
                "To change part of an existing file use edit_file instead: it is safer and the user reviews a smaller diff. " +
                "Depending on the user's permission mode this may wait for their approval. The user can undo it.",
            schema(
                "path" to prop("string", "File path relative to the workspace root."),
                "content" to prop("string", "The complete new contents of the file."),
                required = listOf("path", "content"),
            ),
        ),
        ToolSpec(
            "edit_file",
            "Change part of an existing file by replacing an exact piece of text. " +
                "old_string must match the file's current text exactly, including whitespace and indentation, " +
                "and without read_file's line-number prefixes. It must occur exactly once, unless replace_all is true; " +
                "include two or three surrounding lines to make it unique. " +
                "For several separate changes, call edit_file several times. " +
                "If the text is not found, read the file again, since it may have changed. " +
                "Depending on the user's permission mode this may wait for their approval. The user can undo it.",
            schema(
                "path" to prop("string", "File path relative to the workspace root."),
                "old_string" to prop("string", "Exact text currently in the file."),
                "new_string" to prop("string", "Text to put in its place. May be empty to delete the text."),
                "replace_all" to prop("boolean", "Replace every occurrence instead of requiring exactly one. Default false."),
                required = listOf("path", "old_string", "new_string"),
            ),
        ),
        ToolSpec(
            "move_file",
            "Move or rename a file or folder inside the workspace. Fails if the destination already exists. " +
                "Missing parent folders of the destination are created. Usually waits for the user's approval. The user can undo it.",
            schema(
                "from" to prop("string", "Current path, relative to the workspace root."),
                "to" to prop("string", "New path, relative to the workspace root."),
                required = listOf("from", "to"),
            ),
        ),
        ToolSpec(
            "delete_file",
            "Delete a file or folder by moving it into the workspace's .trash folder, where the user can restore it. " +
                "Only delete what the user asked you to remove, or files you created by mistake. " +
                "Usually waits for the user's approval.",
            schema(
                "path" to prop("string", "Path to delete, relative to the workspace root."),
                required = listOf("path"),
            ),
        ),
    )

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val a = args(call)
        return when (call.name) {
            "list_dir" -> "Listing ${a.str("path") ?: "."}"
            "read_file" -> "Reading ${a.str("path") ?: "file"}"
            "search_files" -> "Searching for \"${a.str("query").orEmpty()}\""
            "write_file" -> "Writing ${a.str("path") ?: "file"}"
            "edit_file" -> "Editing ${a.str("path") ?: "file"}"
            "move_file" -> "Moving ${a.str("from") ?: "?"} → ${a.str("to") ?: "?"}"
            "delete_file" -> "Deleting ${a.str("path") ?: "?"}"
            else -> "Running ${call.name}"
        }
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> = withContext(Dispatchers.IO) {
        try {
            val fs = WorkspaceFs(appContext, workspace)
            val a = args(call)
            when (call.name) {
                "write_file" -> {
                    val segs = fs.segments(a.need("path"))
                    val old = fs.find(segs)?.takeIf { it.isFile }?.let { decode(fs.readBytes(it)) }.orEmpty()
                    lineDiff(old, a.need("content"))
                }
                "edit_file" -> {
                    val segs = fs.segments(a.need("path"))
                    val doc = fs.require(segs)
                    val old = decode(fs.readBytes(doc))
                    lineDiff(old, applyEdit(old, a))
                }
                "delete_file" -> listOf(
                    DiffLine(DiffLine.Kind.REMOVE, fs.display(fs.segments(a.need("path")))),
                    DiffLine(DiffLine.Kind.GAP, "Moved to .trash, restorable with Undo"),
                )
                "move_file" -> listOf(
                    DiffLine(DiffLine.Kind.REMOVE, fs.display(fs.segments(a.need("from")))),
                    DiffLine(DiffLine.Kind.ADD, fs.display(fs.segments(a.need("to")))),
                )
                else -> emptyList()
            }
        } catch (e: Exception) {
            listOf(DiffLine(DiffLine.Kind.GAP, "Preview unavailable: ${e.message}"))
        }
    }

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult = withContext(Dispatchers.IO) {
        try {
            val fs = WorkspaceFs(appContext, workspace)
            val a = args(call)
            when (call.name) {
                "list_dir" -> listDir(fs, a)
                "read_file" -> readFile(fs, a)
                "search_files" -> search(fs, a)
                "write_file" -> writeFile(fs, a)
                "edit_file" -> editFile(fs, a)
                "move_file" -> moveFile(fs, a)
                "delete_file" -> deleteFile(fs, a)
                else -> throw ToolError("Unknown tool \"${call.name}\".")
            }
        } catch (e: ToolError) {
            ToolResult(output = "Error: ${e.message}", isError = true, summary = e.message ?: "Failed")
        } catch (e: SecurityException) {
            ToolResult(
                output = "Error: access to the workspace folder was revoked.",
                isError = true,
                summary = "Folder access revoked",
            )
        } catch (e: Exception) {
            ToolResult(output = "Error: ${e.message ?: e.javaClass.simpleName}", isError = true, summary = "Failed")
        }
    }

    // ---------------------------------------------------------------- read tools

    private fun listDir(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val segs = fs.segments(a.str("path") ?: ".")
        val dir = fs.require(segs)
        if (!dir.isDirectory) throw ToolError("\"${fs.display(segs)}\" is a file. Use read_file.")
        val depth = a.optInt("depth", 1).coerceIn(1, 4)
        val lines = ArrayList<String>()
        fun walk(d: DocumentFile, prefix: String, level: Int) {
            val children = d.listFiles().sortedWith(compareBy<DocumentFile>({ !it.isDirectory }, { it.name.orEmpty().lowercase() }))
            for (c in children) {
                if (lines.size >= MAX_LIST) return
                val name = c.name ?: continue
                if (c.isDirectory) {
                    lines += "$prefix$name/"
                    if (level < depth && name !in WorkspaceFs.SKIP_DIRS) walk(c, "$prefix$name/", level + 1)
                } else {
                    lines += "$prefix$name  (${formatBytes(c.length())})"
                }
            }
        }
        walk(dir, "", 1)
        val truncated = lines.size >= MAX_LIST
        val out = if (lines.isEmpty()) "(empty folder)" else lines.joinToString("\n") +
            if (truncated) "\n… stopped after $MAX_LIST entries" else ""
        return ToolResult(output = out, summary = "Listed ${lines.size} entries in ${fs.display(segs)}")
    }

    private fun readFile(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val segs = fs.segments(a.need("path"))
        val doc = fs.require(segs)
        if (doc.isDirectory) throw ToolError("\"${fs.display(segs)}\" is a folder. Use list_dir.")
        val bytes = fs.readBytes(doc, MAX_READ_BYTES)
        if (looksBinary(bytes)) {
            throw ToolError("\"${fs.display(segs)}\" is a binary file (${formatBytes(doc.length())}, ${doc.type ?: "unknown type"}).")
        }
        val all = decode(bytes).split("\n")
        val start = a.optInt("start_line", 1).coerceAtLeast(1)
        val max = a.optInt("max_lines", 2000).coerceIn(1, 5000)
        if (start > all.size) throw ToolError("The file has only ${all.size} lines.")
        val end = (start - 1 + max).coerceAtMost(all.size)
        val body = StringBuilder()
        for (i in start - 1 until end) body.append(String.format(Locale.US, "%6d\t", i + 1)).append(all[i]).append('\n')
        val notes = buildList {
            if (end < all.size) add("… ${all.size - end} more lines. Use start_line=${end + 1} to continue.")
            if (doc.length() > MAX_READ_BYTES) add("… file is ${formatBytes(doc.length())}; only the first ${formatBytes(MAX_READ_BYTES.toLong())} were read.")
        }
        val out = body.toString() + notes.joinToString("\n")
        return ToolResult(output = out, summary = "Read ${fs.display(segs)} (lines $start–$end of ${all.size})")
    }

    private fun search(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val query = a.need("query")
        if (query.isBlank()) throw ToolError("query is empty.")
        val regex: Regex? = if (a.optBoolean("regex", false)) {
            try {
                Regex(query, RegexOption.IGNORE_CASE)
            } catch (e: Exception) {
                throw ToolError("Invalid regex: ${e.message}")
            }
        } else {
            null
        }
        val needle = query.lowercase()
        fun matcher(line: String): Boolean = regex?.containsMatchIn(line) ?: line.lowercase().contains(needle)
        val segs = fs.segments(a.str("path") ?: ".")
        val start = fs.require(segs)
        val nameHits = ArrayList<String>()
        val lineHits = ArrayList<String>()
        var scanned = 0
        fun walk(d: DocumentFile, prefix: String) {
            for (c in d.listFiles()) {
                if (scanned >= MAX_SCAN_FILES || lineHits.size >= MAX_HITS) return
                val name = c.name ?: continue
                val path = prefix + name
                if (c.isDirectory) {
                    if (name !in WorkspaceFs.SKIP_DIRS) walk(c, "$path/")
                    continue
                }
                scanned++
                if (matcher(name)) nameHits += path
                if (c.length() > MAX_SEARCH_BYTES) continue
                val bytes = try {
                    fs.readBytes(c, MAX_SEARCH_BYTES.toInt())
                } catch (e: Exception) {
                    continue
                }
                if (looksBinary(bytes)) continue
                decode(bytes).split("\n").forEachIndexed { i, line ->
                    if (lineHits.size < MAX_HITS && matcher(line)) lineHits += "$path:${i + 1}: ${line.trim().take(200)}"
                }
            }
        }
        if (start.isDirectory) walk(start, if (segs.isEmpty()) "" else fs.display(segs) + "/") else throw ToolError("path must be a folder.")
        val sb = StringBuilder()
        if (nameHits.isNotEmpty()) sb.append("File names:\n").append(nameHits.take(MAX_HITS).joinToString("\n")).append("\n\n")
        if (lineHits.isNotEmpty()) sb.append("Contents:\n").append(lineHits.joinToString("\n"))
        if (sb.isEmpty()) sb.append("No matches in $scanned files.")
        if (lineHits.size >= MAX_HITS) sb.append("\n… stopped at $MAX_HITS hits; narrow the search.")
        return ToolResult(output = sb.toString().trim(), summary = "${nameHits.size + lineHits.size} matches for \"$query\"")
    }

    // ---------------------------------------------------------------- write tools

    private fun writeFile(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val segs = fs.segments(a.need("path"))
        val content = a.need("content")
        guardInternal(segs)
        val parent = fs.parentOf(segs, create = true)
        val name = segs.last()
        val existing = parent.findFile(name)
        if (existing != null && existing.isDirectory) throw ToolError("\"${fs.display(segs)}\" is a folder.")
        val previous = existing?.let { fs.readBytes(it) }
        val doc = existing ?: fs.createFile(parent, name)
        fs.writeBytes(doc, content.toByteArray(Charsets.UTF_8))
        val undoId = newId()
        undoStore.put(UndoRecord(undoId, workspace.id, "write", fs.display(segs), existed = previous != null), previous)
        val diff = lineDiff(previous?.let { decode(it) }.orEmpty(), content)
        val verb = if (previous == null) "Created" else "Wrote"
        return ToolResult(
            output = "$verb ${fs.display(segs)} (${content.length} characters).",
            summary = "$verb ${fs.display(segs)} ${diffStats(diff)}",
            diff = diff,
            undoId = undoId,
        )
    }

    private fun editFile(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val segs = fs.segments(a.need("path"))
        guardInternal(segs)
        val doc = fs.require(segs)
        if (doc.isDirectory) throw ToolError("\"${fs.display(segs)}\" is a folder.")
        val previous = fs.readBytes(doc)
        val old = decode(previous)
        val updated = applyEdit(old, a)
        fs.writeBytes(doc, updated.toByteArray(Charsets.UTF_8))
        val undoId = newId()
        undoStore.put(UndoRecord(undoId, workspace.id, "write", fs.display(segs), existed = true), previous)
        val diff = lineDiff(old, updated)
        return ToolResult(
            output = "Edited ${fs.display(segs)}.",
            summary = "Edited ${fs.display(segs)} ${diffStats(diff)}",
            diff = diff,
            undoId = undoId,
        )
    }

    private fun moveFile(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val from = fs.segments(a.need("from"))
        val to = fs.segments(a.need("to"))
        guardInternal(from)
        guardInternal(to)
        if (from.isEmpty() || to.isEmpty()) throw ToolError("Can't move the workspace root.")
        if (to.size > from.size && to.subList(0, from.size) == from) throw ToolError("Can't move a folder into itself.")
        val doc = fs.require(from)
        if (fs.find(to) != null) throw ToolError("\"${fs.display(to)}\" already exists.")
        val fromDir = fs.parentOf(from, create = false)
        val toDir = fs.parentOf(to, create = true)
        fs.move(doc, fromDir, toDir, to.last())
        val undoId = newId()
        undoStore.put(
            UndoRecord(undoId, workspace.id, "move", fs.display(to), existed = true, fromPath = fs.display(from)),
            null,
        )
        return ToolResult(
            output = "Moved ${fs.display(from)} to ${fs.display(to)}.",
            summary = "Moved ${fs.display(from)} → ${fs.display(to)}",
            diff = listOf(
                DiffLine(DiffLine.Kind.REMOVE, fs.display(from)),
                DiffLine(DiffLine.Kind.ADD, fs.display(to)),
            ),
            undoId = undoId,
        )
    }

    private fun deleteFile(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val segs = fs.segments(a.need("path"))
        if (segs.isEmpty()) throw ToolError("Can't delete the workspace root.")
        if (segs.first() == WorkspaceFs.TRASH) throw ToolError("Items in .trash can only be removed by you, not the agent.")
        val doc = fs.require(segs)
        val parent = fs.parentOf(segs, create = false)
        val trash = fs.trashDir()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val trashName = "${stamp}_${segs.last()}"
        fs.move(doc, parent, trash, trashName)
        val undoId = newId()
        undoStore.put(
            UndoRecord(
                undoId, workspace.id, "delete", fs.display(segs), existed = true,
                trashPath = WorkspaceFs.TRASH + "/" + trashName,
            ),
            null,
        )
        return ToolResult(
            output = "Moved ${fs.display(segs)} to ${WorkspaceFs.TRASH}/$trashName.",
            summary = "Deleted ${fs.display(segs)} (in .trash)",
            diff = listOf(DiffLine(DiffLine.Kind.REMOVE, fs.display(segs))),
            undoId = undoId,
        )
    }

    // ---------------------------------------------------------------- undo

    override suspend fun undo(undoId: String): String = withContext(Dispatchers.IO) {
        val (rec, backup) = undoStore.get(workspace.id, undoId) ?: throw ToolError("Nothing to undo; the record is gone.")
        val fs = WorkspaceFs(appContext, workspace)
        val segs = fs.segments(rec.path)
        val message = when (rec.action) {
            "write" -> if (rec.existed && backup != null) {
                val parent = fs.parentOf(segs, create = true)
                val doc = parent.findFile(segs.last()) ?: fs.createFile(parent, segs.last())
                fs.writeBytes(doc, backup)
                "Restored the previous ${fs.display(segs)}."
            } else {
                val doc = fs.find(segs)
                if (doc != null) {
                    val trashName = "undo-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + "_" + segs.last()
                    fs.move(doc, fs.parentOf(segs, create = false), fs.trashDir(), trashName)
                }
                "Removed the created file ${fs.display(segs)} (moved to .trash)."
            }
            "delete" -> {
                val trashSegs = fs.segments(rec.trashPath ?: throw ToolError("Trash location unknown."))
                val doc = fs.find(trashSegs) ?: throw ToolError("The item is no longer in .trash.")
                if (fs.find(segs) != null) throw ToolError("Something already exists at ${fs.display(segs)}.")
                fs.move(doc, fs.trashDir(), fs.parentOf(segs, create = true), segs.last())
                "Restored ${fs.display(segs)}."
            }
            "move" -> {
                val fromSegs = fs.segments(rec.fromPath ?: throw ToolError("Original location unknown."))
                val doc = fs.find(segs) ?: throw ToolError("${fs.display(segs)} is gone.")
                if (fs.find(fromSegs) != null) throw ToolError("Something already exists at ${fs.display(fromSegs)}.")
                fs.move(doc, fs.parentOf(segs, create = false), fs.parentOf(fromSegs, create = true), fromSegs.last())
                "Moved ${fs.display(segs)} back to ${fs.display(fromSegs)}."
            }
            else -> throw ToolError("Unknown change type.")
        }
        undoStore.remove(workspace.id, undoId)
        message
    }

    // ---------------------------------------------------------------- helpers

    private fun args(call: ModelEvent.ToolCall): JSONObject =
        runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrElse { JSONObject() }

    private fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key)

    private fun JSONObject.need(key: String): String =
        str(key) ?: throw ToolError("Missing required argument \"$key\".")

    /** The agent may read .trash but never write into it. */
    private fun guardInternal(segs: List<String>) {
        if (segs.firstOrNull() == WorkspaceFs.TRASH) throw ToolError("The .trash folder is managed by Aurora and can't be modified.")
    }

    private fun applyEdit(old: String, a: JSONObject): String {
        val find = a.need("old_string")
        val replace = a.need("new_string")
        if (find.isEmpty()) throw ToolError("old_string is empty. Use write_file to create or replace a whole file.")
        val count = countOccurrences(old, find)
        return when {
            count == 0 -> throw ToolError("old_string was not found. Read the file again and copy the text exactly.")
            count > 1 && !a.optBoolean("replace_all", false) ->
                throw ToolError("old_string matches $count places. Include more surrounding text, or set replace_all.")
            else -> old.replace(find, replace)
        }
    }

    private fun countOccurrences(text: String, find: String): Int {
        var count = 0
        var i = text.indexOf(find)
        while (i >= 0) {
            count++
            i = text.indexOf(find, i + find.length)
        }
        return count
    }

    private fun decode(bytes: ByteArray): String = bytes.toString(Charsets.UTF_8).replace("\r\n", "\n")

    private fun looksBinary(bytes: ByteArray): Boolean {
        val n = minOf(bytes.size, 8000)
        for (i in 0 until n) if (bytes[i] == 0.toByte()) return true
        return false
    }

    private companion object {
        const val MAX_LIST = 800
        const val MAX_READ_BYTES = 2_000_000
        const val MAX_SEARCH_BYTES = 1_000_000L
        const val MAX_SCAN_FILES = 4000
        const val MAX_HITS = 200
    }
}
