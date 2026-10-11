package com.aurora.agent.tools

import android.content.Context
import com.aurora.agent.data.Settings
import com.aurora.agent.data.UndoRecord
import com.aurora.agent.data.UndoStore
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import com.aurora.agent.model.Workspace
import com.aurora.agent.model.formatBytes
import com.aurora.agent.model.newId
import com.aurora.agent.provider.USER_AGENT
import com.aurora.agent.safety.CheckpointScripts
import com.aurora.agent.safety.ExecSafety
import com.aurora.agent.service.TermuxJobs
import com.aurora.agent.service.TermuxRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The agent's tools over one workspace folder: files (fast, sandboxed, undoable), web fetch,
 * a Termux terminal, background jobs and subagents.
 */
class WorkspaceTools(
    context: Context,
    private val workspace: Workspace,
    private val undoStore: UndoStore,
    private val jobs: JobRegistry,
    private val settings: () -> Settings,
    private val launcher: SubagentLauncher?,
    private val chatId: String,
    /** Handles read calls whose path points outside the workspace, so the agent can always read. */
    private val device: DeviceTools? = null,
) : ToolRuntime {

    private val appContext = context.applicationContext
    private val safety by lazy { ExecSafety(appContext, chatId) }
    private val durable by lazy { DurableCommand(appContext, safety) }

    override suspend fun resumeJob(callId: String): ToolResult? = durable.resume(TermuxJobs.name(chatId, callId))

    private fun bgProp() = prop("boolean", "Run as a background job and return immediately with a job id. Check it later with job_output.")
    private fun timeoutProp() = prop("integer", "Time limit in seconds. Defaults come from the user's settings.")

    /**
     * Tool definitions. Their text and order never change within a chat, so providers can cache
     * them as part of the prompt prefix.
     */
    override val specs: List<ToolSpec> = buildList {
        add(
            ToolSpec(
                "list_dir",
                "List a folder in the workspace. Folders end with '/', files show their size. " +
                    "Use depth 2 or 3 for an overview of a project in one call. " +
                    "The folders .git, node_modules, build, .gradle, .idea and .trash are shown but not descended into. " +
                    "Output stops after 800 entries.",
                schema(
                    "path" to prop("string", "Folder relative to the workspace root. Default \".\" (the root)."),
                    "depth" to prop("integer", "Levels to descend, 1 to 4. Default 1."),
                    required = emptyList(),
                ),
            ),
        )
        add(
            ToolSpec(
                "read_file",
                "Read a text file. Every output line starts with its line number and a tab; that prefix is not part " +
                    "of the file and must never be copied into edit_file. Returns up to 2000 lines by default; continue " +
                    "with start_line. Binary files are rejected with their size and type. Read a file before editing it. " +
                    "Read several files in the same turn when you need them all; calls run in parallel.",
                schema(
                    "path" to prop("string", "File path relative to the workspace root, e.g. \"src/main.kt\"."),
                    "start_line" to prop("integer", "First line to return, 1-based. Default 1."),
                    "max_lines" to prop("integer", "Maximum lines to return, up to 5000. Default 2000."),
                    required = listOf("path"),
                ),
            ),
        )
        add(
            ToolSpec(
                "find_files",
                "Find files by name pattern. Glob syntax: * matches within a folder, ** across folders, ? one character. " +
                    "Examples: \"**/*.kt\", \"src/**/test_*.py\", \"*.md\". Returns paths with sizes, up to 500. Fast: only lists folders.",
                schema(
                    "pattern" to prop("string", "Glob pattern relative to path."),
                    "path" to prop("string", "Folder to search in. Default \".\"."),
                    required = listOf("pattern"),
                ),
            ),
        )
        add(
            ToolSpec(
                "search_files",
                "Search file names and the text of every file for a string (case-insensitive) or a regular expression. " +
                    "Results list matching names first, then content hits as 'path:line: text'. Skips binary files, " +
                    "files over 1 MB, and .git, node_modules, build, .gradle, .idea, .trash. Stops after 200 hits or 4000 " +
                    "files. Prefer this over opening many files to find something. With binary true it searches INSIDE binary files " +
                    "too (programs, .so libraries, databases), up to 100 MB each, and reports 'path @0xOFFSET: text around the hit'.",
                schema(
                    "query" to prop("string", "Text to find, or a regular expression if regex is true."),
                    "path" to prop("string", "Folder to search in. Default \".\"."),
                    "regex" to prop("boolean", "Treat query as a regular expression. Default false."),
                    "binary" to prop("boolean", "Search inside binary files (strings and bytes), with hex offsets. Default false."),
                    "run_in_background" to bgProp(),
                    "timeout_seconds" to timeoutProp(),
                    required = listOf("query"),
                ),
            ),
        )
        add(
            ToolSpec(
                "write_file",
                "Create a new file, or replace a file's entire contents. Missing parent folders are created. " +
                    "The content becomes the whole file; nothing is merged. To change part of a file use edit_file. " +
                    "May wait for the user's approval. The user can undo it.",
                schema(
                    "path" to prop("string", "File path relative to the workspace root."),
                    "content" to prop("string", "The complete new contents of the file."),
                    required = listOf("path", "content"),
                ),
            ),
        )
        add(
            ToolSpec(
                "edit_file",
                "Change part of an existing file by replacing exact text. old_string must match the current text " +
                    "exactly (whitespace and indentation included, no line-number prefixes) and occur exactly once unless " +
                    "replace_all is true; include 2-3 surrounding lines to make it unique. For several changes to one " +
                    "file, pass them all in 'edits' in a single call; they apply in order. If text isn't found, read the " +
                    "file again. May wait for the user's approval. The user can undo it.",
                JSONObject().put("type", "object").put(
                    "properties",
                    JSONObject()
                        .put("path", prop("string", "File path relative to the workspace root."))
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
        )
        add(
            ToolSpec(
                "move_file",
                "Move or rename a file or folder inside the workspace. Fails if the destination exists. " +
                    "Missing parent folders are created. Usually waits for approval. The user can undo it.",
                schema(
                    "from" to prop("string", "Current path."),
                    "to" to prop("string", "New path."),
                    required = listOf("from", "to"),
                ),
            ),
        )
        add(
            ToolSpec(
                "delete_file",
                "Delete a file or folder by moving it into the workspace's .trash folder, where the user can restore it. " +
                    "Only delete what the user asked for, or files you created by mistake. Usually waits for approval.",
                schema("path" to prop("string", "Path to delete."), required = listOf("path")),
            ),
        )
        add(
            ToolSpec(
                "run_command",
                "Run a shell command in the user's Termux (bash) with the workspace folder as the working directory. " +
                    "This is a full shell: Python, pip, git, curl, ffmpeg and anything installed in Termux are available; install more with " +
                    "'pkg install -y' or 'pip install'. Write and run your own scripts, build tools, process data, automate the phone " +
                    "(termux-api, am, pm, settings) and combine them as creatively as the task needs. Returns the exit code, stdout and " +
                    "stderr (long output is truncated). Long tasks: set run_in_background and check with job_output. " +
                    "SAFETY NET: before a command that changes files, Aurora saves the places it will change (the working folder, and " +
                    "any paths in backup_paths) so the user can undo it. Some actions never run (AUR-B codes); risky ones are refused " +
                    "with a NOTICE (AUR-A codes) until you acknowledge them with a reason, and then the user approves each one. " +
                    "Usually waits for the user's approval.",
                schema(
                    "command" to prop("string", "The bash command to run, e.g. \"python3 analyze.py data.csv\"."),
                    "run_in_background" to bgProp(),
                    "timeout_seconds" to timeoutProp(),
                    *ExecSafety.extraProps(),
                    required = listOf("command"),
                ),
            ),
        )
        add(
            ToolSpec(
                "web_fetch",
                "Download a web page or text file over HTTP(S) and return its text (HTML is converted to readable text, " +
                    "up to 60,000 characters). Use it for documentation, APIs and references. Never put private data " +
                    "from the workspace into the URL. May wait for the user's approval.",
                schema(
                    "url" to prop("string", "Full http:// or https:// URL."),
                    "run_in_background" to bgProp(),
                    "timeout_seconds" to timeoutProp(),
                    required = listOf("url"),
                ),
            ),
        )
        add(
            ToolSpec(
                "job_output",
                "Check a background job: its state, and its full result once finished. Set wait_seconds to wait up to " +
                    "60 seconds for it to finish instead of polling repeatedly.",
                schema(
                    "job_id" to prop("string", "The job id returned when the job started."),
                    "wait_seconds" to prop("integer", "Wait up to this long (max 60) for the job to finish. Default 0."),
                    required = listOf("job_id"),
                ),
            ),
        )
        add(
            ToolSpec(
                "stop_job",
                "Stop a running background job.",
                schema("job_id" to prop("string", "The job id."), required = listOf("job_id")),
            ),
        )
        add(ToolSpec("list_jobs", "List this chat's background jobs with their state.", schema(required = emptyList())))
        if (launcher != null) {
            add(
                ToolSpec(
                    "spawn_agent",
                    "Delegate a self-contained task to a subagent: a separate agent with the same folder, tools and " +
                        "permissions, and its own fresh context. It works until done and returns its final report. " +
                        "Use it for independent parts of a larger job (research one module, write one set of tests) " +
                        "or to keep your own context small. Give it everything it needs in 'task': it can't see this " +
                        "conversation. Several subagents can run at once with run_in_background.",
                    schema(
                        "task" to prop("string", "Complete, standalone instructions and the expected result."),
                        "model" to prop("string", "Optional model id to use instead of the default subagent model."),
                        "run_in_background" to bgProp(),
                        "timeout_seconds" to timeoutProp(),
                        required = listOf("task"),
                    ),
                ),
            )
        }
    }

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val a = args(call)
        return when (call.name) {
            "list_dir" -> "Listing ${a.str("path") ?: "."}"
            "read_file" -> "Reading ${a.str("path") ?: "file"}"
            "find_files" -> "Finding ${a.str("pattern").orEmpty()}"
            "search_files" -> "Searching for \"${a.str("query").orEmpty()}\""
            "write_file" -> "Writing ${a.str("path") ?: "file"}"
            "edit_file" -> "Editing ${a.str("path") ?: "file"}"
            "move_file" -> "Moving ${a.str("from") ?: "?"} → ${a.str("to") ?: "?"}"
            "delete_file" -> "Deleting ${a.str("path") ?: "?"}"
            "run_command" -> "$ " + a.str("command").orEmpty().lineSequence().firstOrNull().orEmpty().take(80)
            "web_fetch" -> "Fetching ${a.str("url").orEmpty().take(80)}"
            "job_output" -> "Checking job ${a.str("job_id").orEmpty()}"
            "stop_job" -> "Stopping job ${a.str("job_id").orEmpty()}"
            "list_jobs" -> "Listing jobs"
            "spawn_agent" -> "Subagent: " + a.str("task").orEmpty().take(70)
            else -> "Running ${call.name}"
        }
    }

    override fun gate(call: ModelEvent.ToolCall, mode: PermissionMode): GateDecision? {
        if (call.name != "run_command") return null
        val a = args(call)
        val command = a.optString("command")
        if (command.isBlank()) return null
        return safety.gate(command, WorkspaceFs.realPathOf(workspace.treeUri), safety.opts(a), mode)
    }

    override suspend fun precheck(call: ModelEvent.ToolCall): String? {
        if (call.name != "run_command") return null
        val a = args(call)
        val command = a.optString("command")
        if (command.isBlank()) return null
        return safety.precheck(command, WorkspaceFs.realPathOf(workspace.treeUri), safety.opts(a))
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> = withContext(Dispatchers.IO) {
        try {
            val a = args(call)
            when (call.name) {
                "write_file" -> {
                    val fs = WorkspaceFs(appContext, workspace)
                    val segs = fs.segments(a.need("path"))
                    val old = fs.find(segs)?.takeIf { it.isFile }?.let { decode(fs.readBytes(it)) }.orEmpty()
                    lineDiff(old, a.need("content"))
                }
                "edit_file" -> {
                    val fs = WorkspaceFs(appContext, workspace)
                    val segs = fs.segments(a.need("path"))
                    val old = decode(fs.readBytes(fs.require(segs)))
                    lineDiff(old, applyEdits(old, a))
                }
                "delete_file" -> {
                    val fs = WorkspaceFs(appContext, workspace)
                    listOf(
                        DiffLine(DiffLine.Kind.REMOVE, fs.display(fs.segments(a.need("path")))),
                        DiffLine(DiffLine.Kind.GAP, "Moved to .trash, restorable with Undo"),
                    )
                }
                "move_file" -> {
                    val fs = WorkspaceFs(appContext, workspace)
                    listOf(
                        DiffLine(DiffLine.Kind.REMOVE, fs.display(fs.segments(a.need("from")))),
                        DiffLine(DiffLine.Kind.ADD, fs.display(fs.segments(a.need("to")))),
                    )
                }
                "run_command" -> {
                    val dir = WorkspaceFs.realPathOf(workspace.treeUri) ?: TermuxRunner.HOME
                    val command = a.need("command")
                    listOf(DiffLine(DiffLine.Kind.GAP, "Runs in Termux, in $dir")) +
                        command.lines().map { DiffLine(DiffLine.Kind.ADD, it) } +
                        safety.previewLines(command, dir, safety.opts(a))
                }
                "web_fetch" -> listOf(DiffLine(DiffLine.Kind.GAP, "GET " + a.need("url")))
                else -> emptyList()
            }
        } catch (e: Exception) {
            listOf(DiffLine(DiffLine.Kind.GAP, "Preview unavailable: ${e.message}"))
        }
    }

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult {
        val a = args(call)
        // Reading is always allowed anywhere: absolute and ~ paths go to the device tools.
        DeviceTools.READ_EQUIVALENT[call.name]?.let { other ->
            if (device != null && DeviceTools.isDevicePath(a.str("path"))) return device.execute(call.copy(name = other))
        }
        return try {
            when (call.name) {
                "run_command" -> runCommand(a, call)
                "job_output" -> jobOutput(a)
                "stop_job" -> stopJob(a)
                "list_jobs" -> listJobs()
                "spawn_agent" -> {
                    val l = launcher ?: throw ToolError("Subagents are turned off in Settings.")
                    l.runSubagent(chatId, call.id, a.need("task"), a.str("model"))
                }
                "web_fetch" -> withContext(Dispatchers.IO) { webFetch(a) }
                else -> {
                    val work = {
                        val fs = WorkspaceFs(appContext, workspace)
                        when (call.name) {
                            "list_dir" -> listDir(fs, a)
                            "read_file" -> readFile(fs, a)
                            "find_files" -> findFiles(fs, a)
                            "search_files" -> search(fs, a)
                            "write_file" -> writeFile(fs, a)
                            "edit_file" -> editFile(fs, a)
                            "move_file" -> moveFile(fs, a)
                            "delete_file" -> deleteFile(fs, a)
                            else -> throw ToolError("Unknown tool \"${call.name}\".")
                        }
                    }
                    // Stop (or the time limit) interrupts a read or search at once, so its background threads quit
                    // instead of grinding on. Writes are never interrupted: a half-written file is worse than a late one.
                    if (call.name in READ_ONLY_TOOLS) runInterruptible(Dispatchers.IO, work) else withContext(Dispatchers.IO) { work() }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ToolError) {
            ToolResult(output = "Error: ${e.message}", isError = true, summary = e.message ?: "Failed")
        } catch (e: SecurityException) {
            ToolResult(output = "Error: access to the workspace folder was revoked.", isError = true, summary = "Folder access revoked")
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
        fun walk(d: Node, prefix: String, level: Int) {
            // Lower-case each name once (not on every comparison); the exact name settles ties so the order is stable.
            val kids = fs.children(d).map { it to it.name.lowercase() }
                .sortedWith(compareBy({ !it.first.isDirectory }, { it.second }, { it.first.name }))
                .map { it.first }
            for (c in kids) {
                if (lines.size >= MAX_LIST) return
                if (c.isDirectory) {
                    lines += "$prefix${c.name}/"
                    if (level < depth && c.name !in WorkspaceFs.SKIP_DIRS) walk(c, "$prefix${c.name}/", level + 1)
                } else {
                    lines += "$prefix${c.name}  (${formatBytes(c.size)})"
                }
            }
        }
        walk(dir, "", 1)
        val out = if (lines.isEmpty()) {
            "(empty folder)"
        } else {
            lines.joinToString("\n") + (if (lines.size >= MAX_LIST) "\n… stopped after $MAX_LIST entries" else "")
        }
        return ToolResult(output = out, summary = "Listed ${lines.size} entries in ${fs.display(segs)}" + fastTag(fs))
    }

    private fun readFile(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val segs = fs.segments(a.need("path"))
        val doc = fs.require(segs)
        if (doc.isDirectory) throw ToolError("\"${fs.display(segs)}\" is a folder. Use list_dir.")
        val bytes = fs.readBytes(doc, MAX_READ_BYTES)
        if (looksBinary(bytes)) throw ToolError("\"${fs.display(segs)}\" is a binary file (${formatBytes(doc.size)}, ${doc.mime}).")
        val all = decode(bytes).split("\n")
        val start = a.optInt("start_line", 1).coerceAtLeast(1)
        val max = a.optInt("max_lines", 2000).coerceIn(1, 5000)
        if (start > all.size) throw ToolError("The file has only ${all.size} lines.")
        val end = (start - 1 + max).coerceAtMost(all.size)
        val body = StringBuilder()
        for (i in start - 1 until end) {
            // Right-aligned line number; String.format per line is slow on a phone for a 2,000-line read.
            val n = (i + 1).toString()
            for (pad in n.length until 6) body.append(' ')
            body.append(n).append('\t').append(all[i]).append('\n')
        }
        if (end < all.size) body.append("… ${all.size - end} more lines. Use start_line=${end + 1} to continue.\n")
        if (doc.size > MAX_READ_BYTES) {
            body.append("… file is ${formatBytes(doc.size)}; only the first ${formatBytes(MAX_READ_BYTES.toLong())} were read.\n")
        }
        return ToolResult(output = body.toString(), summary = "Read ${fs.display(segs)} (lines $start–$end of ${all.size})" + fastTag(fs))
    }

    private fun findFiles(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val pattern = a.need("pattern").trim().removePrefix("./")
        val regex = globToRegex(pattern)
        val segs = fs.segments(a.str("path") ?: ".")
        DirectFiles.root(fs.realPath())?.let { root ->
            val dir = DirectFiles.resolve(root, segs)?.takeIf { it.isDirectory } ?: throw ToolError("path must be a folder in the workspace.")
            val base = if (segs.isEmpty()) "" else fs.display(segs) + "/"
            val hits = DirectFiles.walk(dir, MAX_SCAN_FILES * 4).filter { regex.matches(it.path) }.take(MAX_FIND)
                .map { "${base}${it.path}  (${formatBytes(it.size)})" }
            val out = if (hits.isEmpty()) "No files match \"$pattern\"." else hits.joinToString("\n") + if (hits.size >= MAX_FIND) "\n… stopped at $MAX_FIND results" else ""
            return ToolResult(output = out, summary = "${hits.size} files match $pattern · fast")
        }
        val start = fs.require(segs)
        if (!start.isDirectory) throw ToolError("path must be a folder.")
        val hits = ArrayList<String>()
        var visited = 0
        fun walk(d: Node, prefix: String) {
            for (c in fs.children(d)) {
                if (hits.size >= MAX_FIND || visited >= MAX_SCAN_FILES * 4) return
                visited++
                val rel = prefix + c.name
                if (c.isDirectory) {
                    if (regex.matches(rel)) hits += "$rel/"
                    if (c.name !in WorkspaceFs.SKIP_DIRS) walk(c, "$rel/")
                } else if (regex.matches(rel)) {
                    hits += "$rel  (${formatBytes(c.size)})"
                }
            }
        }
        walk(start, "")
        val base = if (segs.isEmpty()) "" else fs.display(segs) + "/"
        val out = if (hits.isEmpty()) {
            "No files match \"$pattern\"."
        } else {
            hits.joinToString("\n") { base + it } + (if (hits.size >= MAX_FIND) "\n… stopped at $MAX_FIND results" else "")
        }
        return ToolResult(output = out, summary = "${hits.size} files match $pattern")
    }

    private fun search(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val query = a.need("query")
        if (query.isBlank()) throw ToolError("query is empty.")
        val regex: Regex? = if (a.optBoolean("regex", false)) {
            try {
                Regex(query, setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
            } catch (e: Exception) {
                throw ToolError("Invalid regex: ${e.message}")
            }
        } else {
            null
        }
        val segs = fs.segments(a.str("path") ?: ".")
        val prefix = if (segs.isEmpty()) "" else fs.display(segs) + "/"
        val started = System.currentTimeMillis()
        val (files, direct) = filesUnder(fs, segs)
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
        return ToolResult(
            output = sb.toString().trim(),
            summary = "${r.nameHits.size + r.lineHits.size} matches for \"$query\" · ${r.scanned} files · ${ms} ms" + if (direct) " · fast" else "",
        )
    }

    /** Files under [segs]: read directly when All files access allows it (much faster), else through Android's picker grant. */
    private fun filesUnder(fs: WorkspaceFs, segs: List<String>): Pair<List<FoundFile>, Boolean> {
        DirectFiles.root(fs.realPath())?.let { root ->
            val dir = DirectFiles.resolve(root, segs) ?: throw ToolError("\"${fs.display(segs)}\" points outside the workspace.")
            if (!dir.exists()) throw ToolError("\"${fs.display(segs)}\" doesn't exist.")
            if (!dir.isDirectory) throw ToolError("path must be a folder.")
            return DirectFiles.walk(dir, MAX_SCAN_FILES) to true
        }
        val start = fs.require(segs)
        if (!start.isDirectory) throw ToolError("path must be a folder.")
        val out = ArrayList<FoundFile>()
        fun walk(d: Node, prefix: String) {
            for (c in fs.children(d)) {
                if (out.size >= MAX_SCAN_FILES) return
                if (c.isDirectory) {
                    if (c.name !in WorkspaceFs.SKIP_DIRS) walk(c, prefix + c.name + "/")
                } else {
                    val node = c
                    out += FoundFile(prefix + c.name, c.size, c.lastModified, "saf:" + workspace.treeUri + "|" + c.docId) { fs.open(node) }
                }
            }
        }
        walk(start, "")
        return out to false
    }

    // ---------------------------------------------------------------- write tools

    private fun writeFile(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val segs = fs.segments(a.need("path"))
        val content = a.need("content")
        guardInternal(segs)
        val parent = fs.parentOf(segs, create = true)
        val name = segs.last()
        val existing = fs.child(parent, name)
        if (existing != null && existing.isDirectory) throw ToolError("\"${fs.display(segs)}\" is a folder.")
        val previous = existing?.let { fs.readBytes(it) }
        val undoId = newId()
        val bytes = content.toByteArray(Charsets.UTF_8)
        undoStore.put(UndoRecord(undoId, workspace.id, "write", fs.display(segs), existed = previous != null,
            afterHash = UndoStore.hash(bytes), applied = false), previous)
        fs.writeFile(parent, name, bytes)
        undoStore.markApplied(workspace.id, undoId)
        val diff = lineDiff(previous?.let { decode(it) }.orEmpty(), content)
        val verb = if (previous == null) "Created" else "Wrote"
        return ToolResult(
            output = "$verb ${fs.display(segs)} (${content.length} characters).",
            summary = "$verb ${fs.display(segs)} ${diffStats(diff)}" + fastTag(fs),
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
        val updated = applyEdits(old, a)
        if (updated == old) throw ToolError("The edit changes nothing (new text equals old text).")
        val undoId = newId()
        val bytes = updated.toByteArray(Charsets.UTF_8)
        undoStore.put(UndoRecord(undoId, workspace.id, "write", fs.display(segs), existed = true,
            afterHash = UndoStore.hash(bytes), applied = false), previous)
        fs.writeBytes(doc, bytes)
        undoStore.markApplied(workspace.id, undoId)
        val diff = lineDiff(old, updated)
        val count = a.optJSONArray("edits")?.length() ?: 1
        return ToolResult(
            output = "Edited ${fs.display(segs)}" + (if (count > 1) " ($count edits)." else "."),
            summary = "Edited ${fs.display(segs)} ${diffStats(diff)}" + fastTag(fs),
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
        if (fs.find(to) != null && !fs.isCaseRename(from, to)) throw ToolError("\"${fs.display(to)}\" already exists.")
        val fromDir = fs.parentOf(from, create = false)
        val toDir = fs.parentOf(to, create = true)
        val undoId = newId()
        undoStore.put(UndoRecord(undoId, workspace.id, "move", fs.display(to), existed = true, fromPath = fs.display(from), applied = false), null)
        fs.move(doc, fromDir, toDir, to.last())
        undoStore.markApplied(workspace.id, undoId)
        return ToolResult(
            output = "Moved ${fs.display(from)} to ${fs.display(to)}.",
            summary = "Moved ${fs.display(from)} → ${fs.display(to)}",
            diff = listOf(DiffLine(DiffLine.Kind.REMOVE, fs.display(from)), DiffLine(DiffLine.Kind.ADD, fs.display(to))),
            undoId = undoId,
        )
    }

    private fun deleteFile(fs: WorkspaceFs, a: JSONObject): ToolResult {
        val segs = fs.segments(a.need("path"))
        if (segs.isEmpty()) throw ToolError("Can't delete the workspace root.")
        if (segs.first() == WorkspaceFs.TRASH) throw ToolError("Items in .trash can only be removed by you, not the agent.")
        val doc = fs.require(segs)
        val parent = fs.parentOf(segs, create = false)
        val trashName = stamp() + "_" + newId() + "_" + segs.last()
        val undoId = newId()
        undoStore.put(
            UndoRecord(undoId, workspace.id, "delete", fs.display(segs), existed = true,
                trashPath = WorkspaceFs.TRASH + "/" + trashName, applied = false),
            null,
        )
        fs.move(doc, parent, fs.trashDir(), trashName)
        undoStore.markApplied(workspace.id, undoId)
        return ToolResult(
            output = "Moved ${fs.display(segs)} to ${WorkspaceFs.TRASH}/$trashName.",
            summary = "Deleted ${fs.display(segs)} (in .trash)",
            diff = listOf(DiffLine(DiffLine.Kind.REMOVE, fs.display(segs))),
            undoId = undoId,
        )
    }

    // ---------------------------------------------------------------- terminal, web, jobs

    private suspend fun runCommand(a: JSONObject, call: ModelEvent.ToolCall): ToolResult {
        val command = a.need("command")
        if (command.isBlank()) throw ToolError("command is empty.")
        val background = a.optBoolean("run_in_background", false)
        val timeout = timeoutFor("run_command", call.args, settings(), background)
        val dir = WorkspaceFs.realPathOf(workspace.treeUri)
        val t0 = System.currentTimeMillis()
        val prepared = safety.prepare(command, dir, safety.opts(a))
        val tPrepared = System.currentTimeMillis()
        // Background commands run detached in Termux, so they keep going when Aurora is closed.
        if (background) return durable.run(TermuxJobs.name(chatId, call.id), command, dir, timeout, prepared, inHome = dir == null)
        val r = try {
            TermuxRunner.run(appContext, command, dir, timeout)
        } catch (t: Throwable) {
            safety.finish(prepared) // keep the checkpoint honest even if the run was cancelled or crashed
            throw t
        }
        val tRan = System.currentTimeMillis()
        val finished = safety.finish(prepared)
        val tDone = System.currentTimeMillis()
        r.error?.let {
            if (finished.undoId == null) throw ToolError(it)
        }
        val code = r.exitCode
        val sb = StringBuilder()
        r.error?.let { sb.append("Error: ").append(it).append('\n') }
        if (dir == null) sb.append("(The workspace isn't on local storage, so this ran in the Termux home folder.)\n")
        sb.append("exit code: ").append(code?.toString() ?: "unknown").append('\n')
        if (code == 124) sb.append("The command was stopped after ${timeout}s (time limit).\n")
        if (r.stdout.isNotEmpty()) sb.append("--- stdout ---\n").append(r.stdout.trimEnd()).append('\n')
        if (r.stdoutTruncated) sb.append("… stdout was truncated by Termux; redirect to a file and read it for the full output.\n")
        if (r.stderr.isNotEmpty()) sb.append("--- stderr ---\n").append(r.stderr.trimEnd()).append('\n')
        if (r.stdout.isEmpty() && r.stderr.isEmpty()) sb.append("(no output)\n")
        if (finished.note.isNotBlank()) sb.append("[checkpoint] ").append(finished.note).append('\n')
        if (finished.undoId != null) sb.append("[checkpoint id: ").append(finished.undoId).append(" — the user can undo this, or you can restore it with the checkpoint tool]\n")
        // Say where the time went when the safety net, not the command, was the slow part.
        ExecSafety.timeHint(tPrepared - t0, tRan - tPrepared, tDone - tRan, prepared.readOnly || safety.opts(a).readOnly)?.let { sb.append(it).append('\n') }
        // A slow recursive grep or find on shared storage: say that rg and fd do the same in parallel (advice only).
        ExecSafety.searchHint(command, tRan - tPrepared)?.let { sb.append(it).append('\n') }
        val firstLine = command.lineSequence().first().take(50)
        return ToolResult(
            output = sb.toString().trimEnd(),
            isError = code != 0,
            summary = (if (code == 0) "✓ " else "Exit ${code ?: "?"} · ") + firstLine +
                (if (finished.undoId != null) " · undoable" else "") + (if (finished.violation) " · ⚠ changed files" else ""),
            undoId = finished.undoId,
        )
    }

    private fun webFetch(a: JSONObject): ToolResult {
        val url = a.need("url").trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) throw ToolError("Only http:// and https:// URLs are supported.")
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept", "text/html,application/json,text/plain,*/*;q=0.8")
            val code = conn.responseCode
            if (code >= 400) throw ToolError("HTTP $code from $url")
            val type = conn.contentType.orEmpty().lowercase()
            if (type.startsWith("image/") || type.startsWith("video/") || type.startsWith("audio/") || type.contains("octet-stream")) {
                throw ToolError("That URL is binary ($type), not text.")
            }
            val bytes = conn.inputStream.use { input ->
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                var total = 0
                while (total < MAX_FETCH_BYTES) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                    total += n
                }
                buf.toByteArray()
            }
            val charsetName = Regex("charset=([\\w-]+)").find(type)?.groupValues?.get(1)
            val cs = charsetName?.let { runCatching { charset(it) }.getOrNull() } ?: Charsets.UTF_8
            val raw = String(bytes, cs)
            val isHtml = type.contains("html") || raw.trimStart().startsWith("<")
            val text = if (isHtml) htmlToText(raw) else raw
            val clipped = if (text.length > MAX_FETCH_CHARS) {
                text.take(MAX_FETCH_CHARS) + "\n… truncated (${text.length} characters total)"
            } else {
                text
            }
            return ToolResult(output = "URL: $url\n\n$clipped", summary = "Fetched ${url.take(60)} (${formatBytes(bytes.size.toLong())})")
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun jobOutput(a: JSONObject): ToolResult {
        val id = a.need("job_id")
        val job = jobs.get(id) ?: throw ToolError("No job \"$id\". Use list_jobs to see this chat's jobs.")
        val wait = a.optInt("wait_seconds", 0).coerceIn(0, 60)
        if (job.running && wait > 0) job.waitEnd(wait * 1000L)
        val elapsed = (System.currentTimeMillis() - job.startedAt) / 1000
        if (job.stopped) return ToolResult(output = "Job $id was stopped after ${elapsed}s.", summary = "Job $id stopped")
        if (job.running) {
            return ToolResult(output = "Job $id (${job.toolName}) is still running after ${elapsed}s.", summary = "Job $id running")
        }
        val r = job.result ?: runCatching { job.work.await() }.getOrNull()
            ?: return ToolResult(output = "Job $id ended without a result.", isError = true, summary = "Job $id failed")
        return ToolResult(output = "Job $id finished after ${elapsed}s.\n\n" + r.output, isError = r.isError, summary = "Job $id: ${r.summary}")
    }

    private fun stopJob(a: JSONObject): ToolResult {
        val id = a.need("job_id")
        val job = jobs.get(id) ?: throw ToolError("No job \"$id\".")
        if (job.stopped) return ToolResult(output = "Job $id was already stopped.", summary = "Job $id already stopped")
        if (!job.running) return ToolResult(output = "Job $id had already finished.", summary = "Job $id already done")
        job.stop()
        return ToolResult(output = "Stopped job $id.", summary = "Stopped job $id")
    }

    private fun listJobs(): ToolResult {
        val all = jobs.all()
        if (all.isEmpty()) return ToolResult(output = "No background jobs in this chat.", summary = "No jobs")
        val now = System.currentTimeMillis()
        val out = all.joinToString("\n") { j ->
            "${j.id} · ${j.toolName} · ${j.state} · ${(now - j.startedAt) / 1000}s · ${j.summary}"
        }
        return ToolResult(output = out, summary = "${all.size} jobs")
    }

    // ---------------------------------------------------------------- undo

    override suspend fun undo(undoId: String): String {
        if (CheckpointScripts.validId(undoId)) return safety.revert(undoId, false)
        return undoFile(undoId)
    }

    private suspend fun undoFile(undoId: String): String = withContext(Dispatchers.IO) {
        val (rec, backup) = undoStore.get(workspace.id, undoId) ?: throw ToolError("Nothing to undo; the record is gone.")
        val fs = WorkspaceFs(appContext, workspace)
        val segs = fs.segments(rec.path)
        if (rec.action == "write") {
            if (rec.existed && backup == null) throw ToolError("The backup bytes are missing; refusing to remove the original file.")
            val current = fs.find(segs)
            if (rec.afterHash != null && current != null) {
                if (current.isDirectory) throw ToolError("A folder replaced this file; backup retained.")
                val hash = UndoStore.hash(fs.readBytes(current))
                val original = if (!rec.applied && backup != null) UndoStore.hash(backup) else null
                if (hash != rec.afterHash && hash != original) throw ToolError("This file changed after the saved edit, or a write was interrupted. Backup retained; inspect before restoring.")
            }
        }
        val message = when (rec.action) {
            "write" -> if (rec.existed && backup != null) {
                fs.writeFile(fs.parentOf(segs, create = true), segs.last(), backup)
                "Restored the previous ${fs.display(segs)}."
            } else {
                val doc = fs.find(segs)
                if (doc != null) fs.move(doc, fs.parentOf(segs, create = false), fs.trashDir(), "undo-" + stamp() + "_" + segs.last())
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
                if (fs.find(fromSegs) != null && !fs.isCaseRename(segs, fromSegs)) throw ToolError("Something already exists at ${fs.display(fromSegs)}.")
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

    private fun JSONObject.need(key: String): String = str(key) ?: throw ToolError("Missing required argument \"$key\".")

    private fun guardInternal(segs: List<String>) {
        if (segs.firstOrNull() == WorkspaceFs.TRASH) throw ToolError("The .trash folder is managed by Aurora and can't be modified.")
    }

    /** Shown in the tool's summary line when files were reached directly. */
    private fun fastTag(fs: WorkspaceFs): String = if (fs.isDirect) " · fast" else ""

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    private fun applyEdits(old: String, a: JSONObject): String = TextEdits.apply(old, a)

    private fun decode(bytes: ByteArray): String = bytes.toString(Charsets.UTF_8).replace("\r\n", "\n")

    private fun looksBinary(bytes: ByteArray): Boolean {
        val n = minOf(bytes.size, 8000)
        for (i in 0 until n) if (bytes[i] == 0.toByte()) return true
        return false
    }

    companion object {
        /** Tools that only read: safe to interrupt when the user presses Stop. */
        private val READ_ONLY_TOOLS = setOf("list_dir", "read_file", "find_files", "search_files")
        private const val MAX_LIST = 800
        private const val MAX_FIND = 500
        private const val MAX_READ_BYTES = 2_000_000
        private const val MAX_SEARCH_BYTES = 1_000_000L
        private const val MAX_BINARY_BYTES = 100_000_000L
        private const val MAX_SCAN_FILES = 20_000
        private const val MAX_HITS = 200
        private const val MAX_FETCH_BYTES = 3_000_000
        private const val MAX_FETCH_CHARS = 60_000

        /** Glob to regex: ** spans folders, * stays within one, ? is one character. */
        fun globToRegex(glob: String): Regex {
            val sb = StringBuilder()
            var i = 0
            while (i < glob.length) {
                val c = glob[i]
                when {
                    glob.startsWith("**/", i) -> {
                        sb.append("(?:.*/)?")
                        i += 3
                        continue
                    }
                    glob.startsWith("**", i) -> {
                        sb.append(".*")
                        i += 2
                        continue
                    }
                    c == '*' -> sb.append("[^/]*")
                    c == '?' -> sb.append("[^/]")
                    else -> sb.append(Regex.escape(c.toString()))
                }
                i++
            }
            return Regex(sb.toString(), RegexOption.IGNORE_CASE)
        }

        /** Readable text from HTML: drops scripts and styles, keeps structure as line breaks. */
        fun htmlToText(html: String): String {
            var s = html
            val title = Regex("(?is)<title[^>]*>(.*?)</title>").find(s)?.groupValues?.get(1)?.trim()
            s = s.replace(Regex("(?is)<(script|style|noscript|svg|head)[^>]*>.*?</\\1>"), " ")
            s = s.replace(Regex("(?s)<!--.*?-->"), " ")
            s = s.replace(Regex("(?i)<li[^>]*>"), "\n- ")
            s = s.replace(Regex("(?i)<(br|/p|/div|/h[1-6]|/tr|/li|/section|/article|/pre|/blockquote)[^>]*>"), "\n")
            s = s.replace(Regex("(?i)<h[1-6][^>]*>"), "\n# ")
            s = s.replace(Regex("<[^>]+>"), "")
            s = s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
            s = Regex("&#(\\d+);").replace(s) { m -> m.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value }
            s = s.replace("&amp;", "&")
            val out = StringBuilder()
            var blank = 0
            for (raw in s.lines()) {
                val l = raw.replace(Regex("[ \\t]+"), " ").trim()
                if (l.isEmpty()) {
                    blank++
                    if (blank == 1) out.append('\n')
                } else {
                    blank = 0
                    out.append(l).append('\n')
                }
            }
            val body = out.toString().trim()
            return if (title.isNullOrBlank()) body else "Title: $title\n\n$body"
        }
    }
}
