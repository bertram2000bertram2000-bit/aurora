package com.aurora.agent.tools

import com.aurora.agent.data.UndoRecord
import com.aurora.agent.data.UndoStore
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ToolResult
import com.aurora.agent.model.formatBytes
import com.aurora.agent.model.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLConnection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Files anywhere on the phone, outside the chat's folder. Reading is always allowed (it needs
 * Android's All files access); writing, editing and deleting always wait for the user's approval,
 * whatever the permission mode, and are blocked in Read-only. Changes can be undone.
 *
 * Paths can be absolute ("/storage/emulated/0/Download/a.txt"), start with "~" or "/sdcard" for the
 * phone's shared storage, or be relative to it ("Download/a.txt"). Aurora's own private data is off
 * limits, since it holds the API key vault.
 */
class DeviceTools(
    private val undoStore: UndoStore,
    /** Shared storage, usually /storage/emulated/0. */
    private val home: File,
    /** Folders the agent may never read or change (the app's own data). */
    private val privateDirs: List<File>,
    private val granted: () -> Boolean,
) : ToolRuntime {

    private val homeCanon: String by lazy { runCatching { home.canonicalPath }.getOrDefault(home.absolutePath) }
    private val privateCanon: List<String> by lazy { privateDirs.mapNotNull { runCatching { it.canonicalPath }.getOrNull() } }

    private fun pathProp(what: String) = prop(
        "string",
        "$what. Absolute (\"/storage/emulated/0/Download\"), or starting with ~ for the phone's shared storage " +
            "(\"~/Download\", \"~/DCIM/Camera\"), or relative to it (\"Documents/notes.txt\").",
    )

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "device_list",
            "List a folder anywhere on the phone (outside the chat's workspace too): Download, Documents, DCIM, " +
                "Pictures, Music, other apps' public folders, SD cards. Folders end with '/', files show size and date. " +
                "Always allowed; no approval needed. Output stops after 800 entries.",
            schema(
                "path" to pathProp("Folder to list. Default \"~\" (shared storage root)"),
                "depth" to prop("integer", "Levels to descend, 1 to 4. Default 1."),
                required = emptyList(),
            ),
        ),
        ToolSpec(
            "device_read",
            "Read a text file anywhere on the phone. Output lines start with a line number and a tab (not part of the " +
                "file). Up to 2000 lines by default; continue with start_line. Binary files are reported with size and " +
                "type. Always allowed; no approval needed.",
            schema(
                "path" to pathProp("File to read"),
                "start_line" to prop("integer", "First line to return, 1-based. Default 1."),
                "max_lines" to prop("integer", "Maximum lines to return, up to 5000. Default 2000."),
                required = listOf("path"),
            ),
        ),
        ToolSpec(
            "device_find",
            "Find files anywhere on the phone by name pattern (glob: * within a folder, ** across folders, ? one " +
                "character), e.g. \"**/*.pdf\" in \"~/Download\". Returns paths with sizes, up to 500. Always allowed.",
            schema(
                "pattern" to prop("string", "Glob pattern relative to path."),
                "path" to pathProp("Folder to search in. Default \"~\""),
                required = listOf("pattern"),
            ),
        ),
        ToolSpec(
            "device_search",
            "Search file names and text contents anywhere on the phone for a string (case-insensitive) or a regular " +
                "expression. Results: matching names, then 'path:line: text'. Skips binary files and files over 1 MB unless binary " +
                "is true: then it searches INSIDE binary files too (programs, .so libraries, databases), up to 100 MB each, and " +
                "reports 'path @0xOFFSET: text around the hit'. Narrow path for speed. Always allowed.",
            schema(
                "query" to prop("string", "Text to find, or a regular expression if regex is true."),
                "path" to pathProp("Folder to search in. Default \"~\""),
                "regex" to prop("boolean", "Treat query as a regular expression. Default false."),
                "binary" to prop("boolean", "Search inside binary files (strings and bytes), with hex offsets. Default false."),
                "run_in_background" to prop("boolean", "Run as a background job and return immediately with a job id."),
                "timeout_seconds" to prop("integer", "Time limit in seconds."),
                required = listOf("query"),
            ),
        ),
        ToolSpec(
            "device_write",
            "Create or replace a whole file anywhere on the phone, outside the workspace. ALWAYS waits for the user's " +
                "explicit approval (in every mode) and is blocked in Read-only. Only do this when the user asked for it. " +
                "For files in the workspace use write_file. The user can undo it.",
            schema(
                "path" to pathProp("File to write"),
                "content" to prop("string", "The complete new contents of the file."),
                required = listOf("path", "content"),
            ),
        ),
        ToolSpec(
            "device_edit",
            "Change part of a text file anywhere on the phone by replacing exact text (same rules as edit_file: " +
                "old_string must match exactly and be unique unless replace_all; several changes go in 'edits'). " +
                "ALWAYS waits for the user's explicit approval and is blocked in Read-only. The user can undo it.",
            JSONObject().put("type", "object").put(
                "properties",
                JSONObject()
                    .put("path", pathProp("File to edit"))
                    .put("old_string", prop("string", "Exact text currently in the file (single edit)."))
                    .put("new_string", prop("string", "Replacement text (single edit). May be empty."))
                    .put("replace_all", prop("boolean", "Replace every occurrence (single edit)."))
                    .put(
                        "edits",
                        JSONObject().put("type", "array").put("description", "Several edits, applied in order.").put(
                            "items",
                            JSONObject().put("type", "object").put(
                                "properties",
                                JSONObject()
                                    .put("old_string", prop("string", "Exact text to replace."))
                                    .put("new_string", prop("string", "Replacement text."))
                                    .put("replace_all", prop("boolean", "Replace every occurrence.")),
                            ).put("required", JSONArray().put("old_string").put("new_string")),
                        ),
                    ),
            ).put("required", JSONArray().put("path")),
        ),
        ToolSpec(
            "device_delete",
            "Delete a file or folder anywhere on the phone by moving it to a .aurora-trash folder, where it can be " +
                "restored. ALWAYS waits for the user's explicit approval and is blocked in Read-only. Only delete what " +
                "the user asked you to.",
            schema("path" to pathProp("File or folder to delete"), required = listOf("path")),
        ),
    )

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val a = args(call)
        val p = a.str("path")?.let { short(it) }
        return when (call.name) {
            "device_list" -> "Listing ${p ?: "~"}"
            "device_read" -> "Reading ${p ?: "file"}"
            "device_find" -> "Finding ${a.str("pattern").orEmpty()} in ${p ?: "~"}"
            "device_search" -> "Searching ${p ?: "~"} for \"${a.str("query").orEmpty()}\""
            "device_write" -> "Writing ${p ?: "file"} (outside workspace)"
            "device_edit" -> "Editing ${p ?: "file"} (outside workspace)"
            "device_delete" -> "Deleting ${p ?: "?"} (outside workspace)"
            else -> "Running ${call.name}"
        }
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> = withContext(Dispatchers.IO) {
        try {
            val a = args(call)
            val f = resolve(a.need("path"))
            val where = DiffLine(DiffLine.Kind.GAP, "Outside the workspace: ${display(f)}")
            when (call.name) {
                "device_write" -> {
                    val old = if (f.isFile) decode(readLimited(f, MAX_EDIT_BYTES)) else ""
                    listOf(where) + lineDiff(old, a.need("content"))
                }
                "device_edit" -> {
                    val old = decode(readLimited(requireFile(f), MAX_EDIT_BYTES))
                    listOf(where) + lineDiff(old, TextEdits.apply(old, a))
                }
                "device_delete" -> listOf(
                    where,
                    DiffLine(DiffLine.Kind.REMOVE, display(f) + if (f.isDirectory) "/ (folder)" else " (${formatBytes(f.length())})"),
                    DiffLine(DiffLine.Kind.GAP, "Moved to .aurora-trash, restorable with Undo"),
                )
                else -> emptyList()
            }
        } catch (e: Exception) {
            listOf(DiffLine(DiffLine.Kind.GAP, "Preview unavailable: ${e.message}"))
        }
    }

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult {
        val a = args(call)
        return try {
            val work = {
                when (call.name) {
                    "device_list" -> list(a)
                    "device_read" -> read(a)
                    "device_find" -> find(a)
                    "device_search" -> search(a)
                    "device_write" -> write(a)
                    "device_edit" -> edit(a)
                    "device_delete" -> delete(a)
                    else -> throw ToolError("Unknown tool \"${call.name}\".")
                }
            }
            // Stop (or the time limit) interrupts a read or search at once, so its background threads quit instead of
            // grinding on. Writes are never interrupted: a half-written file is worse than a late one.
            if (call.name in READ_ONLY_TOOLS) runInterruptible(Dispatchers.IO, work) else withContext(Dispatchers.IO) { work() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ToolError) {
            ToolResult(output = "Error: ${e.message}", isError = true, summary = e.message?.take(80) ?: "Failed")
        } catch (e: SecurityException) {
            ToolResult(output = "Error: Android refused access (${e.message}). $NEED_ACCESS", isError = true, summary = "Access refused")
        } catch (e: Exception) {
            ToolResult(output = "Error: ${e.message ?: e.javaClass.simpleName}", isError = true, summary = "Failed")
        }
    }

    // ---------------------------------------------------------------- paths

    /** The file a path means, refusing Aurora's private data and checking that it may be read. */
    internal fun resolve(path: String): File {
        val p = path.trim().replace('\\', '/')
        if (p.contains("://")) throw ToolError("Give a file path, not a URL.")
        val raw = when {
            p.isEmpty() || p == "~" || p == "." -> home
            p.startsWith("~/") -> File(home, p.removePrefix("~/"))
            p == "/sdcard" || p == "/storage/self/primary" -> home
            p.startsWith("/sdcard/") -> File(home, p.removePrefix("/sdcard/"))
            p.startsWith("/storage/self/primary/") -> File(home, p.removePrefix("/storage/self/primary/"))
            p.startsWith("/") -> File(p)
            else -> File(home, p)
        }
        val canon = runCatching { raw.canonicalPath }.getOrDefault(raw.absolutePath)
        if (privateCanon.any { canon == it || canon.startsWith("$it/") }) {
            throw ToolError("That's Aurora's private app data (it holds the key vault), which the agent can't access.")
        }
        val f = File(canon)
        if (onSharedStorage(canon) && !granted()) throw ToolError(NEED_ACCESS)
        return f
    }

    private fun onSharedStorage(canon: String): Boolean =
        canon == homeCanon || canon.startsWith("$homeCanon/") || canon.startsWith("/storage/") || canon.startsWith("/mnt/")

    /** "~/Download/a.txt" for shared storage, the absolute path elsewhere. */
    internal fun display(f: File): String {
        val c = f.path
        return when {
            c == homeCanon -> "~"
            c.startsWith("$homeCanon/") -> "~/" + c.removePrefix("$homeCanon/")
            else -> c
        }
    }

    private fun short(path: String): String = runCatching { display(resolve(path)) }.getOrDefault(path)

    private fun requireFile(f: File): File {
        if (!f.exists()) throw ToolError("\"${display(f)}\" doesn't exist.")
        if (f.isDirectory) throw ToolError("\"${display(f)}\" is a folder.")
        if (!f.canRead()) throw ToolError("\"${display(f)}\" can't be read (Android doesn't let apps into it).")
        return f
    }

    private fun requireDir(f: File): File {
        if (!f.exists()) throw ToolError("\"${display(f)}\" doesn't exist.")
        if (!f.isDirectory) throw ToolError("\"${display(f)}\" is a file. Use device_read.")
        if (f.listFiles() == null) throw ToolError("\"${display(f)}\" can't be listed (Android doesn't let apps into it).")
        return f
    }

    // ---------------------------------------------------------------- read

    private fun list(a: JSONObject): ToolResult {
        val dir = requireDir(resolve(a.str("path") ?: "~"))
        val depth = a.optInt("depth", 1).coerceIn(1, 4)
        val lines = ArrayList<String>()
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        fun walk(d: File, prefix: String, level: Int) {
            val kids = d.listFiles() ?: return
            kids.sortWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
            for (c in kids) {
                if (lines.size >= MAX_LIST) return
                if (c.isDirectory) {
                    lines += "$prefix${c.name}/"
                    if (level < depth && c.name !in WorkspaceFs.SKIP_DIRS && c.name != TRASH) walk(c, "$prefix${c.name}/", level + 1)
                } else {
                    lines += "$prefix${c.name}  (${formatBytes(c.length())}, ${date.format(Date(c.lastModified()))})"
                }
            }
        }
        walk(dir, "", 1)
        val head = "Folder ${display(dir)}:\n"
        val out = if (lines.isEmpty()) head + "(empty folder)" else head + lines.joinToString("\n") +
            (if (lines.size >= MAX_LIST) "\n… stopped after $MAX_LIST entries" else "")
        return ToolResult(output = out, summary = "Listed ${lines.size} entries in ${display(dir)}")
    }

    private fun read(a: JSONObject): ToolResult {
        val f = requireFile(resolve(a.need("path")))
        val bytes = readLimited(f, MAX_READ_BYTES)
        if (looksBinary(bytes)) {
            val type = URLConnection.guessContentTypeFromName(f.name) ?: "binary"
            throw ToolError("\"${display(f)}\" is a binary file (${formatBytes(f.length())}, $type).")
        }
        val all = decode(bytes).split("\n")
        val start = a.optInt("start_line", 1).coerceAtLeast(1)
        val max = a.optInt("max_lines", 2000).coerceIn(1, 5000)
        if (start > all.size) throw ToolError("The file has only ${all.size} lines.")
        val end = (start - 1 + max).coerceAtMost(all.size)
        val body = StringBuilder()
        for (i in start - 1 until end) body.append(String.format(Locale.US, "%6d\t", i + 1)).append(all[i]).append('\n')
        if (end < all.size) body.append("… ${all.size - end} more lines. Use start_line=${end + 1} to continue.\n")
        if (f.length() > MAX_READ_BYTES) body.append("… file is ${formatBytes(f.length())}; only the first ${formatBytes(MAX_READ_BYTES.toLong())} were read.\n")
        return ToolResult(output = body.toString(), summary = "Read ${display(f)} (lines $start–$end of ${all.size})")
    }

    private fun find(a: JSONObject): ToolResult {
        val pattern = a.need("pattern").trim().removePrefix("./")
        val regex = WorkspaceTools.globToRegex(pattern)
        val dir = requireDir(resolve(a.str("path") ?: "~"))
        val base = display(dir).let { if (it.endsWith("/")) it else "$it/" }
        val hits = DirectFiles.walk(dir, MAX_SCAN_FILES * 4).filter { regex.matches(it.path) }.take(MAX_FIND)
            .map { "$base${it.path}  (${formatBytes(it.size)})" }
        val out = if (hits.isEmpty()) "No files match \"$pattern\" in ${display(dir)}." else hits.joinToString("\n") +
            if (hits.size >= MAX_FIND) "\n… stopped at $MAX_FIND results" else ""
        return ToolResult(output = out, summary = "${hits.size} files match $pattern in ${display(dir)}")
    }

    private fun search(a: JSONObject): ToolResult {
        val query = a.need("query")
        if (query.isBlank()) throw ToolError("query is empty.")
        val regex = if (a.optBoolean("regex", false)) {
            try {
                Regex(query, setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
            } catch (e: Exception) {
                throw ToolError("Invalid regex: ${e.message}")
            }
        } else {
            null
        }
        val dir = requireDir(resolve(a.str("path") ?: "~"))
        val prefix = display(dir).let { if (it.endsWith("/")) it else "$it/" }
        val started = System.currentTimeMillis()
        val files = DirectFiles.walk(dir, MAX_SCAN_FILES)
        val r = if (a.optBoolean("binary", false)) {
            ParallelSearch.runBinary(files, query, regex, MAX_BINARY_BYTES, MAX_HITS, prefix)
        } else {
            ParallelSearch.run(files, query, regex, MAX_SEARCH_BYTES, MAX_HITS, prefix)
        }
        val sb = StringBuilder()
        if (r.nameHits.isNotEmpty()) sb.append("File names:\n").append(r.nameHits.take(MAX_HITS).joinToString("\n")).append("\n\n")
        if (r.lineHits.isNotEmpty()) sb.append("Contents:\n").append(r.lineHits.joinToString("\n"))
        if (sb.isEmpty()) sb.append("No matches in ${r.scanned} files.")
        if (r.stoppedEarly) sb.append("\n… stopped at $MAX_HITS hits; narrow the search.")
        if (files.size >= MAX_SCAN_FILES) sb.append("\n… only the first $MAX_SCAN_FILES files were searched; pass a narrower path.")
        val ms = System.currentTimeMillis() - started
        return ToolResult(output = sb.toString().trim(), summary = "${r.nameHits.size + r.lineHits.size} matches for \"$query\" · ${r.scanned} files · $ms ms")
    }

    // ---------------------------------------------------------------- changes (always approved by the user)

    private fun write(a: JSONObject): ToolResult {
        val f = resolve(a.need("path"))
        val content = a.need("content")
        if (f.isDirectory) throw ToolError("\"${display(f)}\" is a folder.")
        guardTrash(f)
        val previous = if (f.exists()) backupOf(f) else null
        val bytes = content.toByteArray(Charsets.UTF_8)
        val undoId = UNDO_PREFIX + newId()
        undoStore.put(UndoRecord(undoId, UNDO_SCOPE, "write", f.path, existed = previous != null,
            afterHash = UndoStore.hash(bytes), applied = false), previous)
        f.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw ToolError("Couldn't create the folder ${display(it)}.") }
        try {
            atomicReplace(f, bytes)
        } catch (e: Exception) {
            throw ToolError("Couldn't write ${display(f)}: ${e.message}")
        }
        undoStore.markApplied(UNDO_SCOPE, undoId)
        val diff = lineDiff(previous?.let { decode(it) }.orEmpty(), content)
        val verb = if (previous == null) "Created" else "Wrote"
        return ToolResult(
            output = "$verb ${display(f)} (${content.length} characters).",
            summary = "$verb ${display(f)} ${diffStats(diff)}",
            diff = diff,
            undoId = undoId,
        )
    }

    private fun edit(a: JSONObject): ToolResult {
        val f = requireFile(resolve(a.need("path")))
        guardTrash(f)
        val previous = backupOf(f)
        val old = decode(previous)
        val updated = TextEdits.apply(old, a)
        if (updated == old) throw ToolError("The edit changes nothing (new text equals old text).")
        val bytes = updated.toByteArray(Charsets.UTF_8)
        val undoId = UNDO_PREFIX + newId()
        undoStore.put(UndoRecord(undoId, UNDO_SCOPE, "write", f.path, existed = true,
            afterHash = UndoStore.hash(bytes), applied = false), previous)
        try {
            atomicReplace(f, bytes)
        } catch (e: Exception) {
            throw ToolError("Couldn't write ${display(f)}: ${e.message}")
        }
        undoStore.markApplied(UNDO_SCOPE, undoId)
        val diff = lineDiff(old, updated)
        return ToolResult(output = "Edited ${display(f)}.", summary = "Edited ${display(f)} ${diffStats(diff)}", diff = diff, undoId = undoId)
    }

    private fun delete(a: JSONObject): ToolResult {
        val f = resolve(a.need("path"))
        if (!f.exists()) throw ToolError("\"${display(f)}\" doesn't exist.")
        if (f.path == homeCanon || f.parentFile == null) throw ToolError("Refusing to delete a storage root.")
        guardTrash(f)
        val target = trashTarget(f)
        val undoId = UNDO_PREFIX + newId()
        undoStore.put(UndoRecord(undoId, UNDO_SCOPE, "delete", f.path, existed = true, trashPath = target.path, applied = false), null)
        if (!f.renameTo(target)) throw ToolError("Couldn't move ${display(f)} to the trash (Android refused).")
        undoStore.markApplied(UNDO_SCOPE, undoId)
        return ToolResult(
            output = "Moved ${display(f)} to ${display(target)}. The user can restore it with Undo.",
            summary = "Deleted ${display(f)} (in .aurora-trash)",
            diff = listOf(DiffLine(DiffLine.Kind.REMOVE, display(f))),
            undoId = undoId,
        )
    }

    /** Where a deleted item goes: shared storage's trash, or a trash next to it on other volumes. */
    private fun trashTarget(f: File): File {
        val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + "_" + newId() + "_" + f.name
        val dir = if (f.path.startsWith("$homeCanon/")) File(homeCanon, TRASH) else File(f.parentFile, TRASH)
        if (!dir.exists() && !dir.mkdirs()) throw ToolError("Couldn't create ${display(dir)}.")
        return File(dir, name)
    }

    private fun guardTrash(f: File) {
        if (f.path.split('/').contains(TRASH)) throw ToolError("The .aurora-trash folder is managed by Aurora; only the user removes things from it.")
    }

    private fun backupOf(f: File): ByteArray {
        if (f.length() > MAX_BACKUP_BYTES) throw ToolError("\"${display(f)}\" is ${formatBytes(f.length())}, too large to change safely (no undo copy).")
        return try {
            f.readBytes()
        } catch (e: Exception) {
            throw ToolError("Couldn't read ${display(f)}: ${e.message}")
        }
    }

    override suspend fun undo(undoId: String): String = withContext(Dispatchers.IO) {
        val (rec, backup) = undoStore.get(UNDO_SCOPE, undoId) ?: throw ToolError("Nothing to undo; the record is gone.")
        val f = File(rec.path)
        if (rec.action == "write") {
            if (rec.existed && backup == null) throw ToolError("The backup bytes are missing; refusing to remove the original file.")
            if (rec.afterHash != null && f.exists()) {
                if (!f.isFile) throw ToolError("A folder replaced this file; backup retained.")
                val hash = UndoStore.hash(backupOf(f))
                val original = if (!rec.applied && backup != null) UndoStore.hash(backup) else null
                if (hash != rec.afterHash && hash != original) throw ToolError("This file changed after the saved edit, or a write was interrupted. Backup retained; inspect before restoring.")
            }
        }
        val message = when (rec.action) {
            "write" -> if (rec.existed && backup != null) {
                f.parentFile?.mkdirs()
                atomicReplace(f, backup)
                "Restored the previous ${display(f)}."
            } else {
                if (f.exists()) {
                    val t = trashTarget(f)
                    if (!f.renameTo(t)) throw ToolError("Couldn't remove ${display(f)}.")
                }
                "Removed the created file ${display(f)} (moved to .aurora-trash)."
            }
            "delete" -> {
                val t = File(rec.trashPath ?: throw ToolError("Trash location unknown."))
                if (!t.exists()) throw ToolError("The item is no longer in .aurora-trash.")
                if (f.exists()) throw ToolError("Something already exists at ${display(f)}.")
                f.parentFile?.mkdirs()
                if (!t.renameTo(f)) throw ToolError("Couldn't move it back.")
                "Restored ${display(f)}."
            }
            else -> throw ToolError("Unknown change type.")
        }
        undoStore.remove(UNDO_SCOPE, undoId)
        message
    }

    /** Same-directory replacement avoids truncating the original if writing is interrupted. */
    private fun atomicReplace(file: File, bytes: ByteArray) {
        val parent = file.parentFile ?: throw ToolError("Can't replace a storage root.")
        val temp = File(parent, ".aurora-write-${newId()}.tmp")
        try {
            java.io.FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            if (!temp.renameTo(file)) throw ToolError("Atomic replacement refused by Android; original file was kept.")
        } finally { temp.delete() }
    }

    // ---------------------------------------------------------------- helpers

    private fun readLimited(f: File, max: Int): ByteArray = f.inputStream().use { input ->
        val buf = ByteArray(minOf(f.length(), max.toLong()).toInt().coerceAtLeast(0))
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        if (n == buf.size) buf else buf.copyOf(n)
    }

    private fun args(call: ModelEvent.ToolCall): JSONObject =
        runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrElse { JSONObject() }

    private fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key)

    private fun JSONObject.need(key: String): String = str(key) ?: throw ToolError("Missing required argument \"$key\".")

    private fun decode(bytes: ByteArray): String = bytes.toString(Charsets.UTF_8).replace("\r\n", "\n")

    private fun looksBinary(bytes: ByteArray): Boolean {
        val n = minOf(bytes.size, 8000)
        for (i in 0 until n) if (bytes[i] == 0.toByte()) return true
        return false
    }

    companion object {
        /** Tools that only read: safe to interrupt when the user presses Stop. */
        private val READ_ONLY_TOOLS = setOf("device_list", "device_read", "device_find", "device_search")
        const val UNDO_PREFIX = "dev-"
        const val UNDO_SCOPE = "device"
        const val TRASH = ".aurora-trash"
        const val NEED_ACCESS = "Reading files outside the workspace needs Android's \"All files access\" for Aurora. " +
            "Tell the user to turn it on in Aurora → Settings → Tools & terminal → All files access, then try again."

        /** Workspace tool → device tool for read calls given a path outside the workspace. */
        val READ_EQUIVALENT = mapOf(
            "list_dir" to "device_list",
            "read_file" to "device_read",
            "find_files" to "device_find",
            "search_files" to "device_search",
        )

        /** True for paths that point outside any workspace (absolute or home-relative). */
        fun isDevicePath(path: String?): Boolean {
            val p = path?.trim()?.replace('\\', '/') ?: return false
            return p.startsWith("/") || p == "~" || p.startsWith("~/")
        }

        private const val MAX_LIST = 800
        private const val MAX_FIND = 500
        private const val MAX_READ_BYTES = 2_000_000
        private const val MAX_EDIT_BYTES = 2_000_000
        private const val MAX_BACKUP_BYTES = 25L * 1024 * 1024
        private const val MAX_SEARCH_BYTES = 1_000_000L
        private const val MAX_BINARY_BYTES = 100_000_000L
        private const val MAX_SCAN_FILES = 20_000
        private const val MAX_HITS = 200
    }
}
