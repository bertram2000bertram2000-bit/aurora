import com.aurora.agent.plugins.PluginLimits
import com.aurora.agent.plugins.PluginManifest
import com.aurora.agent.plugins.PluginPage
import com.aurora.agent.plugins.PluginValidation
import org.json.JSONObject

/*
 * The page vocabulary: every node rule, the hostile inputs (unknown types and keys, depth and size
 * bombs, bindings to settings and tools that do not exist), and that parsing never throws.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private fun manifest(): String = """
{
  "schema": 1,
  "id": "pagey",
  "name": "Pagey",
  "version": 1,
  "description": "pages",
  "category": "Tools",
  "author": "you",
  "enabled": true,
  "permissions": [],
  "contributes": {
    "tools": [{"name":"act","description":"Act.","schema":{"type":"object"},"kind":"READ","run":{"runtime":"bash","entry":"act.sh","timeout_sec":10}}],
    "settings": [
      {"key":"loud","type":"bool","label":"Loud","default":false},
      {"key":"count","type":"int","label":"Count","default":3},
      {"key":"mode","type":"string","label":"Mode","default":"a"}
    ],
    "ui": {"page": "ui/main.json"}
  }
}
"""

private val FULL_PAGE = """
{
  "nodes": [
    {"type":"card","title":"Overview","children":[
      {"type":"text","text":"Hello","style":"title"},
      {"type":"text","text":"plain"},
      {"type":"list","items":["one","two"],"ordered":true},
      {"type":"divider"},
      {"type":"row","children":[{"type":"text","text":"left"},{"type":"text","text":"right"}]}
    ]},
    {"type":"switch","setting":"loud","label":"Loud"},
    {"type":"text_field","setting":"count"},
    {"type":"text_field","setting":"mode"},
    {"type":"dropdown","setting":"mode","options":["a","b"],"label":"Mode"},
    {"type":"button","label":"Run","tool":"act","args":{"x":1}},
    {"type":"table","columns":["A","B"],"rows":[["1","2"],["3","4"]]},
    {"type":"image","file":"pic.png","height":120}
  ]
}
"""

fun main() {
    val m = PluginManifest.from(JSONObject(manifest()))

    val doc = PluginPage.parse(FULL_PAGE, m)
    ok("a page with every node type validates", doc.ok, doc.problems.joinToString(" | "))
    ok("the parsed root has the nodes", doc.nodes.size == 8, doc.nodes.size.toString())
    ok("images are collected for the file check", doc.imageFiles == listOf("pic.png"), doc.imageFiles.toString())

    // Unknown shapes.
    ok("an unknown node type is refused", PluginPage.validate("""{"nodes":[{"type":"webview"}]}""", m).isNotEmpty())
    ok("an unknown node key is refused", PluginPage.validate("""{"nodes":[{"type":"text","text":"x","size":12}]}""", m).isNotEmpty())
    ok("an unknown root key is refused", PluginPage.validate("""{"nodes":[],"style":{}}""", m).isNotEmpty())
    ok("a missing nodes array is refused", PluginPage.validate("""{"page":[]}""", m).isNotEmpty())
    ok("garbage text is refused without throwing", PluginPage.validate("not json", m).isNotEmpty())
    ok("an unknown text style is refused", PluginPage.validate("""{"nodes":[{"type":"text","text":"x","style":"huge"}]}""", m).isNotEmpty())
    ok("an empty list is refused", PluginPage.validate("""{"nodes":[{"type":"list","items":[]}]}""", m).isNotEmpty())
    ok("101 list entries are refused", PluginPage.validate("""{"nodes":[{"type":"list","items":[${(1..101).joinToString(",") { "\"x\"" }}]}]}""", m).isNotEmpty())
    ok("a table row of the wrong width is refused", PluginPage.validate("""{"nodes":[{"type":"table","columns":["A","B"],"rows":[["1"]]}]}""", m).isNotEmpty())

    // Depth and size caps.
    val deep = StringBuilder("""{"nodes":[""")
    repeat(PluginLimits.PAGE_DEPTH_MAX + 2) { deep.append("""{"type":"card","children":[""") }
    deep.append("""{"type":"divider"}""")
    repeat(PluginLimits.PAGE_DEPTH_MAX + 2) { deep.append("]}") }
    deep.append("]}")
    ok("nesting deeper than ${PluginLimits.PAGE_DEPTH_MAX} is refused", PluginPage.validate(deep.toString(), m).any { it.contains("nested deeper") })

    val many = StringBuilder("""{"nodes":[""")
    repeat(PluginLimits.PAGE_NODES_MAX + 1) { i -> if (i > 0) many.append(','); many.append("""{"type":"divider"}""") }
    many.append("]}")
    ok("more than ${PluginLimits.PAGE_NODES_MAX} nodes is refused", PluginPage.validate(many.toString(), m).any { it.contains("more than") })

    val huge = """{"nodes":[{"type":"text","text":"${"x".repeat(PluginLimits.PAGE_MAX_BYTES + 1)}"}]}"""
    ok("a page over ${PluginLimits.PAGE_MAX_BYTES} bytes is refused", PluginPage.validate(huge, m).any { it.contains("larger than") })

    // Bindings must name the plugin's own settings and tools.
    ok("a switch bound to a missing setting is refused", PluginPage.validate("""{"nodes":[{"type":"switch","setting":"ghost"}]}""", m).isNotEmpty())
    ok("a switch bound to an int setting is refused", PluginPage.validate("""{"nodes":[{"type":"switch","setting":"count"}]}""", m).isNotEmpty())
    ok("a text field bound to a bool setting is refused", PluginPage.validate("""{"nodes":[{"type":"text_field","setting":"loud"}]}""", m).isNotEmpty())
    ok("a text field bound to an int setting passes", PluginPage.validate("""{"nodes":[{"type":"text_field","setting":"count"}]}""", m).isEmpty())
    ok("a dropdown whose default is not an option is refused", PluginPage.validate("""{"nodes":[{"type":"dropdown","setting":"mode","options":["b","c"]}]}""", m).isNotEmpty())
    ok("a dropdown with the default among the options passes", PluginPage.validate("""{"nodes":[{"type":"dropdown","setting":"mode","options":["a","b"]}]}""", m).isEmpty())
    ok("a button for an unknown tool is refused", PluginPage.validate("""{"nodes":[{"type":"button","label":"x","tool":"ghost"}]}""", m).isNotEmpty())
    ok("a button without a tool is refused", PluginPage.validate("""{"nodes":[{"type":"button","label":"x"}]}""", m).isNotEmpty())
    ok("button args that are not an object are refused", PluginPage.validate("""{"nodes":[{"type":"button","label":"x","tool":"act","args":[1]}]}""", m).isNotEmpty())
    ok("an image with a traversal path is refused", PluginPage.validate("""{"nodes":[{"type":"image","file":"../x.png"}]}""", m).isNotEmpty())
    ok("an image height out of range is refused", PluginPage.validate("""{"nodes":[{"type":"image","file":"a.png","height":4}]}""", m).isNotEmpty())

    // The word the renderer draws with, and the entry point the store uses.
    ok("a page file that does not exist is refused before install", PluginValidation.validateReferences(m, mapOf("act.sh" to "x".toByteArray())).any { it.contains("not one of the plugin's files") })
    val refs = PluginValidation.validateReferences(m, mapOf("act.sh" to "x".toByteArray(), "ui/main.json" to FULL_PAGE.toByteArray(), "pic.png" to ByteArray(4)))
    ok("a complete page and its images install", refs.isEmpty(), refs.joinToString(" | "))
    ok("a page image that is missing is refused", PluginValidation.validateReferences(m, mapOf("act.sh" to "x".toByteArray(), "ui/main.json" to FULL_PAGE.toByteArray())).any { it.contains("pic.png") })

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures page checks failed")
}
