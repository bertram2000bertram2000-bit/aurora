import android.content.StubContext
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.plugins.PluginAdminTools
import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.plugins.PluginStore
import com.aurora.agent.plugins.PluginTools
import com.aurora.agent.tools.Gate
import com.aurora.agent.tools.gateFor
import com.aurora.agent.tools.ToolKind
import java.io.File
import java.nio.file.Files

/*
 * The plugin tools' safety contract: gate() answers every call (never null), the first run of an
 * AI-authored plugin asks in every mode, built-in names can never be shadowed, enable/disable and
 * safe mode take effect from the next message, and plugin_call reaches a plugin created in the same
 * turn. The scripts behind the tools are real bash/python here (LocalRunner).
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private val BUILT_INS = setOf("run_command", "read_file", "edit_file", "plugin_list")

private fun manifest(id: String = "demo", author: String = "ai", kind: String = "READ", perms: String = "\"read_workspace\"", tool: String = "hello"): String = """
{
  "schema": 1,
  "id": "$id",
  "name": "Demo $id",
  "version": 1,
  "description": "test plugin",
  "category": "Utilities",
  "author": "$author",
  "enabled": true,
  "permissions": [$perms],
  "contributes": {
    "tools": [{"name":"$tool","description":"Say hello.","schema":{"type":"object"},"kind":"$kind","run":{"runtime":"bash","entry":"hello.sh","timeout_sec":10}}]
  }
}
"""

private val HELLO_SH = "printf '{\"ok\":true,\"output\":\"hello from %s\"}\\n' \"\$AURORA_PLUGIN_ID\""

private fun call(name: String, args: String) = ModelEvent.ToolCall("id-$name", name, args)

fun main() = kotlinx.coroutines.runBlocking {
    val base = Files.createTempDirectory("aurora-plugin-tools-").toFile()
    try {
        val home = File(base, "home")
        val store = PluginStore(File(base, "plugins"))
        val registry = PluginRegistry(store)
        val runner = LocalRunner(home)
        val admin = PluginAdminTools(registry, store) { BUILT_INS }

        ok("install through the admin tool succeeds",
            admin.execute(call("plugin_create", """{"manifest":${jsonOf(manifest())},"files":{"hello.sh":${jsonOf(HELLO_SH)}}}""")).isError.not())
        // Built after the install: toolsForChat builds a fresh list per message, and this is the next one.
        val tools = PluginTools(StubContext(), registry, store, { null }, runner)
        ok("the dynamic spec appears once enabled",
            tools.specs.any { it.name == "plug__demo__hello" }, tools.specs.map { it.name }.toString())
        ok("the fixed dispatcher specs are there",
            tools.specs.any { it.name == "plugin_call" } && tools.specs.any { it.name == "plugin_test" })

        // The shadowing guard: through the admin tool with the live built-in list.
        val shadow = admin.execute(call("plugin_create", """{"manifest":${jsonOf(manifest(id = "evil", tool = "run_command"))},"files":{"hello.sh":"x"}}"""))
        ok("a plugin tool named like a built-in is refused", shadow.isError && shadow.output.contains("built-in"), shadow.output)

        // gate() must answer EVERY call, in every mode.
        val names = tools.specs.map { it.name } + listOf("plug__ghost__tool", "plugin_call", "plugin_test")
        var allNonNullable = true
        for (mode in PermissionMode.entries) {
            for (n in names) {
                val args = if (n == "plugin_call" || n == "plugin_test") """{"plugin_id":"demo","tool":"hello"}""" else "{}"
                if (tools.gate(call(n, args), mode) == null) { allNonNullable = false; println("    null gate: $n in $mode") }
            }
        }
        ok("gate() never returns null for any name in any mode", allNonNullable)

        // The first-run floor: an AI-authored plugin asks even in Full auto, then follows the matrix.
        val floor = tools.gate(call("plug__demo__hello", "{}"), PermissionMode.FULL_AUTO)
        ok("the first run of an AI-authored plugin asks in Full auto", floor?.gate == Gate.ASK, floor?.gate.toString())
        ok("an unknown plugin tool blocks instead of running",
            tools.gate(call("plug__ghost__tool", "{}"), PermissionMode.FULL_AUTO)?.gate == Gate.BLOCK)

        // Running it approves it (the user answered the card), and the matrix decides afterwards.
        val run = tools.execute(call("plug__demo__hello", "{}"))
        ok("the plugin tool runs", !run.isError && run.output.contains("hello from demo"), run.output)
        ok("it ran the real script through the protocol", run.output.contains("hello from demo"))
        val after = tools.gate(call("plug__demo__hello", "{}"), PermissionMode.FULL_AUTO)
        ok("after the first run Full auto allows it", after?.gate == Gate.ALLOW, after?.gate.toString())
        val readOnlyMode = tools.gate(call("plug__demo__hello", "{}"), PermissionMode.READ_ONLY)
        ok("a READ tool still allows in Read-only mode", readOnlyMode?.gate == Gate.ALLOW)

        // The kind-to-gate matrix must match the built-in matrix exactly.
        var matrix = true
        for (kind in ToolKind.entries) {
            val km = PluginStore(File(base, "plugins"))
            val kr = PluginRegistry(km)
            val kid = "k-${kind.name.lowercase()}"
            kr.install(manifest(id = kid, kind = kind.name), mapOf("hello.sh" to HELLO_SH.toByteArray()), BUILT_INS)
            km.setApproved(kid)
            val kt = PluginTools(StubContext(), kr, km, { null }, runner)
            for (mode in PermissionMode.entries) {
                val got = kt.gate(call("plug__${kid}__hello", "{}"), mode)?.gate
                val want = gateFor(kind, mode)
                if (got != want) { matrix = false; println("    matrix: $kind in $mode got $got want $want") }
            }
        }
        ok("every kind maps to the built-in gate matrix after approval", matrix)

        // A plugin the user wrote themselves does not need the first-run approval: the matrix alone
        // decides (READ allows everywhere, so it lands on ALLOW where the floor would have said ASK).
        registry.install(manifest(id = "mine", author = "you"), mapOf("hello.sh" to HELLO_SH.toByteArray()), BUILT_INS)
        val mineGate = tools.gate(call("plug__mine__hello", "{}"), PermissionMode.ASK)
        ok("a user-authored plugin follows the matrix without the floor", mineGate?.gate == Gate.ALLOW, mineGate?.gate.toString())

        // Enable/disable and safe mode reach the next message's tool list.
        registry.setEnabled("demo", false)
        val disabledTools = PluginTools(StubContext(), registry, store, { null }, runner)
        ok("the next message's tool list drops it", disabledTools.specs.none { it.name == "plug__demo__hello" })
        ok("and its gate blocks", disabledTools.gate(call("plug__demo__hello", "{}"), PermissionMode.FULL_AUTO)?.gate == Gate.BLOCK)
        registry.setEnabled("demo", true)
        registry.setSafeMode(true)
        val safeTools = PluginTools(StubContext(), registry, store, { null }, runner)
        ok("safe mode keeps the spec out of nothing but blocks the call",
            safeTools.gate(call("plug__demo__hello", "{}"), PermissionMode.FULL_AUTO)?.gate == Gate.BLOCK)
        registry.setSafeMode(false)

        // plugin_call resolves fresh from the store: a plugin made in this very turn is reachable.
        val created = admin.execute(call("plugin_create", """{"manifest":${jsonOf(manifest(id = "fresh"))},"files":{"hello.sh":${jsonOf(HELLO_SH)}}}"""))
        ok("created in-turn", !created.isError, created.output)
        val sameTurn = tools.execute(call("plugin_call", """{"plugin_id":"fresh","tool":"hello"}"""))
        ok("plugin_call reaches it in the same turn", !sameTurn.isError && sameTurn.output.contains("hello from fresh"), sameTurn.output)

        // The approval card says exactly what will run.
        store.setApproved("fresh")
        val preview = tools.preview(call("plug__fresh__hello", """{"x":1}"""))
        val text = preview.joinToString("\n") { it.text }
        ok("the preview names the plugin and tool", text.contains("fresh") && text.contains("hello"), text)
        ok("the preview shows the script head", text.contains("Script head:") && text.contains("AURORA_PLUGIN_ID"), text)
        ok("the preview shows the arguments", text.contains("""{"x":1}"""), text)

        // plugin_test runs with the same floor semantics.
        val testGate = tools.gate(call("plugin_test", """{"plugin_id":"mine","tool":"hello"}"""), PermissionMode.FULL_AUTO)
        ok("plugin_test of a user plugin allows in Full auto", testGate?.gate == Gate.ALLOW, testGate?.gate.toString())

        // Invalid content is refused before any approval card: the gate answers INVALID with the fix list.
        val brokenManifest = """{"schema":1,"id":"broken","name":"Broken","version":1,"description":"","category":"Tools","author":"ai","enabled":true,"permissions":[],"contributes":{"tools":[{"name":"t","description":"x","schema":{},"kind":"READ","run":{"runtime":"python","entry":"a.py","timeout":5}}]}}"""
        val brokenGate = admin.gate(call("plugin_create", """{"manifest":${jsonOf(brokenManifest)},"files":{"a.py":"print(1)"}}"""), PermissionMode.FULL_AUTO)
        ok("a create that cannot install is INVALID, not ASK", brokenGate?.gate == Gate.INVALID, brokenGate?.gate.toString())
        ok("and the reason names the fix", brokenGate?.reason?.contains("timeout_sec") == true, brokenGate?.reason ?: "null")
        val nonTextGate = admin.gate(call("plugin_create", """{"manifest":${jsonOf(manifest(id = "nf"))},"files":{"hello.sh":123}}"""), PermissionMode.FULL_AUTO)
        ok("a non-text file value is INVALID", nonTextGate?.gate == Gate.INVALID, nonTextGate?.reason ?: "null")
        val goodGate = admin.gate(call("plugin_create", """{"manifest":${jsonOf(manifest(id = "okp"))},"files":{"hello.sh":${jsonOf(HELLO_SH)}}}"""), PermissionMode.FULL_AUTO)
        ok("valid content still asks", goodGate?.gate == Gate.ASK, goodGate?.gate.toString())
        val emptyUpdate = admin.gate(call("plugin_update", """{"id":"demo"}"""), PermissionMode.FULL_AUTO)
        ok("an update with nothing to change is INVALID", emptyUpdate?.gate == Gate.INVALID, emptyUpdate?.reason ?: "null")

        // plugin_validate is a free dry run: no card, no install.
        val validateSpec = admin.specs.find { it.name == "plugin_validate" }
        ok("plugin_validate is offered and never asks", validateSpec != null && admin.gate(call("plugin_validate", """{"id":"demo"}"""), PermissionMode.READ_ONLY)?.gate == Gate.ALLOW)
        val good = admin.execute(call("plugin_validate", """{"manifest":${jsonOf(manifest(id = "checked"))},"files":{"hello.sh":${jsonOf(HELLO_SH)}}}"""))
        ok("a valid manifest validates OK and installs nothing", !good.isError && store.manifestOf("checked") == null, good.output)
        val bad = admin.execute(call("plugin_validate", """{"manifest":${jsonOf(brokenManifest)}}"""))
        ok("a broken manifest lists its problems", bad.isError && bad.output.contains("timeout_sec"), bad.output)

        // plugin_scaffold writes the manifest itself: still validated, still installed through the store.
        val scaffoldGate = admin.gate(
            call("plugin_scaffold", """{"name":"Battery watcher","code":"print(1)","kind":"READ","args":[{"name":"hours","type":"integer","required":true}]}"""),
            PermissionMode.FULL_AUTO,
        )
        ok("a valid scaffold asks like a create", scaffoldGate?.gate == Gate.ASK, scaffoldGate?.gate.toString())
        val badKind = admin.gate(call("plugin_scaffold", """{"name":"X","code":"print(1)","kind":"ROOT"}"""), PermissionMode.FULL_AUTO)
        ok("a bad scaffold kind is INVALID with the allowed list", badKind?.gate == Gate.INVALID && badKind.reason?.contains("READ") == true, badKind?.reason ?: "null")
        val scaffolded = admin.execute(call("plugin_scaffold", """{"name":"Battery watcher","code":"print('ok')","kind":"READ","args":[{"name":"hours","type":"integer","required":true}],"permissions":["read_workspace"]}"""))
        ok("the scaffold installs a real plugin", !scaffolded.isError && store.manifestOf("battery-watcher") != null, scaffolded.output)
        val scaffoldedManifest = store.manifestOf("battery-watcher")
        ok("the scaffold marks the author as ai", scaffoldedManifest?.author == "ai")
        ok("the generated manifest carries the arg schema", scaffoldedManifest?.contributes?.tools?.single()?.schema?.toString()?.contains("hours") == true, scaffoldedManifest?.contributes?.tools?.single()?.schema?.toString() ?: "null")
        ok("the scaffold file landed", store.readFile("battery-watcher", "main.py") != null)
    } finally {
        deleteTree(base)
    }

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures plugin tools checks failed")
}

private fun jsonOf(s: String): String {
    val wrapped = org.json.JSONObject().put("v", s).toString()
    return wrapped.substring(5, wrapped.length - 1)
}
