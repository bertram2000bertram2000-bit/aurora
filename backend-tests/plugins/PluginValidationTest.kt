import com.aurora.agent.plugins.PluginLimits
import com.aurora.agent.plugins.PluginManifest
import com.aurora.agent.plugins.PluginValidation
import org.json.JSONObject

/*
 * What may be installed as a plugin: every manifest rule, then the hostile inputs the rules exist
 * for (traversal, absolutes, size bombs, built-in shadowing, reserved settings keys).
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private val BUILT_INS = setOf("run_command", "read_file", "edit_file")

private fun manifest(
    id: String = "pdf-summary",
    toolsJson: String = """[{"name":"pdf_text","description":"Extract the text of a PDF file.","schema":{"type":"object"},"kind":"READ","run":{"runtime":"python","entry":"pdf_text.py","timeout_sec":60}}]""",
): String = """
{
  "schema": 1,
  "id": "$id",
  "name": "PDF summary",
  "version": 3,
  "description": "Extract text from a PDF in the workspace and summarise it.",
  "category": "Tools",
  "author": "ai",
  "enabled": true,
  "permissions": ["read_workspace", "exec_termux"],
  "contributes": {
    "tools": $toolsJson,
    "prompt": { "when": "always", "text": "When the user asks about a PDF, use pdf_text first." },
    "settings": [{ "key": "max_pages", "type": "int", "label": "Maximum pages", "default": 50 }]
  }
}
"""

private fun problems(text: String) = PluginValidation.validate(text, BUILT_INS)

private fun rewrite(text: String, from: String, to: String): String {
    check(text.contains(from)) { "test edit does not match: $from" }
    return text.replace(from, to)
}

fun main() {
    val base = manifest()
    ok("a valid manifest has no problems", problems(base).isEmpty(), problems(base).joinToString(" | "))

    // Round trip: parse -> json -> parse must give the same model back.
    val parsed = PluginManifest.from(JSONObject(base))
    val again = PluginManifest.from(parsed.toJson())
    ok("manifest round trip keeps every field", parsed == again, "$parsed vs $again")
    ok("round trip keeps nested contributions", parsed.contributes == again.contributes)
    ok("round trip keeps the tool schema", parsed.contributes.tools.single().schema.toString() == again.contributes.tools.single().schema.toString())

    ok("a prompt-only plugin is valid", problems(
        """{"schema":1,"id":"tiny","name":"Tiny","version":1,"description":"","category":"Utilities","author":"you","enabled":true,"permissions":[],"contributes":{"prompt":{"when":"always","text":"Be brief."}}}"""
    ).isEmpty())

    // Identity and shape.
    ok("an id with uppercase is rejected", problems(manifest(id = "Pdf-Summary")).isNotEmpty())
    ok("an id with a slash is rejected", problems(manifest(id = "a/b")).isNotEmpty())
    ok("an id of 33 characters is rejected", problems(manifest(id = "a".repeat(33))).isNotEmpty())
    ok("an empty id is rejected", problems(manifest(id = "")).isNotEmpty())
    ok("schema 2 is rejected", problems(rewrite(base, "\"schema\": 1", "\"schema\": 2")).isNotEmpty())
    ok("version 0 is rejected", problems(rewrite(base, "\"version\": 3", "\"version\": 0")).isNotEmpty())
    ok("a missing name is rejected", problems(rewrite(base, "\"name\": \"PDF summary\"", "\"name\": \"\"")).isNotEmpty())
    ok("a name of 61 characters is rejected", problems(rewrite(base, "\"name\": \"PDF summary\"", "\"name\": \"${"n".repeat(61)}\"")).isNotEmpty())
    ok("a missing category is rejected", problems(rewrite(base, "\"category\": \"Tools\"", "\"category\": \"\"")).isNotEmpty())
    ok("an unknown author is rejected", problems(rewrite(base, "\"author\": \"ai\"", "\"author\": \"mallory\"")).isNotEmpty())
    ok("an unknown top-level key is rejected", problems(rewrite(base, "\"schema\": 1", "\"schema\": 1, \"token\": \"x\"")).isNotEmpty())
    ok("enabled must be a boolean", problems(rewrite(base, "\"enabled\": true", "\"enabled\": \"yes\"")).isNotEmpty())

    // Sizes.
    ok("a 70 KB manifest is rejected", problems(rewrite(base, "\"description\": \"Extract", "\"description\": \"${"d".repeat(70_000)} Extract")).size == 1)
    ok("a description of 501 characters is rejected", problems(rewrite(base, "\"description\": \"Extract", "\"description\": \"${"d".repeat(501)} Extract")).isNotEmpty())
    ok("text that is not JSON is rejected", problems("not json at all").isNotEmpty())

    // Permissions.
    ok("an unknown permission is rejected", problems(rewrite(base, "\"read_workspace\"", "\"read_root\"")).isNotEmpty())
    ok("a permission listed twice is rejected", problems(rewrite(base, "\"read_workspace\", \"exec_termux\"", "\"read_workspace\", \"read_workspace\"")).isNotEmpty())

    // Tools.
    ok("a tool shadowing a built-in is rejected", problems(manifest(toolsJson = """[{"name":"run_command","description":"x","schema":{},"kind":"EXEC","run":{"runtime":"bash","entry":"run.sh","timeout_sec":5}}]""")).isNotEmpty())
    ok("a tool name with a dot is rejected", problems(manifest(toolsJson = """[{"name":"a.b","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout_sec":5}}]""")).isNotEmpty())
    ok("a tool name of 25 characters is rejected", problems(manifest(toolsJson = """[{"name":"${"t".repeat(25)}","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout_sec":5}}]""")).isNotEmpty())
    ok("the same tool name twice is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout_sec":5}},{"name":"t","description":"y","schema":{},"kind":"READ","run":{"runtime":"python","entry":"b.py","timeout_sec":5}}]""")).isNotEmpty())
    ok("an unknown kind is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":{},"kind":"ROOT","run":{"runtime":"python","entry":"a.py","timeout_sec":5}}]""")).isNotEmpty())
    ok("an empty tool description is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"","schema":{},"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout_sec":5}}]""")).isNotEmpty())
    ok("a missing schema is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"x","kind":"READ","run":{"runtime":"python","entry":"a.py","timeout_sec":5}}]""")).isNotEmpty())
    ok("a tool with an unknown key is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout_sec":5},"admin":true}]""")).isNotEmpty())

    // The script entry: the path a later runner would execute.
    ok("an entry with .. is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"../evil.py","timeout_sec":5}}]""")).isNotEmpty())
    ok("an absolute entry is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"/data/local/tmp/evil.py","timeout_sec":5}}]""")).isNotEmpty())
    ok("an entry with a backslash is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"a\\b.py","timeout_sec":5}}]""")).isNotEmpty())
    ok("an unknown runtime is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":{},"kind":"READ","run":{"runtime":"perl","entry":"a.py","timeout_sec":5}}]""")).isNotEmpty())
    ok("timeout 0 is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout_sec":0}}]""")).isNotEmpty())
    ok("timeout 601 is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout_sec":601}}]""")).isNotEmpty())
    ok("an unknown run key is rejected", problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout_sec":5,"root":true}}]""")).isNotEmpty())

    // Prompt bounds.
    ok("prompt text of 8,001 characters is rejected", problems(rewrite(base, "\"text\": \"When the user asks about a PDF, use pdf_text first.\"", "\"text\": \"${"p".repeat(8_001)}\"")).isNotEmpty())
    ok("an unknown prompt when is rejected", problems(rewrite(base, "\"when\": \"always\"", "\"when\": \"on_error\"")).isNotEmpty())
    ok("an unknown prompt key is rejected", problems(rewrite(base, "\"when\": \"always\"", "\"when\": \"always\", \"role\": \"system\"")).isNotEmpty())

    // Settings.
    ok("an unknown settings type is rejected", problems(rewrite(base, "\"type\": \"int\"", "\"type\": \"float\"")).isNotEmpty())
    ok("a reserved settings key is rejected", problems(rewrite(base, "\"key\": \"max_pages\"", "\"key\": \"permission_mode\"")).isNotEmpty())
    ok("an aurora-prefixed settings key is rejected", problems(rewrite(base, "\"key\": \"max_pages\"", "\"key\": \"aurora_tokens\"")).isNotEmpty())
    ok("a settings key listed twice is rejected", problems(rewrite(base, "\"settings\": [{ \"key\": \"max_pages\", \"type\": \"int\", \"label\": \"Maximum pages\", \"default\": 50 }]", "\"settings\": [{ \"key\": \"max_pages\", \"type\": \"int\", \"label\": \"a\", \"default\": 50 }, { \"key\": \"max_pages\", \"type\": \"int\", \"label\": \"b\", \"default\": 2 }]")).isNotEmpty())
    ok("a default of the wrong type is rejected", problems(rewrite(base, "\"default\": 50", "\"default\": \"fifty\"")).isNotEmpty())
    ok("a missing default is rejected", problems(rewrite(base, ", \"default\": 50", "")).isNotEmpty())
    ok("a settings field with an unknown key is rejected", problems(rewrite(base, "\"default\": 50", "\"default\": 50, \"secret\": true")).isNotEmpty())

    // UI contribution.
    ok("a ui page with .. is rejected", problems(rewrite(base, "\"contributes\": {", "\"contributes\": { \"ui\": { \"page\": \"../../x.json\" }, ")).isNotEmpty())
    ok("an unknown ui key is rejected", problems(rewrite(base, "\"contributes\": {", "\"contributes\": { \"ui\": { \"screen\": \"main\" }, ")).isNotEmpty())
    ok("a quick action without a name is rejected", problems(rewrite(base, "\"contributes\": {", "\"contributes\": { \"ui\": { \"quick_actions\": [{ \"tool\": \"x\" }] }, ")).isNotEmpty())
    ok("a quick action whose tool is not the plugin's is rejected", problems(rewrite(base, "\"contributes\": {", "\"contributes\": { \"ui\": { \"quick_actions\": [{ \"name\": \"Go\", \"tool\": \"ghost\" }] }, ")).isNotEmpty())
    ok("a quick action naming the plugin's own tool passes", problems(rewrite(base, "\"contributes\": {", "\"contributes\": { \"ui\": { \"quick_actions\": [{ \"name\": \"Go\", \"tool\": \"pdf_text\", \"args\": {\"path\": \"a\"} }] }, ")).isEmpty())
    ok("a quick action with non-object args is rejected", problems(rewrite(base, "\"contributes\": {", "\"contributes\": { \"ui\": { \"quick_actions\": [{ \"name\": \"Go\", \"tool\": \"pdf_text\", \"args\": [1] }] }, ")).isNotEmpty())
    ok("an unknown contributes key is rejected", problems(rewrite(base, "\"contributes\": {", "\"contributes\": { \"sidebar\": [], ")).isNotEmpty())

    // The argument schema's shape: only what a tool call can actually use.
    fun schemaProblems(inner: String) = problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":$inner,"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout_sec":5}}]"""))
    ok("an object schema with properties passes", schemaProblems("""{"type":"object","properties":{"pages":{"type":"integer"}},"required":["pages"]}""").isEmpty())
    ok("an empty schema passes", schemaProblems("{}").isEmpty())
    ok("a non-object schema type is rejected", schemaProblems("""{"type":"array"}""").isNotEmpty())
    ok("a non-string schema type is rejected", schemaProblems("""{"type":1}""").isNotEmpty())
    ok("non-object properties are rejected", schemaProblems("""{"type":"object","properties":"pages"}""").isNotEmpty())
    ok("a property that is not an object is rejected", schemaProblems("""{"type":"object","properties":{"pages":"int"}}""").isNotEmpty())
    ok("a non-array required is rejected", schemaProblems("""{"type":"object","required":"pages"}""").isNotEmpty())
    ok("a required entry that is not a name is rejected", schemaProblems("""{"type":"object","required":[1]}""").isNotEmpty())
    ok("additionalProperties must be a boolean", schemaProblems("""{"type":"object","additionalProperties":"yes"}""").isNotEmpty())

    // Unknown-key hints name the key that was probably meant.
    ok("a run timeout hint points at timeout_sec", problems(manifest(toolsJson = """[{"name":"t","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout":5}}]""")).any { it.contains("timeout_sec") })
    ok("a tool parameters hint points at schema", problems(manifest(toolsJson = """[{"name":"t","description":"x","parameters":{},"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout_sec":5}}]""")).any { it.contains("\"schema\"") })
    ok("a top-level tools hint points at contributes", problems(rewrite(base, "\"schema\": 1", "\"schema\": 1, \"tools\": []")).any { it.contains("contributes") })

    // Path safety, the rule every file name goes through.
    ok("a plain nested path is safe", PluginValidation.isSafeRelPath("ui/main.json"))
    ok("a single name is safe", PluginValidation.isSafeRelPath("pdf_text.py"))
    ok("an empty path is not safe", !PluginValidation.isSafeRelPath(""))
    ok(".. is not safe", !PluginValidation.isSafeRelPath(".."))
    ok("a path through .. is not safe", !PluginValidation.isSafeRelPath("a/../b"))
    ok("an absolute path is not safe", !PluginValidation.isSafeRelPath("/etc/passwd"))
    ok("a backslash path is not safe", !PluginValidation.isSafeRelPath("a\\b"))
    ok("a drive-colon path is not safe", !PluginValidation.isSafeRelPath("C:evil"))
    ok("a NUL in a path is not safe", !PluginValidation.isSafeRelPath("a\u0000b"))
    ok("a doubled slash is not safe", !PluginValidation.isSafeRelPath("a//b"))
    ok("a path over 200 characters is not safe", !PluginValidation.isSafeRelPath("a".repeat(201)))
    ok("a 256-character segment is not safe", !PluginValidation.isSafeRelPath("a".repeat(256)))

    // File sets that come with a manifest.
    ok("ordinary files pass", PluginValidation.validateFiles(mapOf("pdf_text.py" to ByteArray(10), "ui/main.json" to ByteArray(2))).isEmpty())
    ok("a traversal file name is rejected", PluginValidation.validateFiles(mapOf("../escape.py" to ByteArray(10))).isNotEmpty())
    ok("a 1 MB + 1 file is rejected", PluginValidation.validateFiles(mapOf("big.bin" to ByteArray(PluginLimits.FILE_BYTES_MAX + 1))).isNotEmpty())
    ok("257 files are rejected", PluginValidation.validateFiles((0..256).associate { "f$it.py" to ByteArray(1) }).isNotEmpty())

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures plugin validation checks failed")
}
