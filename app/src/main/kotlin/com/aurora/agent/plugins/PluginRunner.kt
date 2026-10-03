package com.aurora.agent.plugins

import android.content.Context
import com.aurora.agent.safety.ScriptRunner
import com.aurora.agent.safety.TermuxScriptRunner
import com.aurora.agent.service.PerformanceShell
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

/**
 * Runs one plugin tool as a script, through the same shell bridge the commands use (so runs inherit
 * the governor's nice and jobs from the shell prelude). The protocol is the one plugins are written
 * against: one JSON object on stdin, one JSON object on stdout.
 *
 *   in:  {"tool": "...", "args": {...}, "workspace": "...", "settings": {...}}
 *   out: {"ok": true, "output": "...", "files": [...]}  or  {"ok": false, "error": "..."}
 *
 * Files reach the shell as base64 inside ordinary commands (the bridge has no upload route), in
 * bounded chunks, and are copied again only when the plugin's content hash changes. Environment:
 * AURORA_PLUGIN_ID, AURORA_PLUGIN_DIR, AURORA_WORKSPACE, AURORA_SETTINGS — and nothing else of the
 * user's: no keys, no tokens.
 */
class PluginRunner(private val runner: ScriptRunner = TermuxScriptRunner) {

    companion object {
        const val BASE64_CHUNK = 128 * 1024
        const val OUTPUT_MAX = 64 * 1024
    }

    /** One run's outcome, already checked against the protocol. */
    data class Outcome(val ok: Boolean, val output: String, val error: String?, val files: List<String>)

    /** Hash of everything a plugin ships; a change means the shell-side copy is stale. */
    fun contentHash(files: Map<String, ByteArray>): String {
        val d = MessageDigest.getInstance("SHA-256")
        for ((path, bytes) in files.toSortedMap()) {
            d.update(path.toByteArray(Charsets.UTF_8))
            d.update(0)
            d.update(bytes)
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Copies the plugin's files into the shell-side plugin folder if they changed. Returns null on
     * success or a message the model can act on.
     */
    suspend fun sync(context: Context, id: String, files: Map<String, ByteArray>): String? {
        val dir = dirExpr(id)
        val hash = contentHash(files)
        val seen = runner.run(context, "cat $dir/.content-hash 2>/dev/null || true", null, 20)
        if (seen.error != null) return seen.error
        if (seen.stdout.trim() == hash) return null
        val q = StringBuilder()
        q.append("mkdir -p ").append(dir).append('\n')
        for ((path, bytes) in files.toSortedMap()) {
            val target = "$dir/" + shq(path)
            q.append("mkdir -p \"$(dirname ").append(target).append(")\"\n")
            val b64 = Base64.getEncoder().encodeToString(bytes)
            var first = true
            var i = 0
            do {
                val chunk = b64.substring(i, minOf(i + BASE64_CHUNK, b64.length))
                q.append("printf %s ").append(shq(chunk)).append(" | base64 -d ")
                    .append(if (first) "> " else ">> ").append(target).append('\n')
                first = false
                i += BASE64_CHUNK
            } while (i < b64.length)
        }
        q.append("printf %s ").append(shq(hash)).append(" > ").append("$dir/.content-hash").append('\n')
        val r = runner.run(context, PerformanceShell.wrap(q.toString()), null, 120)
        return r.error ?: if (r.exitCode == 0) null else "plugin files could not be prepared (exit ${r.exitCode}): ${r.stderr.take(300)}"
    }

    /** Runs one tool per the script protocol. Never throws: every failure becomes an Outcome. */
    suspend fun run(
        context: Context,
        id: String,
        tool: PluginTool,
        files: Map<String, ByteArray>,
        argsJson: String,
        workspace: String?,
        settingsJson: String,
    ): Outcome {
        sync(context, id, files)?.let { return Outcome(false, "", "Could not prepare the plugin's files: $it", emptyList()) }
        val dir = dirExpr(id)
        val input = JSONObject()
            .put("tool", tool.name)
            .put("args", runCatching { JSONObject(argsJson.ifBlank { "{}" }) }.getOrDefault(JSONObject()))
            .put("workspace", workspace ?: "")
            .put("settings", runCatching { JSONObject(settingsJson.ifBlank { "{}" }) }.getOrDefault(JSONObject()))
        val interpreter = when (tool.run.runtime) {
            "python" -> "python3"
            "node" -> "node"
            else -> "bash"
        }
        val script = buildString {
            append("export AURORA_PLUGIN_ID=").append(shq(id)).append('\n')
            append("export AURORA_PLUGIN_DIR=").append(dir).append('\n')
            append("export AURORA_WORKSPACE=").append(shq(workspace ?: "")).append('\n')
            append("export AURORA_SETTINGS=").append(shq(settingsJson.ifBlank { "{}" })).append('\n')
            append("cd ").append(dir).append(" || exit 9\n")
            append("printf %s ").append(shq(Base64.getEncoder().encodeToString(input.toString().toByteArray(Charsets.UTF_8))))
                .append(" | base64 -d | ").append(interpreter).append(' ').append(shq(tool.run.entry))
        }
        val r = runner.run(context, PerformanceShell.wrap(script), null, tool.run.timeoutSec)
        if (r.error != null) return Outcome(false, "", r.error, emptyList())
        if (r.exitCode == 124 || r.exitCode == 137) {
            return Outcome(false, "", "The script ran past its ${tool.run.timeoutSec} s limit and was stopped.", emptyList())
        }
        if (r.exitCode != 0) {
            return Outcome(false, "", "The script exited with ${r.exitCode}: ${r.stderr.trim().take(400)}", emptyList())
        }
        if (r.stdoutTruncated || r.stdout.length > OUTPUT_MAX) {
            return Outcome(false, "", "The script printed too much output (over ${OUTPUT_MAX} characters). Keep plugin output short.", emptyList())
        }
        val text = r.stdout.trim()
        if (text.isEmpty()) return Outcome(false, "", "The script produced no output. It must print exactly one JSON object.", emptyList())
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: return Outcome(false, "", "The script's output is not one JSON object (first characters: ${text.take(120)}).", emptyList())
        return if (o.optBoolean("ok", false)) {
            val filesList = ArrayList<String>()
            val fa = o.optJSONArray("files")
            if (fa != null) for (i in 0 until fa.length()) filesList.add(fa.optString(i))
            Outcome(true, o.optString("output", ""), null, filesList)
        } else {
            Outcome(false, "", o.optString("error", "the script reported an error without a message"), emptyList())
        }
    }

    /**
     * The plugin's shell-side folder as one shell word. The id is validated `[a-z0-9-]{1,32}` at
     * install time, so the double quotes here are belt and braces; `$HOME` must stay expandable,
     * which is why this is not single-quoted like other words.
     */
    private fun dirExpr(id: String) = "\"\$HOME/.aurora/plugins/${id}\""

    /** Single-quotes a word for the shell, so names and JSON can never become shell syntax. */
    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
