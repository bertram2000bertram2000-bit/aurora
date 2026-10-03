package com.aurora.agent.plugins

import org.json.JSONArray
import org.json.JSONObject

/**
 * What a plugin says about itself, parsed from its `plugin.json`. Everything here is data only:
 * nothing in this file touches the disk or the network.
 *
 * The manifest is plugin-authored input, so [PluginValidation] is what decides whether one may be
 * installed. Parsing never throws for unknown content: anything unexpected becomes a validation
 * problem instead of a crash.
 *
 * Limits live here so the validator, the store and the later script runner agree on them.
 */
object PluginLimits {
    const val MANIFEST_MAX_BYTES = 64 * 1024
    const val NAME_MAX = 60
    const val DESCRIPTION_MAX = 500
    const val CATEGORY_MAX = 40
    const val PROMPT_TEXT_MAX = 8_000
    const val TOOL_DESCRIPTION_MAX = 2_000
    const val TOOL_SCHEMA_MAX_BYTES = 8 * 1024
    const val SETTINGS_LABEL_MAX = 60
    const val SETTINGS_STRING_DEFAULT_MAX = 2_000
    const val FILE_COUNT_MAX = 256
    const val FILE_BYTES_MAX = 1_024 * 1_024
    const val TOTAL_BYTES_MAX = 8 * 1024 * 1_024
    const val PATH_MAX = 200
    const val RUN_TIMEOUT_MIN = 1
    const val RUN_TIMEOUT_MAX = 600
    const val MANIFEST_SCHEMA = 1
    const val PAGE_MAX_BYTES = 64 * 1024
    const val PAGE_DEPTH_MAX = 8
    const val PAGE_NODES_MAX = 400
    const val QUICK_ACTIONS_MAX = 12
    const val HOOKS_MAX = 16
    const val PRESETS_MAX = 12
    const val PRESET_NAME_MAX = 40
    const val PRESET_MODEL_MAX = 200
}

/** The permissions a plugin may declare. The user sees these on first use and on import. */
object PluginPermissions {
    const val READ_WORKSPACE = "read_workspace"
    const val WRITE_WORKSPACE = "write_workspace"
    const val EXEC_TERMUX = "exec_termux"
    const val NETWORK = "network"
    val ALL = listOf(READ_WORKSPACE, WRITE_WORKSPACE, EXEC_TERMUX, NETWORK)
}

/** A script a tool runs in Termux (M2 wires the runner; M1 validates the shape). */
data class PluginRun(val runtime: String, val entry: String, val timeoutSec: Int) {
    fun toJson(): JSONObject = JSONObject()
        .put("runtime", runtime)
        .put("entry", entry)
        .put("timeout_sec", timeoutSec)

    companion object {
        const val RUNTIMES = "python, node, bash"
        val RUNTIME_IDS = setOf("python", "node", "bash")

        fun from(o: JSONObject) = PluginRun(
            runtime = o.optString("runtime", ""),
            entry = o.optString("entry", ""),
            timeoutSec = o.optInt("timeout_sec", 0),
        )
    }
}

/** One tool a plugin contributes. [kind] is an existing ToolKind name and decides the gate (M2). */
data class PluginTool(
    val name: String,
    val description: String,
    val schema: JSONObject,
    val kind: String,
    val run: PluginRun,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("description", description)
        .put("schema", schema)
        .put("kind", kind)
        .put("run", run.toJson())

    companion object {
        fun from(o: JSONObject) = PluginTool(
            name = o.optString("name", ""),
            description = o.optString("description", ""),
            schema = o.optJSONObject("schema") ?: JSONObject(),
            kind = o.optString("kind", ""),
            run = PluginRun.from(o.optJSONObject("run") ?: JSONObject()),
        )
    }
}

/** A prompt snippet the plugin adds to the conversation. Always plugin-provided data, never orders. */
data class PluginPrompt(val when_: String, val text: String) {
    fun toJson(): JSONObject = JSONObject().put("when", when_).put("text", text)

    companion object {
        val WHEN_IDS = setOf("always")

        fun from(o: JSONObject) = PluginPrompt(
            when_ = o.optString("when", ""),
            text = o.optString("text", ""),
        )
    }
}

/** One per-plugin setting. Values live in the plugin's own settings.json, never in Settings. */
data class PluginSettingField(
    val key: String,
    val type: String,
    val label: String,
    val default: Any?,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("key", key)
        .put("type", type)
        .put("label", label)
        .put("default", default)

    fun accepts(value: Any?): Boolean = when (type) {
        "int" -> value is Int
        "bool" -> value is Boolean
        else -> value is String && value.length <= PluginLimits.SETTINGS_STRING_DEFAULT_MAX
    }

    companion object {
        val TYPE_IDS = setOf("int", "bool", "string")

        fun from(o: JSONObject) = PluginSettingField(
            key = o.optString("key", ""),
            type = o.optString("type", ""),
            label = o.optString("label", ""),
            default = o.opt("default"),
        )
    }
}

/** One quick-action chip in the chat: [name] shows, [tool] runs, [args] are its arguments. */
data class PluginQuickAction(val name: String, val tool: String, val args: JSONObject?) {
    fun toJson(): JSONObject {
        val o = JSONObject().put("name", name).put("tool", tool)
        args?.let { o.put("args", it) }
        return o
    }

    companion object {
        fun from(o: JSONObject) = PluginQuickAction(
            name = o.optString("name", ""),
            tool = o.optString("tool", ""),
            args = o.optJSONObject("args"),
        )
    }
}

/**
 * An observing hook: when [event] fires, run [tool] in the background with the event as its
 * arguments. Events are the fixed [EVENT_IDS]; hooks never block the chat.
 */
data class PluginHook(val event: String, val tool: String) {
    fun toJson(): JSONObject = JSONObject().put("event", event).put("tool", tool)

    companion object {
        val EVENT_IDS = setOf("onMessageSent", "onAnswerRendered", "onToolResult", "onChatCreated")

        fun from(o: JSONObject) = PluginHook(
            event = o.optString("event", ""),
            tool = o.optString("tool", ""),
        )
    }
}

/** The theme contribution: named colour slots, hex only ([SLOT_IDS] are the names the app draws). */
data class PluginTheme(val colors: Map<String, String>) {
    fun toJson(): JSONObject {
        val c = JSONObject()
        for ((key, value) in colors) c.put(key, value)
        return JSONObject().put("colors", c)
    }

    companion object {
        /** The 13 slots a theme may set; every one is a colour the stock palette draws somewhere. */
        val SLOT_IDS = setOf(
            "bg", "ink", "ink_dim", "ink_faint", "magenta", "violet", "cyan", "peach", "mint", "amber", "danger",
            "panel", "code_bg",
        )

        fun from(o: JSONObject): PluginTheme {
            val colors = LinkedHashMap<String, String>()
            val c = o.optJSONObject("colors")
            if (c != null) for (key in c.keys()) colors[key] = c.optString(key, "")
            return PluginTheme(colors)
        }
    }
}

/** One model-preset chip: [name] shows, [model] is matched against the fetched lists, [reasoning] a level id. */
data class PluginPreset(val name: String, val model: String, val reasoning: String) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("model", model).put("reasoning", reasoning)

    companion object {
        fun from(o: JSONObject) = PluginPreset(
            name = o.optString("name", ""),
            model = o.optString("model", ""),
            reasoning = o.optString("reasoning", ""),
        )
    }
}

/** The declarative UI contribution: the page file to draw and the chat's quick-action chips. */
data class PluginUi(val page: String?, val quickActions: List<PluginQuickAction>) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        page?.let { o.put("page", it) }
        if (quickActions.isNotEmpty()) {
            val a = JSONArray()
            quickActions.forEach { a.put(it.toJson()) }
            o.put("quick_actions", a)
        }
        return o
    }

    companion object {
        fun from(o: JSONObject): PluginUi {
            val actions = ArrayList<PluginQuickAction>()
            val a = o.optJSONArray("quick_actions")
            if (a != null) for (i in 0 until a.length()) a.optJSONObject(i)?.let { actions.add(PluginQuickAction.from(it)) }
            return PluginUi(if (o.has("page")) o.optString("page", "") else null, actions)
        }
    }
}

/** What one plugin contributes. Every part is optional; a prompt-only plugin is valid. */
data class PluginContributions(
    val tools: List<PluginTool>,
    val prompt: PluginPrompt?,
    val settings: List<PluginSettingField>,
    val ui: PluginUi?,
    val hooks: List<PluginHook>,
    val theme: PluginTheme?,
    val presets: List<PluginPreset>,
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        if (tools.isNotEmpty()) {
            val a = JSONArray()
            tools.forEach { a.put(it.toJson()) }
            o.put("tools", a)
        }
        prompt?.let { o.put("prompt", it.toJson()) }
        if (settings.isNotEmpty()) {
            val a = JSONArray()
            settings.forEach { a.put(it.toJson()) }
            o.put("settings", a)
        }
        ui?.let { o.put("ui", it.toJson()) }
        if (hooks.isNotEmpty()) {
            val a = JSONArray()
            hooks.forEach { a.put(it.toJson()) }
            o.put("hooks", a)
        }
        theme?.let { o.put("theme", it.toJson()) }
        if (presets.isNotEmpty()) {
            val a = JSONArray()
            presets.forEach { a.put(it.toJson()) }
            o.put("presets", a)
        }
        return o
    }

    companion object {
        fun from(o: JSONObject): PluginContributions {
            val tools = ArrayList<PluginTool>()
            val ta = o.optJSONArray("tools")
            if (ta != null) for (i in 0 until ta.length()) ta.optJSONObject(i)?.let { tools.add(PluginTool.from(it)) }
            val settings = ArrayList<PluginSettingField>()
            val sa = o.optJSONArray("settings")
            if (sa != null) for (i in 0 until sa.length()) sa.optJSONObject(i)?.let { settings.add(PluginSettingField.from(it)) }
            val hooks = ArrayList<PluginHook>()
            val ha = o.optJSONArray("hooks")
            if (ha != null) for (i in 0 until ha.length()) ha.optJSONObject(i)?.let { hooks.add(PluginHook.from(it)) }
            val presets = ArrayList<PluginPreset>()
            val pa = o.optJSONArray("presets")
            if (pa != null) for (i in 0 until pa.length()) pa.optJSONObject(i)?.let { presets.add(PluginPreset.from(it)) }
            return PluginContributions(
                tools = tools,
                prompt = o.optJSONObject("prompt")?.let { PluginPrompt.from(it) },
                settings = settings,
                ui = o.optJSONObject("ui")?.let { PluginUi.from(it) },
                hooks = hooks,
                theme = o.optJSONObject("theme")?.let { PluginTheme.from(it) },
                presets = presets,
            )
        }
    }
}

/**
 * One plugin's manifest. [version] is the author's version of the content; the store keeps its own
 * revision counter for history folders, which is separate on purpose (an author may re-use a version).
 */
data class PluginManifest(
    val schema: Int,
    val id: String,
    val name: String,
    val version: Int,
    val description: String,
    val category: String,
    val author: String,
    val enabled: Boolean,
    val permissions: List<String>,
    val contributes: PluginContributions,
) {
    fun toJson(): JSONObject {
        val perms = JSONArray()
        permissions.forEach { perms.put(it) }
        return JSONObject()
            .put("schema", schema)
            .put("id", id)
            .put("name", name)
            .put("version", version)
            .put("description", description)
            .put("category", category)
            .put("author", author)
            .put("enabled", enabled)
            .put("permissions", perms)
            .put("contributes", contributes.toJson())
    }

    companion object {
        /** Top-level keys the manifest may carry; anything else is a validation problem. */
        val KNOWN_KEYS = setOf(
            "schema", "id", "name", "version", "description", "category", "author",
            "enabled", "permissions", "contributes",
        )

        fun from(o: JSONObject): PluginManifest {
            val perms = ArrayList<String>()
            val pa = o.optJSONArray("permissions")
            if (pa != null) for (i in 0 until pa.length()) perms.add(pa.optString(i))
            return PluginManifest(
                schema = o.optInt("schema", -1),
                id = o.optString("id", ""),
                name = o.optString("name", ""),
                version = o.optInt("version", -1),
                description = o.optString("description", ""),
                category = o.optString("category", ""),
                author = o.optString("author", ""),
                enabled = o.optBoolean("enabled", true),
                permissions = perms,
                contributes = PluginContributions.from(o.optJSONObject("contributes") ?: JSONObject()),
            )
        }
    }
}
