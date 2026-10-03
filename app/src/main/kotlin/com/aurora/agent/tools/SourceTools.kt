package com.aurora.agent.tools

import android.content.Context
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ToolResult
import com.aurora.agent.plugins.PluginValidation
import com.aurora.agent.safety.ScriptRunner
import com.aurora.agent.safety.TermuxScriptRunner
import com.aurora.agent.service.PerformanceShell
import com.aurora.agent.service.TermuxResult
import org.json.JSONObject
import java.util.Base64

/**
 * The source half: Aurora (or the AI) changes Aurora itself on the `~/aurora` checkout in Termux
 * and ships the change through the same GitHub build the phone's build command uses. Nothing here
 * is a shortcut around the normal pipeline:
 *
 *  - reads and writes are confined to the checkout, `.git` is never touched, sizes are capped;
 *  - `source_diff` is how a change is reviewed, `source_test` is how it is checked, and
 *    `source_build` always asks (STRICT) with the diff as its approval card, then commits to a new
 *    `aurora-ai-<epoch>` branch, pushes it, dispatches the APK workflow on it and downloads the APK;
 *  - a failed build saves the log to `Downloads/aurora-build-errors.txt` and returns its tail.
 *
 * Everything runs through the same shell bridge as the terminal tools, so runs inherit the
 * governor's nice and jobs. The checkout path is fixed (`~/aurora`): the build flow already uses it.
 */
class SourceTools(
    private val app: Context,
    private val runner: ScriptRunner = TermuxScriptRunner,
) : ToolRuntime {

    companion object {
        const val STATUS = "source_status"
        const val READ = "source_read"
        const val SEARCH = "source_search"
        const val WRITE = "source_write"
        const val EDIT = "source_edit"
        const val DIFF = "source_diff"
        const val REVERT = "source_revert"
        const val TEST = "source_test"
        const val BUILD = "source_build"

        /** The Aurora checkout the Termux build flow already uses. */
        const val CHECKOUT = "\$HOME/aurora"

        const val FILE_MAX = 256 * 1024
        const val DIFF_MAX = 48 * 1024
        const val SEARCH_MAX = 200
        const val OUTPUT_MAX = 24 * 1024
        const val BASE64_CHUNK = 128 * 1024
    }

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            STATUS,
            "Report the state of the Aurora source checkout at ~/aurora: branch, how many files are dirty, last commit.",
            schema(required = listOf()),
        ),
        ToolSpec(
            READ,
            "Read a file from the Aurora source checkout (~/aurora). Give a path relative to the checkout; .git is off-limits. " +
                "Reads are capped at ${FILE_MAX / 1024} KB and large files are marked truncated.",
            schema(
                "path" to prop("string", "Path inside the checkout, e.g. \"app/src/main/kotlin/com/aurora/agent/MainActivity.kt\"."),
                required = listOf("path"),
            ),
        ),
        ToolSpec(
            SEARCH,
            "Search the Aurora source checkout (~/aurora) for literal text. Returns file:line: text, capped. .git is never searched.",
            schema(
                "query" to prop("string", "Literal text to find."),
                "path" to prop("string", "Optional subfolder to limit the search to."),
                "max_results" to prop("integer", "At most $SEARCH_MAX results. Default 40."),
                required = listOf("query"),
            ),
        ),
        ToolSpec(
            WRITE,
            "Write (create or replace) a file in the Aurora source checkout (~/aurora). Changes stay in the working tree; " +
                "review with source_diff, check with source_test, then ship with source_build. Never write under .git.",
            schema(
                "path" to prop("string", "Path inside the checkout."),
                "content" to prop("string", "The complete new file text."),
                required = listOf("path", "content"),
            ),
        ),
        ToolSpec(
            EDIT,
            "Replace exact text in one file of the Aurora source checkout (~/aurora). Fails when old_string is not found or " +
                "is ambiguous unless replace_all is true. Keep edits small and check the result with source_diff.",
            schema(
                "path" to prop("string", "Path inside the checkout."),
                "old_string" to prop("string", "The exact text to replace."),
                "new_string" to prop("string", "What to replace it with (may be empty)."),
                "replace_all" to prop("boolean", "Replace every occurrence. Default false (one occurrence required)."),
                required = listOf("path", "old_string", "new_string"),
            ),
        ),
        ToolSpec(
            DIFF,
            "Show the working-tree diff of the Aurora source checkout (~/aurora): branch, dirty file count and the diff, bounded.",
            schema(required = listOf()),
        ),
        ToolSpec(
            REVERT,
            "Discard every working-tree change in the Aurora source checkout (~/aurora): reset tracked files and remove untracked " +
                "files (never ignored ones). This is destructive; the diff is gone.",
            schema(required = listOf()),
        ),
        ToolSpec(
            TEST,
            "Run Aurora's local test suite in the checkout (~/aurora). Runs the whole run-kotlin.sh suite, or one group when " +
                "given (plugins, safety, search, termux, jobs, governor, directstore, workspace, phone, reply, reasoning). " +
                "Long: pass run_in_background: true.",
            schema(
                "group" to prop("string", "Optional group to run instead of the whole suite."),
                required = listOf(),
            ),
        ),
        ToolSpec(
            BUILD,
            "Ship the Aurora working-tree changes: commit them to a new branch aurora-ai-<epoch>, push, dispatch the APK build on " +
                "GitHub, watch it and download the APK to Downloads/aurora-apk. On failure the log is saved to " +
                "Downloads/aurora-build-errors.txt and its tail is returned. Always asks; the approval card shows the diff. " +
                "Run source_test first. Long: pass run_in_background: true.",
            schema(
                "message" to prop("string", "The commit message. Default \"Aurora AI change\"."),
                required = listOf(),
            ),
        ),
    )

    override fun runningSummary(call: ModelEvent.ToolCall): String = when (call.name) {
        STATUS -> "Reading the checkout's state"
        READ -> "Reading ${argOf(call.args, "path") ?: "a source file"}"
        SEARCH -> "Searching the checkout"
        WRITE -> "Writing ${argOf(call.args, "path") ?: "a source file"}"
        EDIT -> "Editing ${argOf(call.args, "path") ?: "a source file"}"
        DIFF -> "Reading the diff"
        REVERT -> "Reverting the checkout"
        TEST -> "Running the test suite"
        BUILD -> "Building on GitHub"
        else -> call.name
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> {
        val out = ArrayList<DiffLine>()
        when (call.name) {
            WRITE -> {
                out += DiffLine(DiffLine.Kind.GAP, "Write ${argOf(call.args, "path") ?: "?"} (${(argOf(call.args, "content") ?: "").length} characters)")
                (argOf(call.args, "content") ?: "").lineSequence().take(20).forEach { out += DiffLine(DiffLine.Kind.GAP, "  $it") }
            }
            EDIT -> {
                out += DiffLine(DiffLine.Kind.GAP, "Edit ${argOf(call.args, "path") ?: "?"}")
                out += DiffLine(DiffLine.Kind.GAP, "  - ${(argOf(call.args, "old_string") ?: "").lineSequence().firstOrNull() ?: ""}")
                out += DiffLine(DiffLine.Kind.GAP, "  + ${(argOf(call.args, "new_string") ?: "").lineSequence().firstOrNull() ?: ""}")
            }
            REVERT -> out += DiffLine(DiffLine.Kind.GAP, "Discards every working-tree change in ~/aurora (reset + clean -fd).")
            BUILD -> {
                out += DiffLine(DiffLine.Kind.GAP, "Commits to a new branch aurora-ai-<time>, pushes and runs the GitHub APK build.")
                val diff = runCatching { diffText() }.getOrNull()
                if (diff.isNullOrBlank()) out += DiffLine(DiffLine.Kind.GAP, "(no working-tree diff to show)")
                else diff.lineSequence().take(300).forEach { out += DiffLine(DiffLine.Kind.GAP, "  $it") }
            }
            else -> Unit
        }
        return out
    }

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult = when (call.name) {
        STATUS -> status()
        READ -> read(argOf(call.args, "path"))
        SEARCH -> search(call.args)
        WRITE -> write(argOf(call.args, "path"), argOf(call.args, "content"))
        EDIT -> edit(call.args)
        DIFF -> diff()
        REVERT -> revert()
        TEST -> test(call.args)
        BUILD -> build(call.args)
        else -> ToolResult(output = "Error: unknown tool.", isError = true, summary = "source")
    }

    override suspend fun undo(undoId: String): String = "Nothing to undo."

    private fun done(summary: String, output: String) = ToolResult(output = output, summary = summary)
    private fun fail(summary: String, output: String) = ToolResult(output = output, isError = true, summary = summary)

    // ---------------------------------------------------------------- the tools

    private suspend fun status(): ToolResult {
        val script = """
            C="$CHECKOUT"
            if [ -d "${'$'}C/.git" ]; then
              echo "checkout: present"
              echo "branch: ${'$'}(git -C "${'$'}C" branch --show-current 2>/dev/null)"
              echo "dirty: ${'$'}(git -C "${'$'}C" status --porcelain 2>/dev/null | wc -l | tr -d ' ') file(s)"
              echo "last: ${'$'}(git -C "${'$'}C" log -1 --oneline 2>/dev/null)"
            else
              echo "checkout: absent"
              echo "The Aurora checkout is not at ~/aurora. Run the build command once in Termux first."
            fi
        """.trimIndent()
        val r = run(script, 30)
        r.error?.let { return fail(STATUS, "Error: $it") }
        return done(STATUS, r.stdout.trim().ifBlank { "(no output)" })
    }

    private suspend fun read(path: String?): ToolResult {
        val p = repoPath(path) ?: return fail(READ, "Error: give a path inside the checkout, without .. or .git.")
        val script = """
            C="$CHECKOUT"
            F="${'$'}C/"${shq(p)}
            if [ ! -f "${'$'}F" ]; then echo "AURORA_NO_FILE"; exit 3; fi
            echo "size:${'$'}(wc -c < "${'$'}F" | tr -d ' ')"
            head -c $FILE_MAX "${'$'}F" | base64 | tr -d '\n'
            echo
        """.trimIndent()
        val r = run(script, 45)
        r.error?.let { return fail(READ, "Error: $it") }
        if (r.exitCode == 3) return fail(READ, "Error: no such file in the checkout: $p")
        if (r.exitCode != 0) return fail(READ, "Error: could not read $p (exit ${r.exitCode}): ${r.stderr.trim().take(300)}")
        val text = r.stdout
        val size = Regex("size:(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val b64 = text.substringAfter('\n', "").replace("\n", "").trim()
        val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrElse { return fail(READ, "Error: the file is not readable as text.") }
        val body = String(bytes, Charsets.UTF_8)
        val note = if (size > bytes.size.toLong()) "\n… (truncated: showing ${bytes.size} of $size bytes)" else ""
        return done(READ, body + note)
    }

    private suspend fun search(args: String): ToolResult {
        val o = runCatching { JSONObject(args) }.getOrNull() ?: return fail(SEARCH, "Error: arguments are not a JSON object.")
        val query = o.optString("query", "")
        if (query.isBlank()) return fail(SEARCH, "Error: query is required.")
        if (query.length > 200) return fail(SEARCH, "Error: keep the query under 200 characters.")
        val sub = o.optString("path", "").trim()
        val where = if (sub.isEmpty()) "" else repoPath(sub) ?: return fail(SEARCH, "Error: path must be inside the checkout, without .. or .git.")
        val max = o.optInt("max_results", 40).coerceIn(1, SEARCH_MAX)
        val dir = if (where.isEmpty()) "\"\$C\"" else "\"\$C/\"" + shq(where)
        val script = """
            C="$CHECKOUT"
            if [ ! -d "${'$'}C/.git" ]; then echo "AURORA_NO_CHECKOUT"; exit 2; fi
            grep -rn --exclude-dir=.git -I -F -e ${shq(query)} -- $dir | head -n ${max + 1}
        """.trimIndent()
        val r = run(script, 90)
        r.error?.let { return fail(SEARCH, "Error: $it") }
        if (r.exitCode == 2) return fail(SEARCH, "Error: there is no Aurora checkout at ~/aurora.")
        val lines = r.stdout.trim().lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return done(SEARCH, "No matches for \"$query\".")
        val shown = lines.take(max)
        val more = if (lines.size > max) "\n… (more matches exist; raise max_results)" else ""
        return done(SEARCH, shown.joinToString("\n") + more)
    }

    private suspend fun write(path: String?, content: String?): ToolResult {
        val p = repoPath(path) ?: return fail(WRITE, "Error: give a path inside the checkout, without .. or .git.")
        val text = content ?: return fail(WRITE, "Error: content is required.")
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > FILE_MAX) return fail(WRITE, "Error: keep files under ${FILE_MAX / 1024} KB (this is ${bytes.size} bytes).")
        writeRepoFile(p, bytes)?.let { return fail(WRITE, "Error: $it") }
        return done(WRITE, "Wrote ${bytes.size} bytes to $p.")
    }

    private suspend fun edit(args: String): ToolResult {
        val o = runCatching { JSONObject(args) }.getOrNull() ?: return fail(EDIT, "Error: arguments are not a JSON object.")
        val p = repoPath(o.optString("path", "")) ?: return fail(EDIT, "Error: give a path inside the checkout, without .. or .git.")
        val old = o.optString("old_string", "")
        if (old.isEmpty()) return fail(EDIT, "Error: old_string is required.")
        val new = o.optString("new_string", "")
        val replaceAll = o.optBoolean("replace_all", false)
        val (current, readError) = readRepoFile(p)
        if (current == null) return fail(EDIT, "Error: ${readError ?: "could not read $p"}")
        val text = String(current, Charsets.UTF_8)
        val count = text.windowed(old.length, 1, partialWindows = false).count { it == old }
        if (count == 0) return fail(EDIT, "Error: old_string was not found in $p.")
        if (count > 1 && !replaceAll) return fail(EDIT, "Error: old_string appears $count times in $p; include more context or pass replace_all: true.")
        val updated = if (replaceAll) text.replace(old, new) else text.replaceFirst(old, new)
        val bytes = updated.toByteArray(Charsets.UTF_8)
        if (bytes.size > FILE_MAX) return fail(EDIT, "Error: the file would exceed ${FILE_MAX / 1024} KB.")
        writeRepoFile(p, bytes)?.let { return fail(EDIT, "Error: $it") }
        return done(EDIT, if (count > 1) "Replaced $count occurrences in $p." else "Replaced 1 occurrence in $p.")
    }

    private suspend fun diff(): ToolResult {
        val text = diffText() ?: return fail(DIFF, "Error: there is no Aurora checkout at ~/aurora.")
        return done(DIFF, text.ifBlank { "No working-tree changes." })
    }

    private suspend fun revert(): ToolResult {
        val script = """
            C="$CHECKOUT"
            if [ ! -d "${'$'}C/.git" ]; then echo "AURORA_NO_CHECKOUT"; exit 2; fi
            git -C "${'$'}C" reset -q --hard HEAD
            git -C "${'$'}C" clean -qfd
            echo "reverted; ${'$'}(git -C "${'$'}C" status --porcelain | wc -l | tr -d ' ') file(s) still dirty"
        """.trimIndent()
        val r = run(script, 60)
        r.error?.let { return fail(REVERT, "Error: $it") }
        if (r.exitCode == 2) return fail(REVERT, "Error: there is no Aurora checkout at ~/aurora.")
        if (r.exitCode != 0) return fail(REVERT, "Error: revert failed (exit ${r.exitCode}): ${r.stderr.trim().take(300)}")
        return done(REVERT, r.stdout.trim())
    }

    private suspend fun test(args: String): ToolResult {
        val group = runCatching { JSONObject(args) }.getOrNull()?.optString("group", "")?.trim().orEmpty()
        if (group.isNotEmpty() && !GROUP.matches(group)) return fail(TEST, "Error: group must be a simple name like plugins or safety.")
        val what = if (group.isEmpty()) "the whole suite" else "group $group"
        val script = """
            C="$CHECKOUT"
            if [ ! -d "${'$'}C/.git" ]; then echo "AURORA_NO_CHECKOUT"; exit 2; fi
            cd "${'$'}C" || exit 3
            echo "running: $what"
            set -o pipefail
            bash backend-tests/run-kotlin.sh ${if (group.isEmpty()) "" else shq(group)} 2>&1 | tail -n 160
        """.trimIndent()
        val r = run(script, 1800)
        r.error?.let { return fail(TEST, "Error: $it") }
        if (r.exitCode == 2 || r.exitCode == 3) return fail(TEST, "Error: there is no usable Aurora checkout at ~/aurora.")
        val tail = r.stdout.trim().take(OUTPUT_MAX)
        return if (r.exitCode == 0) done(TEST, tail.ifBlank { "(no output)" })
        else fail(TEST, "Tests failed (exit ${r.exitCode}).\n$tail")
    }

    private suspend fun build(args: String): ToolResult {
        val message = runCatching { JSONObject(args) }.getOrNull()?.optString("message", "")?.trim().orEmpty()
        val branch = "aurora-ai-" + System.currentTimeMillis() / 1000
        val script = buildCommand(branch, message.ifBlank { "Aurora AI change" })
        val r = run(script, 2700)
        r.error?.let { return fail(BUILD, "Error: $it") }
        val text = r.stdout.trim().take(OUTPUT_MAX)
        return if (r.exitCode == 0) done(BUILD, text.ifBlank { "Build done." })
        else fail(BUILD, text.ifBlank { "Build failed (exit ${r.exitCode})." })
    }

    // ---------------------------------------------------------------- shell plumbing

    /** The diff as text, or null when there is no checkout. Bounded and truncation-marked. */
    internal suspend fun diffText(): String? {
        val script = """
            C="$CHECKOUT"
            if [ ! -d "${'$'}C/.git" ]; then echo "AURORA_NO_CHECKOUT"; exit 2; fi
            echo "branch: ${'$'}(git -C "${'$'}C" branch --show-current)"
            echo "dirty: ${'$'}(git -C "${'$'}C" status --porcelain | wc -l | tr -d ' ') file(s)"
            total=${'$'}(git -C "${'$'}C" --no-pager diff --no-color | wc -c | tr -d ' ')
            echo "diff_bytes: ${'$'}total"
            git -C "${'$'}C" --no-pager diff --no-color | head -c $DIFF_MAX
        """.trimIndent()
        val r = run(script, 45)
        if (r.error != null || r.exitCode == 2) return null
        val total = Regex("diff_bytes: (\\d+)").find(r.stdout)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val diffStart = r.stdout.indexOf("diff --git")
        val body = if (diffStart >= 0) r.stdout.substring(diffStart) else ""
        val head = if (diffStart >= 0) r.stdout.substring(0, diffStart).trim() else r.stdout.trim()
        val note = if (total > body.toByteArray(Charsets.UTF_8).size) "\n… (diff truncated: $total bytes total)" else ""
        if (body.isBlank()) return (head + "\n\nNo working-tree changes.").trim()
        return (head + "\n\n" + body).trim() + note
    }

    private suspend fun readRepoFile(path: String): Pair<ByteArray?, String?> {
        val script = """
            C="$CHECKOUT"
            F="${'$'}C/"${shq(path)}
            if [ ! -f "${'$'}F" ]; then echo "AURORA_NO_FILE"; exit 3; fi
            if [ ${'$'}(wc -c < "${'$'}F" | tr -d ' ') -gt $FILE_MAX ]; then echo "AURORA_TOO_BIG"; exit 4; fi
            base64 "${'$'}F" | tr -d '\n'
        """.trimIndent()
        val r = run(script, 45)
        if (r.error != null) return null to r.error
        if (r.exitCode == 3) return null to "no such file: $path"
        if (r.exitCode == 4) return null to "$path is larger than ${FILE_MAX / 1024} KB"
        if (r.exitCode != 0) return null to "could not read $path (exit ${r.exitCode})"
        val bytes = runCatching { Base64.getDecoder().decode(r.stdout.replace("\n", "").trim()) }.getOrNull()
            ?: return null to "$path is not readable as text"
        return bytes to null
    }

    private suspend fun writeRepoFile(path: String, bytes: ByteArray): String? {
        val b64 = Base64.getEncoder().encodeToString(bytes)
        val q = StringBuilder()
        q.append("C=\"\$HOME/aurora\"\n")
        q.append("F=\"\$C/\"").append(shq(path)).append('\n')
        q.append("mkdir -p \"\$(dirname \"\$F\")\"\n")
        var first = true
        var i = 0
        do {
            val chunk = b64.substring(i, minOf(i + BASE64_CHUNK, b64.length))
            q.append("printf %s ").append(shq(chunk)).append(" | base64 -d ")
                .append(if (first) "> " else ">> ").append("\"\$F\"").append('\n')
            first = false
            i += BASE64_CHUNK
        } while (i < b64.length)
        val r = run(q.toString(), 90)
        if (r.error != null) return r.error
        if (r.exitCode != 0) return "could not write $path (exit ${r.exitCode}): ${r.stderr.trim().take(200)}"
        return null
    }

    /** The build script: the same shape as build-in-termux.sh's tail, on a fresh AI branch. */
    internal fun buildCommand(branch: String, message: String): String = """
        C="$CHECKOUT"
        if [ ! -d "${'$'}C/.git" ]; then echo "AURORA_NO_CHECKOUT"; exit 2; fi
        cd "${'$'}C" || exit 3
        if [ -z "${'$'}(git status --porcelain)" ]; then echo "Nothing to build: the working tree is clean."; exit 4; fi
        git checkout -q -b ${shq(branch)} || { echo "Could not create branch ${shq(branch)}."; exit 5; }
        git add -A
        git commit -qm ${shq(message)} || { echo "Could not commit."; exit 6; }
        git push -q -u origin ${shq(branch)} || { echo "git push failed. Is the GitHub remote set up?"; exit 7; }
        SHA=${'$'}(git rev-parse HEAD)
        gh workflow run build-apk.yml --ref ${shq(branch)}
        RUN=""
        for i in ${'$'}(seq 1 80); do
            RUN=${'$'}(gh run list --workflow build-apk.yml --commit "${'$'}SHA" --event workflow_dispatch -L 1 --json databaseId -q '.[0].databaseId // empty')
            test -z "${'$'}RUN" || break
            sleep 3
        done
        if [ -z "${'$'}RUN" ]; then echo "The build did not appear on GitHub; check the Actions tab."; exit 8; fi
        echo "run: ${'$'}RUN"
        if ! gh run watch "${'$'}RUN" --exit-status; then
            ERR="${'$'}HOME/storage/downloads/aurora-build-errors.txt"
            gh run view "${'$'}RUN" --log-failed > "${'$'}ERR" 2>&1 || true
            echo "BUILD FAILED — saved Downloads/aurora-build-errors.txt:"
            tail -n 80 "${'$'}ERR"
            exit 9
        fi
        APK="${'$'}HOME/storage/downloads/aurora-apk"
        if [ -d "${'$'}APK" ]; then mv "${'$'}APK" "${'$'}APK-before-${'$'}(date +%Y%m%d-%H%M%S)"; fi
        gh run download "${'$'}RUN" -n aurora-apk -D "${'$'}APK"
        echo "BUILD OK — install Downloads/aurora-apk/app-release.apk"
    """.trimIndent()

    /** Wraps a script in the governor's shell prelude and runs it; never throws. */
    private suspend fun run(script: String, timeoutSec: Int): TermuxResult =
        runCatching { runner.run(app, PerformanceShell.wrap(script), null, timeoutSec) }
            .getOrElse { TermuxResult(exitCode = -1, stdout = "", stderr = "", error = it.message ?: "the shell is unreachable", stdoutTruncated = false) }

    /** A path relative to the checkout, refused for absolutes, `..`, backslashes and `.git`. */
    private fun repoPath(raw: String?): String? {
        val p = raw?.trim().orEmpty()
        if (!PluginValidation.isSafeRelPath(p)) return null
        if (p.split('/').any { it == ".git" }) return null
        return p
    }

    private val GROUP = Regex("[A-Za-z0-9_-]{1,32}")

    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
