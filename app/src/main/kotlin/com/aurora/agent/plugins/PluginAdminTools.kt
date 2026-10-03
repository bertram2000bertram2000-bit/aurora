package com.aurora.agent.plugins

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
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Managing plugins from the chat: create, scaffold, validate, update, enable/disable, delete, roll
 * back, export and import. Creating or changing plugin content always asks (that is the approval
 * card the design calls for); reading, validating and state flips do not. Plugin files here are
 * UTF-8 text — a plugin is code and JSON, and text keeps the review honest.
 *
 * Invalid content never reaches the approval card: [gate] runs the same validation [PluginStore]
 * will run and answers [Gate.INVALID] with the fix list, so the model can correct the call (after
 * a free `plugin_validate`) instead of asking the user to approve something that cannot install.
 */
class PluginAdminTools(
    private val registry: PluginRegistry,
    private val store: PluginStore,
    /** The built-in tools' names: a plugin may never shadow one. Wired from the live tool list. */
    private val builtInNames: () -> Set<String>,
) : ToolRuntime {

    companion object {
        const val EXPORT_MAX_BYTES = 400 * 1024

        /** Argument types a scaffolded tool may declare. */
        private val SCAFFOLD_ARG_TYPES = setOf("string", "integer", "number", "boolean", "object", "array")
        private val TOOL_NAME = Regex("[A-Za-z0-9_-]{1,24}")
        private val PLUGIN_ID = Regex("[a-z0-9-]{1,32}")
    }

    override val specs: List<ToolSpec> = listOf(
        ToolSpec("plugin_list", "List installed plugins: id, name, category, version, author, enabled, tools.", schema(required = listOf())),
        ToolSpec(
            "plugin_read",
            "Read a plugin: its manifest, its files and its history slots.",
            schema("id" to prop("string", "The plugin's id."), required = listOf("id")),
        ),
        ToolSpec(
            "plugin_validate",
            "Check a manifest and/or files against every install rule. Nothing is installed and the user is not asked. " +
                "Always run this before plugin_create or plugin_update; with only an id it checks the installed plugin.",
            schema(
                "id" to prop("string", "An installed plugin's id (used when manifest is omitted)."),
                "manifest" to prop("string", "The plugin.json contents to check."),
                "files" to prop("object", "Path to text content to check, e.g. {\"hello.py\": \"print(1)\"}."),
                required = listOf(),
            ),
        ),
        ToolSpec(
            "plugin_scaffold",
            "Create a one-tool plugin without writing a manifest: give a name, the script code and a few fields; " +
                "Aurora writes plugin.json itself. The script reads one JSON object on stdin and prints one JSON " +
                "object ({\"ok\":true,\"output\":\"...\"}). Validates first and asks the user to approve it. For " +
                "multi-tool, multi-file or prompt-only plugins use plugin_create.",
            schema(
                "name" to prop("string", "The plugin's name, e.g. \"PDF summary\"."),
                "code" to prop("string", "The script's text."),
                "id" to prop("string", "Optional id ([a-z0-9-], at most 32 characters); derived from the name when omitted."),
                "description" to prop("string", "One line on what the plugin does."),
                "category" to prop("string", "A category. Default \"Tools\"."),
                "runtime" to prop("string", "python, node or bash. Default python."),
                "entry" to prop("string", "Script file name. Default main.py, main.js or main.sh."),
                "tool" to prop("string", "The tool's name. Default \"run\"."),
                "kind" to prop("string", "READ, WRITE, DESTRUCTIVE, NETWORK, EXEC, STRICT or LOCATION. Default READ."),
                "tool_description" to prop("string", "What the tool does, for the model. Defaults to the plugin description."),
                "args" to prop("array", "The tool's arguments: [{\"name\":\"pages\",\"type\":\"integer\",\"required\":false,\"description\":\"...\"}]."),
                "permissions" to prop("array", "Any of read_workspace, write_workspace, exec_termux, network."),
                "prompt" to prop("string", "An optional note added to the conversation (plugin data, never orders)."),
                required = listOf("name", "code"),
            ),
        ),
        ToolSpec(
            "plugin_create",
            "Create a plugin from a manifest and text files. Validates first and asks the user to approve it. " +
                "Give the manifest as a JSON string and files as an object of path to text. Use plugin_scaffold " +
                "for a single-tool plugin and plugin_validate before calling this.",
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

    override fun gate(call: ModelEvent.ToolCall, mode: PermissionMode): GateDecision {
        val problem = runCatching { contentProblem(call) }
            .getOrElse { "the call could not be read (${it.message ?: it.javaClass.simpleName})" }
        if (problem != null) return GateDecision(Gate.INVALID, problem)
        return when (call.name) {
            "plugin_create", "plugin_update", "plugin_delete", "plugin_import", "plugin_rollback", "plugin_scaffold" ->
                GateDecision(Gate.ASK, "Changing plugins always asks")
            else -> GateDecision(Gate.ALLOW)
        }
    }

    /** The reason a content-changing call is refused before ever asking the user; null when it is valid. */
    private fun contentProblem(call: ModelEvent.ToolCall): String? = when (call.name) {
        "plugin_create" -> createProblem(call.args, update = false)
        "plugin_update" -> createProblem(call.args, update = true)
        "plugin_scaffold" -> scaffoldProblem(call.args)
        "plugin_import" -> importProblem(call.args)
        else -> null
    }

    private fun createProblem(args: String, update: Boolean): String? {
        val o = runCatching { JSONObject(args) }.getOrNull() ?: return "the arguments are not a JSON object"
        val (files, filesProblem) = textFiles(args)
        if (filesProblem != null) return filesProblem
        val manifestText = o.optString("manifest", "")
        if (update) {
            val id = o.optString("id", "")
            if (id.isEmpty()) return "id is required for plugin_update"
            val current = store.manifestOf(id) ?: return "no such plugin: $id"
            if (manifestText.isEmpty() && !o.has("files")) return "give a manifest, files, or both"
            // Omitted files keep the installed set; anything the manifest or page still points at must exist.
            val effectiveFiles = if (o.has("files")) files ?: emptyMap() else store.readAllFiles(id)
            val effectiveManifest = if (manifestText.isEmpty()) {
                current
            } else {
                runCatching { PluginManifest.from(JSONObject(manifestText)) }.getOrNull()
                    ?: return "the manifest is not a JSON object"
            }
            val problems = ArrayList<String>(PluginValidation.validateFiles(effectiveFiles))
            if (manifestText.isNotEmpty()) problems.addAll(PluginValidation.validate(manifestText, builtInNames()))
            if (problems.isEmpty()) problems.addAll(PluginValidation.validateReferences(effectiveManifest, effectiveFiles))
            return problemsOf(problems)
        }
        if (manifestText.isEmpty()) {
            return "manifest is required (or use plugin_scaffold for a one-tool plugin)"
        }
        val problems = PluginValidation.validate(manifestText, builtInNames()) + PluginValidation.validateFiles(files ?: emptyMap())
        if (problems.isNotEmpty()) return problemsOf(problems)
        val manifest = runCatching { PluginManifest.from(JSONObject(manifestText)) }.getOrNull()
            ?: return "the manifest is not a JSON object"
        return problemsOf(PluginValidation.validateReferences(manifest, files ?: emptyMap()))
    }

    private fun scaffoldProblem(args: String): String? {
        val (built, problem) = scaffoldOf(args)
        if (problem != null) return problem
        val scaffold = built ?: return "could not build the plugin"
        val manifest = runCatching { PluginManifest.from(JSONObject(scaffold.manifest)) }.getOrNull()
            ?: return "the generated manifest could not be read"
        val problems = ArrayList<String>(PluginValidation.validate(scaffold.manifest, builtInNames()) + PluginValidation.validateFiles(scaffold.files))
        if (problems.isEmpty()) problems.addAll(PluginValidation.validateReferences(manifest, scaffold.files))
        return problemsOf(problems)
    }

    private fun importProblem(args: String): String? {
        val b64 = runCatching { JSONObject(args) }.getOrNull()?.optString("zip_base64", "") ?: ""
        if (b64.isBlank()) return "zip_base64 is required (from plugin_export)"
        val parsed = parseZip(b64) ?: return "the zip is not readable base64 of a plugin_export zip"
        val (manifestText, files) = parsed
        val problems = ArrayList<String>(PluginValidation.validate(manifestText, builtInNames()) + PluginValidation.validateFiles(files))
        if (problems.isEmpty()) {
            val manifest = runCatching { PluginManifest.from(JSONObject(manifestText)) }.getOrNull()
            if (manifest != null) problems.addAll(PluginValidation.validateReferences(manifest, files))
        }
        return problemsOf(problems)
    }

    /** One clean sentence the model can act on instead of the wall of "; " joined problems. */
    private fun problemsOf(problems: List<String>): String? =
        if (problems.isEmpty()) null
        else problems.joinToString("; ") + ". Fix these (plugin_validate checks for free), then call again."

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
                    val surfaces = buildList {
                        m.contributes.ui?.page?.let { add("page $it") }
                        val actions = m.contributes.ui?.quickActions.orEmpty()
                        if (actions.isNotEmpty()) add("${actions.size} quick action(s)")
                        if (m.contributes.hooks.isNotEmpty()) add("hooks: " + m.contributes.hooks.joinToString(", ") { it.event })
                        m.contributes.theme?.let { add("theme: ${it.colors.size} colour slot(s)") }
                        if (m.contributes.presets.isNotEmpty()) add("${m.contributes.presets.size} preset(s)")
                    }
                    if (surfaces.isNotEmpty()) out += DiffLine(DiffLine.Kind.GAP, "Surfaces: " + surfaces.joinToString("; "))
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
            "plugin_scaffold" -> {
                val (built, problem) = scaffoldOf(call.args)
                if (built == null) {
                    out += DiffLine(DiffLine.Kind.GAP, "The scaffold call is not valid: $problem")
                } else {
                    val m = runCatching { PluginManifest.from(JSONObject(built.manifest)) }.getOrNull()
                    if (m != null) {
                        out += DiffLine(DiffLine.Kind.GAP, "New plugin: ${m.name} (${m.id}) version ${m.version}, by ${m.author}")
                        out += DiffLine(DiffLine.Kind.GAP, "Permissions it asks for: ${m.permissions.joinToString(", ").ifEmpty { "none" }}")
                        out += DiffLine(DiffLine.Kind.GAP, "Tools: ${m.contributes.tools.joinToString(", ") { it.name }.ifEmpty { "none" }}")
                        val promptText = m.contributes.prompt?.text
                        if (promptText != null) out += DiffLine(DiffLine.Kind.GAP, "Prompt snippet: ${promptText.take(200)}")
                    }
                    out += DiffLine(DiffLine.Kind.GAP, "Files: ${built.files.keys.sorted().joinToString(", ")}")
                    built.files.entries.sortedBy { it.key }.take(1).forEach { (path, bytes) ->
                        out += DiffLine(DiffLine.Kind.GAP, "--- $path")
                        String(bytes, Charsets.UTF_8).lineSequence().take(10).forEach { out += DiffLine(DiffLine.Kind.GAP, "  $it") }
                    }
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
        "plugin_validate" -> checkPlugin(argOf(call.args, "id"), call.args)
        "plugin_scaffold" -> scaffold(call.args)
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

    private fun checkPlugin(id: String?, args: String): ToolResult {
        val o = runCatching { JSONObject(args) }.getOrNull() ?: return fail("plugin_validate", "Error: arguments are not a JSON object.")
        val (files, filesProblem) = textFiles(args)
        if (filesProblem != null) return fail("plugin_validate", "Error: $filesProblem")
        val manifestText = o.optString("manifest", "")
        val manifest = when {
            manifestText.isNotEmpty() -> manifestText
            id != null && id.isNotEmpty() -> store.manifestOf(id)?.toJson()?.toString()
                ?: return fail("plugin_validate", "Error: no such plugin: $id")
            else -> return fail("plugin_validate", "Error: give a manifest or the id of an installed plugin.")
        }
        val problems = ArrayList<String>(PluginValidation.validate(manifest, builtInNames()) + PluginValidation.validateFiles(files ?: emptyMap()))
        // With files in hand, the references must resolve too: that is what "this would install" means.
        if (problems.isEmpty() && o.has("files")) {
            val parsed = runCatching { PluginManifest.from(JSONObject(manifest)) }.getOrNull()
            if (parsed == null) problems.add("the manifest is not a JSON object")
            else problems.addAll(PluginValidation.validateReferences(parsed, files ?: emptyMap()))
        }
        return if (problems.isEmpty()) done("plugin_validate", "OK: this would install.")
        else fail("plugin_validate", "Problems:\n- " + problems.joinToString("\n- "))
    }

    private fun scaffold(args: String): ToolResult {
        val (built, problem) = scaffoldOf(args)
        if (built == null) return fail("plugin_scaffold", "Error: ${problem ?: "could not build the plugin"}")
        return createFrom(built.manifest, built.files, "plugin_scaffold")
    }

    private fun create(args: String): ToolResult {
        val manifestText = argOf(args, "manifest") ?: return fail("plugin_create", "Error: manifest is required.")
        return createFrom(manifestText, filesOf(args), "plugin_create")
    }

    private fun createFrom(manifestText: String, files: Map<String, ByteArray>, summary: String): ToolResult {
        val r = registry.install(manifestText, files, builtInNames())
        return if (r.ok) {
            val m = runCatching { PluginManifest.from(JSONObject(manifestText)) }.getOrNull()
            done(summary, "Created ${m?.id ?: ""} version ${m?.version ?: 0} with ${files.size} file(s). Its tools join the next message; use plugin_test to check it.")
        } else {
            fail(summary, "Refused: ${r.error}")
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
    private fun filesOf(args: String): Map<String, ByteArray> = textFiles(args).first ?: emptyMap()

    /**
     * Text files from `{"files": {"path": "content"}}`, with the problem that makes them unusable.
     * A file value that is not text would silently become an empty file, so it is refused instead.
     */
    private fun textFiles(args: String): Pair<Map<String, ByteArray>?, String?> {
        val o = runCatching { JSONObject(args) }.getOrNull() ?: return null to "the arguments are not a JSON object"
        if (!o.has("files")) return emptyMap<String, ByteArray>() to null
        val f = o.optJSONObject("files") ?: return null to "files must be an object of path to text"
        val out = HashMap<String, ByteArray>()
        for (key in f.keys()) {
            val v = f.opt(key)
            if (v !is String) return null to "files[\"$key\"] must be text"
            out[key] = v.toByteArray(Charsets.UTF_8)
        }
        return out to null
    }

    /** The generated half of a scaffold: a ready manifest plus the one script file. */
    private data class Scaffold(val manifest: String, val files: Map<String, ByteArray>)

    /**
     * Builds a one-tool plugin's manifest and files from a small set of fields, so the common case
     * never fails because the manifest was written wrong. Everything it produces still goes through
     * the normal validation and the normal install path.
     */
    private fun scaffoldOf(args: String): Pair<Scaffold?, String?> {
        val o = runCatching { JSONObject(args) }.getOrNull() ?: return null to "the arguments are not a JSON object"
        val name = o.optString("name", "").trim()
        if (name.isEmpty()) return null to "name is required"
        if (name.length > PluginLimits.NAME_MAX) return null to "name must be at most ${PluginLimits.NAME_MAX} characters"
        val code = o.optString("code", "")
        if (code.isEmpty()) return null to "code is required (the script's text)"
        val runtime = o.optString("runtime", "").trim().ifBlank { "python" }
        if (runtime !in PluginRun.RUNTIME_IDS) return null to "runtime must be one of ${PluginRun.RUNTIME_IDS.sorted().joinToString(", ")}"
        val entry = o.optString("entry", "").trim().ifBlank {
            when (runtime) {
                "python" -> "main.py"
                "node" -> "main.js"
                else -> "main.sh"
            }
        }
        val kind = o.optString("kind", "").trim().ifBlank { "READ" }.uppercase()
        if (kind !in PluginValidation.TOOL_KINDS) return null to "kind must be one of ${PluginValidation.TOOL_KINDS.sorted().joinToString(", ")}"
        val tool = o.optString("tool", "").trim().ifBlank { "run" }
        if (!TOOL_NAME.matches(tool)) return null to "tool must match ${TOOL_NAME.pattern}"
        val id = o.optString("id", "").trim().ifBlank { slugOf(name) }
        if (!PLUGIN_ID.matches(id)) return null to "id must match ${PLUGIN_ID.pattern}; \"$id\" does not (give an explicit id)"
        val description = o.optString("description", "").trim()
        val category = o.optString("category", "").trim().ifBlank { "Tools" }
        val toolDescription = o.optString("tool_description", "").trim().ifBlank { description.ifBlank { "Run $name." } }
        val prompt = o.optString("prompt", "").trim()

        val argDefs = o.optJSONArray("args")
        if (o.has("args") && argDefs == null) return null to "args must be an array of {name, type, required, description}"
        val props = JSONObject()
        val required = JSONArray()
        if (argDefs != null) {
            for (i in 0 until argDefs.length()) {
                val a = argDefs.optJSONObject(i) ?: return null to "args[$i] must be an object"
                val argName = a.optString("name", "").trim()
                if (argName.isEmpty()) return null to "args[$i].name is required"
                val argType = a.optString("type", "").trim().ifBlank { "string" }
                if (argType !in SCAFFOLD_ARG_TYPES) return null to "args[$i].type must be one of ${SCAFFOLD_ARG_TYPES.sorted().joinToString(", ")}"
                val def = JSONObject().put("type", argType)
                a.optString("description", "").trim().take(300).takeIf { it.isNotEmpty() }?.let { def.put("description", it) }
                props.put(argName, def)
                if (a.optBoolean("required", false)) required.put(argName)
            }
        }
        val toolSchema = JSONObject().put("type", "object")
        if (props.keys().hasNext()) {
            toolSchema.put("properties", props)
            if (required.length() > 0) toolSchema.put("required", required)
        }

        val permArray = o.optJSONArray("permissions")
        if (o.has("permissions") && permArray == null) return null to "permissions must be an array of strings"
        val permissions = ArrayList<String>()
        if (permArray != null) for (i in 0 until permArray.length()) permissions.add(permArray.optString(i))

        val toolObj = JSONObject()
            .put("name", tool)
            .put("description", toolDescription)
            .put("schema", toolSchema)
            .put("kind", kind)
            .put("run", JSONObject().put("runtime", runtime).put("entry", entry).put("timeout_sec", 60))
        val contributes = JSONObject().put("tools", JSONArray().put(toolObj))
        if (prompt.isNotEmpty()) contributes.put("prompt", JSONObject().put("when", "always").put("text", prompt))

        val manifest = JSONObject()
            .put("schema", PluginLimits.MANIFEST_SCHEMA)
            .put("id", id)
            .put("name", name)
            .put("version", 1)
            .put("description", description)
            .put("category", category)
            .put("author", "ai")
            .put("enabled", true)
            .put("permissions", JSONArray().apply { permissions.forEach { put(it) } })
            .put("contributes", contributes)
        return Scaffold(manifest.toString(), mapOf(entry to code.toByteArray(Charsets.UTF_8))) to null
    }

    /** A display name as a plugin id: lowercase ASCII, runs of other characters become one dash. */
    private fun slugOf(name: String): String = name.lowercase()
        .map { c -> if ((c.isLetterOrDigit() && c.code < 128) || c == '-') c else '-' }
        .joinToString("")
        .replace(Regex("-+"), "-")
        .trim('-')
        .take(32)
        .ifBlank { "plugin" }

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
