import com.aurora.agent.plugins.PluginManifest
import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.plugins.PluginTheme
import com.aurora.agent.plugins.PluginValidation
import com.aurora.agent.ui.theme.PluginThemeResolver
import org.json.JSONObject

/*
 * Theme colours: validation of the manifest side, and the slot resolution that decides which
 * colour the app actually draws — enabled only, later plugin wins per slot, safe mode and the
 * boot window restore the stock palette.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private val BUILT_INS = setOf("run_command")

private fun manifest(id: String, colors: String, enabled: Boolean = true): String = """
{
  "schema": 1,
  "id": "$id",
  "name": "Theme $id",
  "version": 1,
  "description": "",
  "category": "Appearance",
  "author": "you",
  "enabled": $enabled,
  "permissions": [],
  "contributes": {"theme": {"colors": {$colors}}}
}
"""

private fun info(id: String, colors: String, enabled: Boolean = true) =
    PluginRegistry.PluginInfo(PluginManifest.from(JSONObject(manifest(id, colors, enabled))), 1, enabled)

fun main() {
    // Validation.
    ok("the 13 slots are the vocabulary", PluginTheme.SLOT_IDS.size == 13, PluginTheme.SLOT_IDS.toString())
    ok("a valid theme passes", PluginValidation.validate(manifest("t1", "\"magenta\": \"#FF00AA\""), BUILT_INS).isEmpty())
    ok("an 8-digit colour passes", PluginValidation.validate(manifest("t1", "\"bg\": \"#80112233\""), BUILT_INS).isEmpty())
    ok("an unknown slot is refused", PluginValidation.validate(manifest("t1", "\"glow\": \"#FF00AA\""), BUILT_INS).isNotEmpty())
    ok("a short colour is refused", PluginValidation.validate(manifest("t1", "\"bg\": \"#FFF\""), BUILT_INS).isNotEmpty())
    ok("a colour without # is refused", PluginValidation.validate(manifest("t1", "\"bg\": \"FF00AA\""), BUILT_INS).isNotEmpty())
    ok("a non-hex colour is refused", PluginValidation.validate(manifest("t1", "\"bg\": \"#GGGGGG\""), BUILT_INS).isNotEmpty())
    ok("a non-string colour is refused", PluginValidation.validate(manifest("t1", "\"bg\": 12"), BUILT_INS).isNotEmpty())
    ok("an unknown theme key is refused", PluginValidation.validate(manifest("t1", "\"magenta\": \"#FF00AA\"").replace("\"colors\": {", "\"palette\": {\"colors\": {"), BUILT_INS).isNotEmpty())
    ok("an empty colours object is allowed as a no-op", PluginValidation.validate(manifest("t1", ""), BUILT_INS).isEmpty())

    // Hex parsing.
    ok("#RRGGBB becomes opaque", PluginThemeResolver.parseHex("#07040F") == 0xFF07040FL)
    ok("#AARRGGBB keeps its alpha", PluginThemeResolver.parseHex("#80112233") == 0x80112233L)
    ok("a short value parses to null", PluginThemeResolver.parseHex("#FFF") == null)
    ok("a long value parses to null", PluginThemeResolver.parseHex("#123456789") == null)
    ok("text parses to null", PluginThemeResolver.parseHex("nope") == null)

    // Resolution.
    val a = info("alpha", "\"magenta\": \"#FF0000\", \"bg\": \"#000001\"")
    val b = info("beta", "\"magenta\": \"#00FF00\", \"cyan\": \"#0000FF\"")
    ok("no plugins means the stock palette", PluginThemeResolver.resolve(emptyList(), false, 0).isEmpty())
    ok("a disabled plugin contributes nothing", PluginThemeResolver.resolve(listOf(info("alpha", "\"bg\": \"#000001\"", enabled = false)), false, 0).isEmpty())
    val merged = PluginThemeResolver.resolve(listOf(a, b), false, 0)
    ok("later plugins win per slot", merged["magenta"] == 0xFF00FF00L, merged.toString())
    ok("earlier slots survive when the later plugin is silent", merged["bg"] == 0xFF000001L, merged.toString())
    ok("a slot only the later plugin names applies", merged["cyan"] == 0xFF0000FFL, merged.toString())
    ok("safe mode restores the stock palette", PluginThemeResolver.resolve(listOf(a, b), true, 0).isEmpty())
    ok("the boot window restores the stock palette", PluginThemeResolver.resolve(listOf(a, b), false, 7).isEmpty())
    ok("after the window the theme is back", PluginThemeResolver.resolve(listOf(a, b), false, 0).isNotEmpty())

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures theme checks failed")
}
