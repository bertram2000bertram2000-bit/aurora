package com.aurora.agent.plugins

import android.content.Context
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import com.aurora.agent.tools.Gate
import com.aurora.agent.tools.GateDecision
import com.aurora.agent.tools.ToolRuntime
import com.aurora.agent.tools.ToolSpec
import com.aurora.agent.tools.argOf
import com.aurora.agent.tools.prop
import com.aurora.agent.tools.schema
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Managing plugins from the chat: create, update, enable/disable, delete, roll back, export and
 * import. Creating or changing plugin content always asks (that is the approval card the design
 * calls for); reading and state flips do not. Plugin files here are UTF-8 text — a plugin is code
 * and JSON, and text keeps the review honest.
 */
class PluginAdminTools(
    private val registry: PluginRegistry,
    private val store: PluginStore,
    /** The built-in tools' names: a plugin may never shadow one. Wired from the live tool list. */
    private val builtInNames: () -> Set<String>,
) : ToolRuntime {

    companion object {
        const val EXPORT_MAX_BYTES = 400 * 1024
    }

    override val specs: List<ToolSpec> = listOf(
        ToolSpec("plugin_list", "List installed plugins: id, name, category, version, author, enabled, tools.", schema(required = listOf())),
        ToolSpec(
            "plugin_read",
            "Read a plugin: its manifest, its files and its history slots.",
            schema("id" to prop("string", "The plugin's id."), required = listOf("id")),
        ),
        ToolSpec(
            "plugin_create",
            "Create a plugin from a manifest and text files. Validates first and asks the user to approve it. " +
                "Give the manifest as a JSON string and files as an object of path to text.",
            schema(
                "manifest" to prop("string", "The plugin.json contents."),
                "files" to prop("object", "Path to text content, e.g. {\"hello.py\": \"print(1)\"}."),
                required = listOf("manifest", "files"),
            ),
        ),
        ToolSpec(
            "plugin_update",
            "Replace a plugin's manifest and/or files. Validates first and asks the user to approve it. " +
                "Omitted parts are kept as they are.",
            schema(
                "id" to prop("string", "The plugin's id."),
                "manifest" to prop("string", "The new plugin.json contents (optional)."),
                "files" to prop("object", "The complete new file set as path to text (optional)."),
                required = listOf("id"),
            ),
        ),
        ToolSpec("plugin_enable", "Enable a plugin.", schema("id" to prop("string", "The plugin's id."), required = listOf("id"))),
        ToolSpec("plugin_disable", "Disable a plugin. Its tools leave the next message.", schema("id" to prop("string", "The plugin's id."), required = listOf("id"))),
        ToolSpec("plugin_delete", "Delete a plugin and all of its history. Always asks.", schema("id" to prop("string", "The plugin's id."), required = listOf("id"))),
        ToolSpec(
            "plugin_rollback",
            "Restore a plugin's earlier content from its history. Use plugin_read to see the slots.",
            schema(
                "id" to prop("string", "The plugin's id."),
                "slot" to prop("integer", "The history slot to restore."),
                required = listOf("id", "slot"),
            ),
        ),
        ToolSpec("plugin_export", "Export a plugin as a base64 zip, to share or keep.", schema("id" to prop("string", "The plugin's id."), required = listOf("id"))),
        ToolSpec(
            "plugin_import",
            "Install a plugin from a base64 zip made by plugin_export. Always asks; the user sees the permissions it takes.",
            schema("zip_base64" to prop("string", "The zip from plugin_export."), required = listOf("zip_base64")),
        ),
    )

    override fun gate(call: ModelEvent.ToolCall, mode: PermissionMode): GateDecision = when (call.name) {
        "plugin_create", "plugin_update", "plugin_delete", "plugin_import", "plugin_rollback" ->
            GateDecision(Gate.ASK, "Changing plugins always asks")
        else -> GateDecision(Gate.ALLOW)
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> {
        val out = ArrayList<DiffLine>()
        when (call.name) {
            "plugin_create", "plugin_update" -> {
                val text = argOf(call.args, "manifest")
                val m = text?.let { runCatching { PluginManifest.from(JSONObject(it)) }.getOrNull() }
                if (m == null) {
                    out += DiffLine(DiffLine.Kind.GAP, "The manifest is not valid JSON; the create will fail.")
                } else {
                    out += DiffLine(DiffLine.Kind.GAP, "Plugin: ${m.name} (${m.id}) version ${m.version}, by ${m.author}")
                    out += DiffLine(DiffLine.Kind.GAP, "Permissions it asks for: ${m.permissions.joinToString(", ").ifEmpty { "none" }}")
                    out += DiffLine(DiffLine.Kind.GAP, "Tools: ${m.contributes.tools.joinToString(", ") { it.name }.ifEmpty { "none" }}")
                    val promptText = m.contributes.prompt?.text
                    if (promptText != null) out += DiffLine(DiffLine.Kind.GAP, "Prompt snippet: ${promptText.take(200)}")
                }
                val files = filesOf(call.args)
                out += DiffLine(DiffLine.Kind.GAP, "Files: ${files.keys.sorted().joinToString(", ").ifEmpty { "none" }}")
                files.entries.sortedBy { it.key }.take(3).forEach { (path, text2) ->
                    out += DiffLine(DiffLine.Kind.GAP, "--- $path")
                    String(text2, Charsets.UTF_8).lineSequence().take(8).forEach { out += DiffLine(DiffLine.Kind.GAP, "  $it") }
                }
            }
            "plugin_delete" -> out += DiffLine(DiffLine.Kind.GAP, "Deletes plugin ${argOf(call.args, "id") ?: "?"} and all of its history.")
            "plugin_import" -> {
                val parsed = parseZip(argOf(call.args, "zip_base64") ?: "")
                val m = parsed?.first?.let { runCatching { PluginManifest.from(JSONObject(it)) }.getOrNull() }
                if (m == null) {
                    out += DiffLine(DiffLine.Kind.GAP, "The zip does not hold a readable plugin.json; the import will fail.")
                } else {
                    out += DiffLine(DiffLine.Kind.GAP, "Import: ${m.name} (${m.id}) version ${m.version}, by ${m.author}")
                    out += DiffLine(DiffLine.Kind.GAP, "Permissions it asks for: ${m.permissions.joinToString(", ").ifEmpty { "none" }}")
                    out += DiffLine(DiffLine.Kind.GAP, "Tools: ${m.contributes.tools.joinToString(", ") { it.name }.ifEmpty { "none" }}")
                    out += DiffLine(DiffLine.Kind.GAP, "Files: ${parsed.second.keys.sorted().joinToString(", ")}")
                }
            }
            "plugin_rollback" -> out += DiffLine(DiffLine.Kind.GAP, "Restores history slot ${argOf(call.args, "slot") ?: "?"} of ${argOf(call.args, "id") ?: "?"}.")
        }
        return out
    }

    override fun runningSummary(call: ModelEvent.ToolCall): String = "Managing plugins"

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult = when (call.name) {
        "plugin_list" -> list()
        "plugin_read" -> read(argOf(call.args, "id"))
        "plugin_create" -> create(call.args)
        "plugin_update" -> update(call.args)
        "plugin_enable" -> setEnabled(argOf(call.args, "id"), true)
        "plugin_disable" -> setEnabled(argOf(call.args, "id"), false)
        "plugin_delete" -> delete(argOf(call.args, "id"))
        "plugin_rollback" -> rollback(argOf(call.args, "id"), call.args)
        "plugin_export" -> export(argOf(call.args, "id"))
        "plugin_import" -> import(argOf(call.args, "zip_base64"))
        else -> ToolResult(output = "Error: unknown tool.", isError = true, summary = "plugin")
    }

    override suspend fun undo(undoId: String): String = "Nothing to undo."

    private fun done(summary: String, output: String) = ToolResult(output = output, summary = summary)
    private fun fail(summary: String, output: String) = ToolResult(output = output, isError = true, summary = summary)

    private fun list(): ToolResult {
        val ps = registry.plugins.value
        if (ps.isEmpty()) return done("plugin_list", "No plugins are installed.")
        val sb = StringBuilder()
        for (p in ps) {
            sb.append("- ").append(p.manifest.id).append(": ").append(p.manifest.name)
                .append(" (v").append(p.manifest.version).append(", rev ").append(p.revision)
                .append(", ").append(p.manifest.category).append(", by ").append(p.manifest.author)
                .append(", ").append(if (p.enabled) "enabled" else "disabled").append(")")
            if (p.manifest.contributes.tools.isNotEmpty()) {
                sb.append(" — tools: ").append(p.manifest.contributes.tools.joinToString(", ") { it.name })
            }
            sb.append('\n')
        }
        if (registry.safeMode.value) sb.append("Safe mode is on: every plugin counts as disabled.\n")
        return done("plugin_list", sb.toString().trim())
    }

    private fun read(id: String?): ToolResult {
        if (id == null) return fail("plugin_read", "Error: id is required.")
        val manifest = store.manifestOf(id) ?: return fail("plugin_read", "Error: no such plugin: $id")
        val sb = StringBuilder()
        sb.append(manifest.toJson().toString()).append("\n\nFiles:\n")
        for (path in store.listFiles(id)) {
            val bytes = store.readFile(id, path) ?: continue
            sb.append("--- ").append(path).append(" (").append(bytes.size).append(" bytes)\n")
            sb.append(String(bytes, Charsets.UTF_8).take(20_000))
            if (bytes.size > 20_000) sb.append("\n… (truncated)")
            sb.append('\n')
        }
        val slots = store.historySlots(id)
        sb.append("\nHistory slots (newest first): ")
        sb.append(slots.joinToString(", ") { "slot ${it.first} = version ${it.second}" }.ifEmpty { "none" })
        return done("plugin_read", sb.toString().trim())
    }

    private fun create(args: String): ToolResult {
        val manifestText = argOf(args, "manifest") ?: return fail("plugin_create", "Error: manifest is required.")
        val files = filesOf(args)
        val r = registry.install(manifestText, files, builtInNames())
        return if (r.ok) {
            val m = runCatching { PluginManifest.from(JSONObject(manifestText)) }.getOrNull()
            done("plugin_create", "Created ${m?.id ?: ""} version ${m?.version ?: 0} with ${files.size} file(s). Its tools join the next message; use plugin_test to check it.")
        } else {
            fail("plugin_create", "Refused: ${r.error}")
        }
    }

    private fun update(args: String): ToolResult {
        val id = argOf(args, "id") ?: return fail("plugin_update", "Error: id is required.")
        val current = store.manifestOf(id) ?: return fail("plugin_update", "Error: no such plugin: $id")
        val manifestText = argOf(args, "manifest") ?: current.toJson().toString()
        val hasFiles = runCatching { JSONObject(args) }.getOrNull()?.optJSONObject("files") != null
        val files: Map<String, ByteArray> = if (hasFiles) filesOf(args) else store.readAllFiles(id)
        val r = registry.install(manifestText, files, builtInNames())
        return if (r.ok) done("plugin_update", "Updated $id. The old content is in history; use plugin_rollback to go back.")
        else fail("plugin_update", "Refused: ${r.error}")
    }

    private fun setEnabled(id: String?, enabled: Boolean): ToolResult {
        if (id == null) return fail("plugin_enable", "Error: id is required.")
        val r = registry.setEnabled(id, enabled)
        return if (r.ok) done("plugin_enable", "$id is now ${if (enabled) "enabled" else "disabled"}.")
        else fail("plugin_enable", "Error: ${r.error}")
    }

    private fun delete(id: String?): ToolResult {
        if (id == null) return fail("plugin_delete", "Error: id is required.")
        val r = registry.delete(id)
        return if (r.ok) done("plugin_delete", "Deleted $id.")
        else fail("plugin_delete", "Error: ${r.error}")
    }

    private fun rollback(id: String?, args: String): ToolResult {
        if (id == null) return fail("plugin_rollback", "Error: id is required.")
        val slot = runCatching { JSONObject(args) }.getOrNull()?.optInt("slot", -1) ?: -1
        if (slot < 1) return fail("plugin_rollback", "Error: slot must be a history slot number from plugin_read.")
        val r = registry.rollback(id, slot)
        return if (r.ok) done("plugin_rollback", "Restored $id from slot $slot. The previous content is in history too.")
        else fail("plugin_rollback", "Error: ${r.error}")
    }

    private fun export(id: String?): ToolResult {
        if (id == null) return fail("plugin_export", "Error: id is required.")
        val zip = store.exportZip(id) ?: return fail("plugin_export", "Error: no such plugin: $id")
        if (zip.size > EXPORT_MAX_BYTES) return fail("plugin_export", "Error: the plugin is too large to export here (${zip.size} bytes). Use plugin_read for its files.")
        return done("plugin_export", Base64.getEncoder().encodeToString(zip))
    }

    private fun import(zipBase64: String?): ToolResult {
        val parsed = zipBase64?.let { parseZip(it) } ?: return fail("plugin_import", "Error: zip_base64 is required (from plugin_export).")
        val (manifestText, files) = parsed
        val r = registry.install(manifestText, files, builtInNames())
        return if (r.ok) {
            val m = runCatching { PluginManifest.from(JSONObject(manifestText)) }.getOrNull()
            done("plugin_import", "Imported ${m?.id ?: ""} version ${m?.version ?: 0}. The user approved its permissions.")
        } else {
            fail("plugin_import", "Refused: ${r.error}")
        }
    }

    /** Text files from `{"files": {"path": "content"}}`; non-object or missing files is just empty. */
    private fun filesOf(args: String): Map<String, ByteArray> {
        val o = runCatching { JSONObject(args) }.getOrNull() ?: return emptyMap()
        val f = o.optJSONObject("files") ?: return emptyMap()
        val out = HashMap<String, ByteArray>()
        for (key in f.keys()) out[key] = f.optString(key, "").toByteArray(Charsets.UTF_8)
        return out
    }

    /** A plugin_export zip: `plugin.json` plus `files/…`. Returns manifest text and files, or null. */
    private fun parseZip(b64: String): Pair<String, Map<String, ByteArray>>? {
        val bytes = runCatching { Base64.getDecoder().decode(b64.replace("\n", "")) }.getOrNull() ?: return null
        var manifest: String? = null
        val files = HashMap<String, ByteArray>()
        runCatching {
            ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
                var entry: ZipEntry? = z.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (!entry.isDirectory) {
                        val content = z.readBytes()
                        when {
                            name == "plugin.json" -> manifest = String(content, Charsets.UTF_8)
                            name.startsWith("files/") && PluginValidation.isSafeRelPath(name.removePrefix("files/")) ->
                                files[name.removePrefix("files/")] = content
                        }
                    }
                    z.closeEntry()
                    entry = z.nextEntry
                }
            }
        }.onFailure { return null }
        return manifest?.let { it to files }
    }
}
