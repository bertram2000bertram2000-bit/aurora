package com.aurora.agent.plugins

import org.json.JSONArray
import org.json.JSONObject

/**
 * One node of a plugin page, parsed from the page JSON. A page is what makes the app's own screens
 * plugin-authored: the manifest names a JSON file and the one renderer in `ui/plugins` draws it.
 *
 * The vocabulary is deliberately small and strict. [PluginPage.parse] checks every node, refuses
 * unknown types and keys, bounds depth, node count and text, and only accepts bindings that refer
 * to the plugin's own settings and tools. A page that fails any rule is a list of problems — never
 * a crash — and the renderer shows the problems instead of drawing.
 */
data class PluginPageNode(
    val type: String,
    /** text / title / label */
    val text: String? = null,
    /** text style id */
    val style: String? = null,
    /** the setting key a switch, text_field or dropdown is bound to */
    val setting: String? = null,
    val options: List<String> = emptyList(),
    /** the plugin tool a button runs */
    val tool: String? = null,
    val args: JSONObject? = null,
    val items: List<String> = emptyList(),
    val ordered: Boolean = false,
    val columns: List<String> = emptyList(),
    val rows: List<List<String>> = emptyList(),
    /** the plugin file an image is loaded from */
    val file: String? = null,
    val height: Int? = null,
    val children: List<PluginPageNode> = emptyList(),
)

object PluginPage {

    /** Every node type a page may contain. */
    val NODE_TYPES = setOf(
        "card", "text", "list", "switch", "text_field", "dropdown", "button", "table", "image", "row", "divider",
    )

    val TEXT_STYLES = setOf("title", "body", "label", "mono", "dim")

    private val TEXT_MAX = 2_000
    private val LABEL_MAX = 100
    private val LIST_ITEM_MAX = 500
    private val TABLE_CELL_MAX = 200
    private val ARGS_MAX_BYTES = 4 * 1024

    /** The parsed page: the nodes to draw, the problems that stop it, and the image files it names. */
    data class Doc(val nodes: List<PluginPageNode>, val problems: List<String>, val imageFiles: List<String>) {
        val ok: Boolean get() = problems.isEmpty()
    }

    /** Validates the page against [manifest] (settings and tool bindings). Empty list means drawable. */
    fun validate(text: String, manifest: PluginManifest): List<String> = parse(text, manifest).problems

    /**
     * Parses a page file. Never throws: bad JSON, bad nodes and bad bindings all become problems.
     * When [manifest] is given, bindings must name the plugin's own settings and tools.
     */
    fun parse(text: String, manifest: PluginManifest?): Doc {
        if (text.toByteArray(Charsets.UTF_8).size > PluginLimits.PAGE_MAX_BYTES) {
            return Doc(emptyList(), listOf("page is larger than ${PluginLimits.PAGE_MAX_BYTES} bytes"), emptyList())
        }
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return Doc(emptyList(), listOf("page is not a JSON object"), emptyList())
        val problems = ArrayList<String>()
        val images = ArrayList<String>()
        val state = WalkState(problems, images)
        val nodes = ArrayList<PluginPageNode>()
        for (key in keysOf(root)) {
            if (key != "nodes") problems.add("unknown page key: $key")
        }
        val arr = root.optJSONArray("nodes")
        if (arr == null) problems.add("nodes must be an array of page nodes")
        else nodes += parseChildren(arr, "nodes", 1, manifest, state)
        if (state.count > PluginLimits.PAGE_NODES_MAX) problems.add("page has more than ${PluginLimits.PAGE_NODES_MAX} nodes")
        return Doc(nodes, problems, images)
    }

    private class WalkState(val problems: MutableList<String>, val images: MutableList<String>) {
        var count = 0
    }

    /** The keys of a JSON object as a list (the stub and Android both expose keys() this way). */
    private fun keysOf(o: JSONObject): List<String> {
        val out = ArrayList<String>()
        val it = o.keys()
        while (it.hasNext()) out.add(it.next())
        return out
    }

    private fun parseChildren(arr: JSONArray, path: String, depth: Int, manifest: PluginManifest?, state: WalkState): List<PluginPageNode> {
        if (depth > PluginLimits.PAGE_DEPTH_MAX) {
            state.problems.add("$path: nested deeper than ${PluginLimits.PAGE_DEPTH_MAX} levels")
            return emptyList()
        }
        val out = ArrayList<PluginPageNode>()
        for (i in 0 until arr.length()) {
            val o = arr.opt(i)
            if (o !is JSONObject) {
                state.problems.add("$path[$i]: must be an object")
                continue
            }
            parseNode(o, "$path[$i]", depth, manifest, state)?.let { out.add(it) }
        }
        return out
    }

    private fun parseNode(o: JSONObject, path: String, depth: Int, manifest: PluginManifest?, state: WalkState): PluginPageNode? {
        state.count++
        if (state.count > PluginLimits.PAGE_NODES_MAX) return null
        val type = o.opt("type")
        if (type !is String || type !in NODE_TYPES) {
            state.problems.add("$path: type must be one of ${NODE_TYPES.sorted()}")
            return null
        }
        val problems = state.problems
        val settings = manifest?.contributes?.settings?.associateBy { it.key }
        val toolNames = manifest?.contributes?.tools?.map { it.name }?.toSet()

        fun refuse(allowed: Set<String>) {
            for (k in keysOf(o)) if (k !in allowed) problems.add("$path: unknown key: $k")
        }
        fun string(key: String, max: Int, required: Boolean = true): String? {
            if (!o.has(key)) {
                if (required) problems.add("$path: $key is required")
                return null
            }
            val v = o.opt(key)
            if (v !is String) {
                problems.add("$path: $key must be text")
                return null
            }
            if (v.isEmpty() || v.length > max) {
                problems.add("$path: $key must be 1..$max characters")
                return null
            }
            return v
        }
        fun binding(key: String, expect: Set<String>): String? {
            val k = string(key, PluginLimits.PATH_MAX.coerceAtMost(64)) ?: return null
            if (manifest != null) {
                val field = settings?.get(k)
                if (field == null) problems.add("$path: setting \"$k\" is not one of the plugin's settings")
                else if (field.type !in expect) problems.add("$path: setting \"$k\" is ${field.type}, not ${expect.sorted().joinToString(" or ")}")
            }
            return k
        }

        return when (type) {
            "card" -> {
                refuse(setOf("type", "title", "children"))
                val title = string("title", LABEL_MAX, required = false)
                val children = o.optJSONArray("children")
                if (children == null) { problems.add("$path: children must be an array"); null }
                else PluginPageNode(type = type, text = title, children = parseChildren(children, "$path.children", depth + 1, manifest, state))
            }
            "row" -> {
                refuse(setOf("type", "children"))
                val children = o.optJSONArray("children")
                if (children == null) { problems.add("$path: children must be an array"); null }
                else PluginPageNode(type = type, children = parseChildren(children, "$path.children", depth + 1, manifest, state))
            }
            "text" -> {
                refuse(setOf("type", "text", "style"))
                val t = string("text", TEXT_MAX) ?: return null
                var style: String? = null
                if (o.has("style")) {
                    val s = o.opt("style")
                    if (s !is String || s !in TEXT_STYLES) problems.add("$path: style must be one of ${TEXT_STYLES.sorted()}")
                    else style = s
                }
                PluginPageNode(type = type, text = t, style = style)
            }
            "list" -> {
                refuse(setOf("type", "items", "ordered"))
                val items = o.opt("items")
                if (items !is JSONArray) { problems.add("$path: items must be an array of text"); return null }
                if (items.length() == 0 || items.length() > 100) { problems.add("$path: items must hold 1..100 entries"); return null }
                val out = ArrayList<String>()
                for (i in 0 until items.length()) {
                    val v = items.opt(i)
                    if (v !is String || v.isEmpty() || v.length > LIST_ITEM_MAX) { problems.add("$path: items[$i] must be 1..$LIST_ITEM_MAX characters"); return null }
                    out.add(v)
                }
                PluginPageNode(type = type, items = out, ordered = o.optBoolean("ordered", false))
            }
            "switch" -> {
                refuse(setOf("type", "setting", "label"))
                val setting = binding("setting", setOf("bool")) ?: return null
                PluginPageNode(type = type, setting = setting, text = string("label", LABEL_MAX, required = false))
            }
            "text_field" -> {
                refuse(setOf("type", "setting", "label"))
                val setting = binding("setting", setOf("string", "int")) ?: return null
                PluginPageNode(type = type, setting = setting, text = string("label", LABEL_MAX, required = false))
            }
            "dropdown" -> {
                refuse(setOf("type", "setting", "options", "label"))
                val options = o.opt("options")
                if (options !is JSONArray) { problems.add("$path: options must be an array of text"); return null }
                if (options.length() == 0 || options.length() > 50) { problems.add("$path: options must hold 1..50 entries"); return null }
                val out = ArrayList<String>()
                for (i in 0 until options.length()) {
                    val v = options.opt(i)
                    if (v !is String || v.isEmpty() || v.length > LABEL_MAX) { problems.add("$path: options[$i] must be 1..$LABEL_MAX characters"); return null }
                    out.add(v)
                }
                val setting = binding("setting", setOf("string")) ?: return null
                if (manifest != null) {
                    val field = manifest.contributes.settings.find { it.key == setting }
                    val def = field?.default
                    if (def is String && def !in out) problems.add("$path: the setting's default \"$def\" is not one of the options")
                }
                PluginPageNode(type = type, setting = setting, options = out, text = string("label", LABEL_MAX, required = false))
            }
            "button" -> {
                refuse(setOf("type", "label", "tool", "args"))
                val label = string("label", LABEL_MAX) ?: return null
                val tool = string("tool", 24) ?: return null
                if (manifest != null && toolNames?.contains(tool) != true) problems.add("$path: tool \"$tool\" is not one of the plugin's tools")
                var args: JSONObject? = null
                if (o.has("args")) {
                    val v = o.opt("args")
                    if (v !is JSONObject) problems.add("$path: args must be an object")
                    else if (v.toString().toByteArray(Charsets.UTF_8).size > ARGS_MAX_BYTES) problems.add("$path: args is larger than $ARGS_MAX_BYTES bytes")
                    else args = v
                }
                PluginPageNode(type = type, text = label, tool = tool, args = args)
            }
            "table" -> {
                refuse(setOf("type", "columns", "rows"))
                val columns = o.opt("columns")
                if (columns !is JSONArray) { problems.add("$path: columns must be an array of text"); return null }
                if (columns.length() == 0 || columns.length() > 8) { problems.add("$path: columns must hold 1..8 names"); return null }
                val cols = ArrayList<String>()
                for (i in 0 until columns.length()) {
                    val v = columns.opt(i)
                    if (v !is String || v.isEmpty() || v.length > LABEL_MAX) { problems.add("$path: columns[$i] must be 1..$LABEL_MAX characters"); return null }
                    cols.add(v)
                }
                val rows = o.opt("rows")
                if (rows !is JSONArray) { problems.add("$path: rows must be an array of arrays"); return null }
                if (rows.length() > 200) { problems.add("$path: rows holds more than 200 entries"); return null }
                val out = ArrayList<List<String>>()
                for (r in 0 until rows.length()) {
                    val row = rows.opt(r)
                    if (row !is JSONArray) { problems.add("$path: rows[$r] must be an array"); return null }
                    if (row.length() != cols.size) { problems.add("$path: rows[$r] has ${row.length()} cells for ${cols.size} columns"); return null }
                    val cells = ArrayList<String>()
                    for (c in 0 until row.length()) {
                        val v = row.opt(c)
                        if (v !is String || v.length > TABLE_CELL_MAX) { problems.add("$path: rows[$r][$c] must be text of at most $TABLE_CELL_MAX characters"); return null }
                        cells.add(v)
                    }
                    out.add(cells)
                }
                PluginPageNode(type = type, columns = cols, rows = out)
            }
            "image" -> {
                refuse(setOf("type", "file", "height"))
                val file = string("file", PluginLimits.PATH_MAX) ?: return null
                if (!PluginValidation.isSafeRelPath(file)) { problems.add("$path: file must be a safe relative path"); return null }
                var height: Int? = null
                if (o.has("height")) {
                    val v = o.opt("height")
                    val h = (v as? Number)?.toInt()
                    if (h == null || h < 24 || h > 600) problems.add("$path: height must be a number from 24 to 600") else height = h
                }
                state.images.add(file)
                PluginPageNode(type = type, file = file, height = height)
            }
            else -> {
                refuse(setOf("type"))
                PluginPageNode(type = "divider")
            }
        }
    }
}
