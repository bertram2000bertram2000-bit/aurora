package com.aurora.agent.plugins

import com.aurora.agent.model.ReasoningLevel
import org.json.JSONArray
import org.json.JSONObject

/**
 * Decides whether a plugin manifest may be installed. Plugin text is untrusted input: every rule
 * here is one the user relies on when they see "this plugin asks for these permissions".
 *
 * Returns human-readable problems; an empty list means the manifest is installable. Nothing is
 * thrown for bad input — a malformed manifest is a list of problems, never a crash.
 */
object PluginValidation {

    /**
     * The tool kinds a manifest may name. These are the [com.aurora.agent.tools.ToolKind] names;
     * M2 maps them with `ToolKind.valueOf` when the gate is built, which is where the two lists
     * are tied together (the tools package would drag half the app into this file's tests).
     */
    val TOOL_KINDS = setOf("READ", "WRITE", "DESTRUCTIVE", "NETWORK", "EXEC", "STRICT", "LOCATION")

    /** Settings keys a plugin may not use: they would read like app-level switches. */
    private val RESERVED_SETTING_KEYS = setOf("enabled", "permission_mode", "safe_mode", "read_only")

    private val ID = Regex("[a-z0-9-]{1,32}")
    private val TOOL_NAME = Regex("[A-Za-z0-9_-]{1,24}")
    private val SETTING_KEY = Regex("[a-z0-9_]{1,32}")

    /**
     * Names authors and models reach for when they mean one of the real keys. The hint is only ever
     * appended to the problem, never accepted instead: the manifest still has exactly one spelling.
     */
    private val TOP_LEVEL_HINTS = mapOf(
        "tools" to "contributes", "contributions" to "contributes", "permission" to "permissions",
        "title" to "name", "desc" to "description", "plugin_id" to "id", "author_name" to "author",
    )
    private val CONTRIBUTES_HINTS = mapOf(
        "tool" to "tools", "prompts" to "prompt", "setting" to "settings", "hook" to "hooks",
        "preset" to "presets", "colors" to "theme", "colours" to "theme", "screens" to "ui",
    )
    private val UI_HINTS = mapOf("actions" to "quick_actions", "quick" to "quick_actions", "screen" to "page")
    private val QUICK_HINTS = mapOf("label" to "name", "title" to "name", "plugin_id" to "tool")
    private val HOOK_HINTS = mapOf("on" to "event", "when" to "event", "tool_name" to "tool")
    private val THEME_HINTS = mapOf("colours" to "colors", "color" to "colors", "colours_map" to "colors")
    private val PRESET_HINTS = mapOf("model_id" to "model", "level" to "reasoning", "title" to "name")
    private val TOOL_HINTS = mapOf(
        "parameters" to "schema", "args" to "schema", "input_schema" to "schema",
        "type" to "kind", "script" to "run", "runtime" to "run", "entry" to "run",
        "timeout" to "run", "timeout_sec" to "run",
    )
    private val RUN_HINTS = mapOf(
        "timeout" to "timeout_sec", "timeout_seconds" to "timeout_sec", "limit" to "timeout_sec",
        "script" to "entry", "file" to "entry", "main" to "entry", "path" to "entry",
        "language" to "runtime", "lang" to "runtime", "interpreter" to "runtime",
    )
    private val PROMPT_HINTS = mapOf("trigger" to "when", "content" to "text", "message" to "text", "prompt" to "text")
    private val SETTINGS_HINTS = mapOf(
        "default_value" to "default", "value" to "default", "name" to "key",
        "title" to "label", "description" to "label",
    )

    private fun hint(key: String, aliases: Map<String, String>): String =
        aliases[key]?.let { " (did you mean \"$it\"?)" } ?: ""


    /** A relative path inside a plugin folder: no absolutes, no `..`, no backslashes, no NUL. */
    fun isSafeRelPath(path: String): Boolean {
        if (path.isEmpty() || path.length > PluginLimits.PATH_MAX) return false
        if (path.startsWith("/") || path.contains('\\') || path.contains(':')) return false
        if (path.any { it.code < 32 }) return false
        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." || it.length > 255 }) return false
        return true
    }

    /** File-set rules for the files that come with a manifest (paths, counts, sizes). */
    fun validateFiles(files: Map<String, ByteArray>): List<String> {
        val problems = ArrayList<String>()
        if (files.size > PluginLimits.FILE_COUNT_MAX) problems.add("too many files (${files.size} > ${PluginLimits.FILE_COUNT_MAX})")
        var total = 0L
        for ((path, bytes) in files) {
            if (!isSafeRelPath(path)) problems.add("file path is not a safe relative path: $path")
            if (bytes.size > PluginLimits.FILE_BYTES_MAX) problems.add("file is larger than ${PluginLimits.FILE_BYTES_MAX} bytes: $path")
            total += bytes.size
        }
        if (total > PluginLimits.TOTAL_BYTES_MAX) problems.add("files are larger than ${PluginLimits.TOTAL_BYTES_MAX} bytes in total")
        return problems
    }

    /** A theme colour: `#RRGGBB` or `#AARRGGBB`, hex only, nothing else. */
    fun isHexColor(value: String): Boolean =
        Regex("^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$").matches(value)

    /**
     * The manifest's references against the files that will sit next to it: every tool entry must be
     * a file, and a named page must exist, parse and have its images present. This is what keeps a
     * saved manifest from pointing at nothing — the plugin can never half-install.
     */
    fun validateReferences(manifest: PluginManifest, files: Map<String, ByteArray>): List<String> {
        val problems = ArrayList<String>()
        for ((i, tool) in manifest.contributes.tools.withIndex()) {
            if (tool.run.entry.isNotEmpty() && !files.containsKey(tool.run.entry)) {
                problems.add("tools[$i]: run.entry \"${tool.run.entry}\" is not one of the plugin's files")
            }
        }
        val page = manifest.contributes.ui?.page
        if (page != null) {
            val bytes = files[page]
            if (bytes == null) {
                problems.add("ui: page \"$page\" is not one of the plugin's files")
            } else {
                val parsed = PluginPage.parse(String(bytes, Charsets.UTF_8), manifest)
                problems.addAll(parsed.problems)
                for (image in parsed.imageFiles.sorted().distinct()) {
                    if (!files.containsKey(image)) problems.add("page: image \"$image\" is not one of the plugin's files")
                }
            }
        }
        return problems
    }

    fun validate(manifestText: String, builtInToolNames: Set<String>): List<String> {
        val problems = ArrayList<String>()
        val bytes = manifestText.toByteArray(Charsets.UTF_8)
        if (bytes.size > PluginLimits.MANIFEST_MAX_BYTES) {
            return listOf("manifest is larger than ${PluginLimits.MANIFEST_MAX_BYTES} bytes")
        }
        val o = runCatching { JSONObject(manifestText) }.getOrElse {
            return listOf("manifest is not a JSON object")
        }
        for (key in o.keys()) {
            if (key !in PluginManifest.KNOWN_KEYS) problems.add("unknown key: $key${hint(key, TOP_LEVEL_HINTS)}")
        }

        val schema = o.optInt("schema", -1)
        if (schema != PluginLimits.MANIFEST_SCHEMA) problems.add("schema must be ${PluginLimits.MANIFEST_SCHEMA}")

        val id = o.optString("id", "")
        if (!ID.matches(id)) problems.add("id must match ${ID.pattern}")

        val name = o.optString("name", "")
        if (name.isEmpty() || name.length > PluginLimits.NAME_MAX) problems.add("name must be 1..${PluginLimits.NAME_MAX} characters")

        val version = o.optInt("version", -1)
        if (version < 1) problems.add("version must be a positive integer")

        val description = o.optString("description", "")
        if (description.length > PluginLimits.DESCRIPTION_MAX) problems.add("description must be at most ${PluginLimits.DESCRIPTION_MAX} characters")

        val category = o.optString("category", "")
        if (category.isEmpty() || category.length > PluginLimits.CATEGORY_MAX) problems.add("category must be 1..${PluginLimits.CATEGORY_MAX} characters")

        if (o.optString("author", "") !in setOf("ai", "you")) problems.add("author must be \"ai\" or \"you\"")

        if (o.has("enabled") && o.opt("enabled") !is Boolean) problems.add("enabled must be true or false")

        val perms = o.optJSONArray("permissions")
        val seenPerms = HashSet<String>()
        if (perms != null) {
            for (i in 0 until perms.length()) {
                val p = perms.optString(i)
                if (p !in PluginPermissions.ALL) problems.add("unknown permission: $p")
                if (!seenPerms.add(p)) problems.add("permission listed twice: $p")
            }
        }

        val contributes = o.optJSONObject("contributes")
        if (o.has("contributes") && contributes == null) {
            problems.add("contributes must be an object")
        }
        if (contributes != null) validateContributions(contributes, builtInToolNames, problems)
        return problems
    }

    private fun validateContributions(c: JSONObject, builtInToolNames: Set<String>, problems: MutableList<String>) {
        for (key in c.keys()) {
            if (key !in setOf("tools", "prompt", "settings", "ui", "hooks", "theme", "presets")) {
                problems.add("unknown contributes key: $key${hint(key, CONTRIBUTES_HINTS)}")
            }
        }

        val toolNames = HashSet<String>()
        val tools = c.optJSONArray("tools")
        if (c.has("tools") && tools == null) problems.add("contributes.tools must be an array")
        if (tools != null) {
            for (i in 0 until tools.length()) {
                val t = tools.optJSONObject(i)
                if (t == null) { problems.add("tools[$i] must be an object"); continue }
                for (key in t.keys()) {
                    if (key !in setOf("name", "description", "schema", "kind", "run")) problems.add("tools[$i]: unknown key: $key${hint(key, TOOL_HINTS)}")
                }
                val tn = t.optString("name", "")
                when {
                    !TOOL_NAME.matches(tn) -> problems.add("tools[$i]: name must match ${TOOL_NAME.pattern}")
                    tn in builtInToolNames -> problems.add("tools[$i]: $tn is the name of a built-in tool")
                    !toolNames.add(tn) -> problems.add("tools[$i]: tool name listed twice: $tn")
                }
                val desc = t.optString("description", "")
                if (desc.isEmpty() || desc.length > PluginLimits.TOOL_DESCRIPTION_MAX) {
                    problems.add("tools[$i]: description must be 1..${PluginLimits.TOOL_DESCRIPTION_MAX} characters")
                }
                val schema = t.optJSONObject("schema")
                if (schema == null) problems.add("tools[$i]: schema must be an object")
                else if (schema.toString().toByteArray(Charsets.UTF_8).size > PluginLimits.TOOL_SCHEMA_MAX_BYTES) {
                    problems.add("tools[$i]: schema is larger than ${PluginLimits.TOOL_SCHEMA_MAX_BYTES} bytes")
                } else validateSchema(schema, i, problems)
                val kind = t.optString("kind", "")
                if (kind !in TOOL_KINDS) problems.add("tools[$i]: kind must be one of ${TOOL_KINDS.sorted()}")
                validateRun(t.optJSONObject("run"), i, problems)
            }
        }

        val prompt = c.optJSONObject("prompt")
        if (c.has("prompt") && prompt == null) problems.add("contributes.prompt must be an object")
        if (prompt != null) {
            for (key in prompt.keys()) {
                if (key !in setOf("when", "text")) problems.add("prompt: unknown key: $key${hint(key, PROMPT_HINTS)}")
            }
            if (prompt.optString("when", "") !in PluginPrompt.WHEN_IDS) {
                problems.add("prompt: when must be one of ${PluginPrompt.WHEN_IDS.sorted()}")
            }
            val text = prompt.optString("text", "")
            if (text.isEmpty() || text.length > PluginLimits.PROMPT_TEXT_MAX) {
                problems.add("prompt: text must be 1..${PluginLimits.PROMPT_TEXT_MAX} characters")
            }
        }

        val settings = c.optJSONArray("settings")
        if (c.has("settings") && settings == null) problems.add("contributes.settings must be an array")
        val settingKeys = HashSet<String>()
        if (settings != null) {
            for (i in 0 until settings.length()) {
                val s = settings.optJSONObject(i)
                if (s == null) { problems.add("settings[$i] must be an object"); continue }
                for (key in s.keys()) {
                    if (key !in setOf("key", "type", "label", "default")) problems.add("settings[$i]: unknown key: $key${hint(key, SETTINGS_HINTS)}")
                }
                val key = s.optString("key", "")
                when {
                    !SETTING_KEY.matches(key) -> problems.add("settings[$i]: key must match ${SETTING_KEY.pattern}")
                    key in RESERVED_SETTING_KEYS || key.startsWith("aurora") -> problems.add("settings[$i]: $key is a reserved key")
                    !settingKeys.add(key) -> problems.add("settings[$i]: key listed twice: $key")
                }
                val type = s.optString("type", "")
                if (type !in PluginSettingField.TYPE_IDS) problems.add("settings[$i]: type must be one of ${PluginSettingField.TYPE_IDS.sorted()}")
                val label = s.optString("label", "")
                if (label.isEmpty() || label.length > PluginLimits.SETTINGS_LABEL_MAX) {
                    problems.add("settings[$i]: label must be 1..${PluginLimits.SETTINGS_LABEL_MAX} characters")
                }
                if (!s.has("default")) problems.add("settings[$i]: default is required")
                else if (!PluginSettingField.from(s).accepts(s.opt("default"))) {
                    problems.add("settings[$i]: default does not match type $type")
                }
            }
        }

        val ui = c.optJSONObject("ui")
        if (c.has("ui") && ui == null) problems.add("contributes.ui must be an object")
        if (ui != null) {
            for (key in ui.keys()) {
                if (key !in setOf("page", "quick_actions")) problems.add("ui: unknown key: $key${hint(key, UI_HINTS)}")
            }
            if (ui.has("page") && !isSafeRelPath(ui.optString("page", ""))) {
                problems.add("ui: page must be a safe relative path")
            }
            val actions = ui.optJSONArray("quick_actions")
            if (ui.has("quick_actions") && actions == null) problems.add("ui: quick_actions must be an array")
            if (actions != null) {
                if (actions.length() > PluginLimits.QUICK_ACTIONS_MAX) {
                    problems.add("ui: at most ${PluginLimits.QUICK_ACTIONS_MAX} quick actions")
                }
                for (i in 0 until actions.length()) {
                    val a = actions.optJSONObject(i)
                    if (a == null) { problems.add("quick_actions[$i] must be an object"); continue }
                    for (key in a.keys()) {
                        if (key !in setOf("name", "tool", "args")) problems.add("quick_actions[$i]: unknown key: $key${hint(key, QUICK_HINTS)}")
                    }
                    val n = a.optString("name", "")
                    if (n.isEmpty() || n.length > 40) problems.add("quick_actions[$i]: name must be 1..40 characters")
                    val tool = a.optString("tool", "")
                    if (tool.isEmpty()) problems.add("quick_actions[$i]: tool is required (the plugin tool the chip runs)")
                    else if (!TOOL_NAME.matches(tool)) problems.add("quick_actions[$i]: tool must match ${TOOL_NAME.pattern}")
                    else if (tool !in toolNames) problems.add("quick_actions[$i]: tool \"$tool\" is not one of the plugin's tools")
                    if (a.has("args")) {
                        val args = a.opt("args")
                        if (args !is JSONObject) problems.add("quick_actions[$i]: args must be an object")
                        else if (args.toString().toByteArray(Charsets.UTF_8).size > 4 * 1024) problems.add("quick_actions[$i]: args is larger than 4096 bytes")
                    }
                }
            }
        }

        val hooks = c.optJSONArray("hooks")
        if (c.has("hooks") && hooks == null) problems.add("contributes.hooks must be an array")
        if (hooks != null) {
            if (hooks.length() > PluginLimits.HOOKS_MAX) problems.add("hooks: at most ${PluginLimits.HOOKS_MAX} entries")
            val seen = HashSet<String>()
            for (i in 0 until hooks.length()) {
                val h = hooks.optJSONObject(i)
                if (h == null) { problems.add("hooks[$i] must be an object"); continue }
                for (key in h.keys()) {
                    if (key !in setOf("event", "tool")) problems.add("hooks[$i]: unknown key: $key${hint(key, HOOK_HINTS)}")
                }
                val event = h.optString("event", "")
                if (event !in PluginHook.EVENT_IDS) problems.add("hooks[$i]: event must be one of ${PluginHook.EVENT_IDS.sorted()}")
                val tool = h.optString("tool", "")
                when {
                    tool.isEmpty() -> problems.add("hooks[$i]: tool is required")
                    !TOOL_NAME.matches(tool) -> problems.add("hooks[$i]: tool must match ${TOOL_NAME.pattern}")
                    tool !in toolNames -> problems.add("hooks[$i]: tool \"$tool\" is not one of the plugin's tools")
                    !seen.add("$event|$tool") -> problems.add("hooks[$i]: the same event and tool are listed twice")
                }
            }
        }

        val theme = c.optJSONObject("theme")
        if (c.has("theme") && theme == null) problems.add("contributes.theme must be an object")
        if (theme != null) {
            for (key in theme.keys()) {
                if (key != "colors") problems.add("theme: unknown key: $key${hint(key, THEME_HINTS)}")
            }
            val colors = theme.optJSONObject("colors")
            if (theme.has("colors") && colors == null) problems.add("theme.colors must be an object of slot to hex colour")
            if (colors != null) {
                for (slot in colors.keys()) {
                    if (slot !in PluginTheme.SLOT_IDS) {
                        problems.add("theme.colors: unknown slot: $slot (slots: ${PluginTheme.SLOT_IDS.sorted().joinToString(", ")})")
                    }
                    val value = colors.opt(slot)
                    if (value !is String || !isHexColor(value)) {
                        problems.add("theme.colors.$slot must be a hex colour like #RRGGBB or #AARRGGBB")
                    }
                }
            }
        }

        val presets = c.optJSONArray("presets")
        if (c.has("presets") && presets == null) problems.add("contributes.presets must be an array")
        if (presets != null) {
            if (presets.length() > PluginLimits.PRESETS_MAX) problems.add("presets: at most ${PluginLimits.PRESETS_MAX} entries")
            val names = HashSet<String>()
            for (i in 0 until presets.length()) {
                val p = presets.optJSONObject(i)
                if (p == null) { problems.add("presets[$i] must be an object"); continue }
                for (key in p.keys()) {
                    if (key !in setOf("name", "model", "reasoning")) problems.add("presets[$i]: unknown key: $key${hint(key, PRESET_HINTS)}")
                }
                val name = p.optString("name", "")
                if (name.isEmpty() || name.length > PluginLimits.PRESET_NAME_MAX) {
                    problems.add("presets[$i]: name must be 1..${PluginLimits.PRESET_NAME_MAX} characters")
                } else if (!names.add(name)) {
                    problems.add("presets[$i]: name listed twice: $name")
                }
                val model = p.optString("model", "")
                if (model.isEmpty() || model.length > PluginLimits.PRESET_MODEL_MAX) {
                    problems.add("presets[$i]: model must be 1..${PluginLimits.PRESET_MODEL_MAX} characters")
                }
                val reasoning = p.optString("reasoning", "")
                val level = ReasoningLevel.entries.firstOrNull { it.id.equals(reasoning, ignoreCase = true) }
                if (level == null) problems.add("presets[$i]: reasoning must be one of ${ReasoningLevel.entries.joinToString(", ") { it.id }}")
            }
        }
    }

    /**
     * The shape a tool's argument schema must have. Providers accept far more JSON Schema than a
     * tool call needs, but a malformed schema can make every request that carries it fail, so the
     * rules stay to what a tool call actually uses: an object with named properties and a `required`
     * list of their names.
     */
    private fun validateSchema(schema: JSONObject, toolIndex: Int, problems: MutableList<String>) {
        if (schema.has("type")) {
            val type = schema.opt("type")
            when {
                type !is String -> problems.add("tools[$toolIndex]: schema.type must be the string \"object\"")
                type != "object" -> problems.add("tools[$toolIndex]: schema.type must be \"object\" (a tool's arguments are one object)")
            }
        }
        if (schema.has("properties")) {
            val props = schema.opt("properties")
            if (props !is JSONObject) {
                problems.add("tools[$toolIndex]: schema.properties must be an object of property definitions")
            } else {
                for (key in props.keys()) {
                    if (props.opt(key) !is JSONObject) problems.add("tools[$toolIndex]: schema.properties.$key must be an object")
                }
            }
        }
        if (schema.has("required")) {
            val required = schema.opt("required")
            if (required !is JSONArray) {
                problems.add("tools[$toolIndex]: schema.required must be an array of property names")
            } else {
                for (i in 0 until required.length()) {
                    if (required.opt(i) !is String) {
                        problems.add("tools[$toolIndex]: schema.required must contain only property names")
                        break
                    }
                }
            }
        }
        if (schema.has("additionalProperties") && schema.opt("additionalProperties") !is Boolean) {
            problems.add("tools[$toolIndex]: schema.additionalProperties must be true or false")
        }
    }

    private fun validateRun(run: JSONObject?, toolIndex: Int, problems: MutableList<String>) {
        if (run == null) { problems.add("tools[$toolIndex]: run must be an object"); return }
        for (key in run.keys()) {
            if (key !in setOf("runtime", "entry", "timeout_sec")) problems.add("tools[$toolIndex]: run: unknown key: $key${hint(key, RUN_HINTS)}")
        }
        if (run.optString("runtime", "") !in PluginRun.RUNTIME_IDS) {
            problems.add("tools[$toolIndex]: run.runtime must be one of ${PluginRun.RUNTIME_IDS.sorted()}")
        }
        val entry = run.optString("entry", "")
        if (!isSafeRelPath(entry)) problems.add("tools[$toolIndex]: run.entry must be a safe relative path")
        val timeout = run.optInt("timeout_sec", 0)
        if (timeout < PluginLimits.RUN_TIMEOUT_MIN || timeout > PluginLimits.RUN_TIMEOUT_MAX) {
            problems.add("tools[$toolIndex]: run.timeout_sec must be ${PluginLimits.RUN_TIMEOUT_MIN}..${PluginLimits.RUN_TIMEOUT_MAX}")
        }
    }
}
