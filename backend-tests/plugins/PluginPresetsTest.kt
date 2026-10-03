import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.ReasoningLevel
import com.aurora.agent.plugins.PluginManifest
import com.aurora.agent.plugins.PluginPresets
import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.plugins.PluginValidation
import org.json.JSONObject

/*
 * Model presets: their manifest rules, which presets are visible (enabled only, later name wins),
 * the reasoning level each carries, and matching a preset's model against the fetched lists.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private val BUILT_INS = setOf("run_command")

private fun manifest(id: String, presets: String, enabled: Boolean = true): String = """
{
  "schema": 1,
  "id": "$id",
  "name": "Presets $id",
  "version": 1,
  "description": "",
  "category": "Models",
  "author": "you",
  "enabled": $enabled,
  "permissions": [],
  "contributes": {"presets": $presets}
}
"""

private fun info(id: String, presets: String, enabled: Boolean = true) =
    PluginRegistry.PluginInfo(PluginManifest.from(JSONObject(manifest(id, presets, enabled))), 1, enabled)

private fun model(id: String, name: String = id) = ModelInfo(id = id, name = name, providerId = "openrouter")

fun main() {
    // Validation.
    val good = """[{"name":"Fast","model":"gpt-5-mini","reasoning":"low"}]"""
    ok("a valid preset passes", PluginValidation.validate(manifest("p1", good), BUILT_INS).isEmpty())
    ok("a bad reasoning level is refused", PluginValidation.validate(manifest("p1", """[{"name":"Fast","model":"m","reasoning":"turbo"}]"""), BUILT_INS).isNotEmpty())
    ok("a missing model is refused", PluginValidation.validate(manifest("p1", """[{"name":"Fast","model":"","reasoning":"low"}]"""), BUILT_INS).isNotEmpty())
    ok("an empty name is refused", PluginValidation.validate(manifest("p1", """[{"name":"","model":"m","reasoning":"low"}]"""), BUILT_INS).isNotEmpty())
    ok("a duplicate name is refused", PluginValidation.validate(manifest("p1", """[{"name":"Fast","model":"a","reasoning":"low"},{"name":"Fast","model":"b","reasoning":"low"}]"""), BUILT_INS).isNotEmpty())
    ok("an unknown preset key is refused", PluginValidation.validate(manifest("p1", """[{"name":"Fast","model":"m","reasoning":"low","temp":1}]"""), BUILT_INS).isNotEmpty())
    ok("more than the cap is refused", PluginValidation.validate(manifest("p1", "[" + (1..13).joinToString(",") { """{"name":"n$it","model":"m","reasoning":"low"}""" } + "]"), BUILT_INS).isNotEmpty())
    ok("reasoning is matched by name too", PluginValidation.validate(manifest("p1", """[{"name":"Fast","model":"m","reasoning":"XHIGH"}]"""), BUILT_INS).isEmpty())

    // Resolution.
    val a = info("pa", """[{"name":"Fast","model":"gpt-5-mini","reasoning":"low"},{"name":"Deep","model":"o5","reasoning":"max"}]""")
    val b = info("pb", """[{"name":"Fast","model":"claude-x","reasoning":"high"}]""")
    val off = info("pc", """[{"name":"Hidden","model":"x","reasoning":"low"}]""", enabled = false)
    val list = PluginPresets.resolve(listOf(a, off, b))
    ok("disabled plugins contribute no presets", list.none { it.name == "Hidden" }, list.toString())
    ok("both presets of an enabled plugin appear", list.any { it.name == "Deep" } && list.size == 2, list.toString())
    ok("a later plugin's same-name preset wins", list.first { it.name == "Fast" }.model == "claude-x" && list.first { it.name == "Fast" }.pluginId == "pb", list.toString())
    ok("the reasoning level is parsed", list.first { it.name == "Deep" }.reasoning == ReasoningLevel.MAX && list.first { it.name == "Fast" }.reasoning == ReasoningLevel.HIGH)

    // Matching against the fetched lists.
    val preset = PluginPresets.Resolved("pa", "Fast", "gpt-5-mini", ReasoningLevel.LOW)
    val models = listOf(model("openai/gpt-5-mini", "GPT-5 mini"), model("anthropic/claude-x", "Claude X"))
    ok("an exact id matches", PluginPresets.match(preset, models)?.id == "openai/gpt-5-mini")
    ok("an id without the vendor matches", PluginPresets.match(preset.copy(model = "gpt-5-mini"), models)?.id == "openai/gpt-5-mini")
    ok("a display name matches", PluginPresets.match(preset.copy(model = "Claude X"), models)?.id == "anthropic/claude-x")
    ok("an unknown model matches nothing", PluginPresets.match(preset.copy(model = "ghost-9"), models) == null)

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures preset checks failed")
}
