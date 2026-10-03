import android.content.StubContext
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.plugins.PluginCall
import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.plugins.PluginStore
import com.aurora.agent.tools.Gate
import com.aurora.agent.tools.gateFor
import java.io.File
import java.nio.file.Files

/*
 * The shared call path behind the chat tools, the quick-action chips and the page buttons: the
 * blocked reasons (boot window, safe mode, disabled), the first-run floor per author, always-allow,
 * the permission matrix for the chat, and a real run through the script protocol.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private val BUILT_INS = setOf("run_command")

private fun manifest(id: String, author: String = "ai", kind: String = "READ", tool: String = "hello", perms: String = ""): String = """
{
  "schema": 1,
  "id": "$id",
  "name": "Call $id",
  "version": 1,
  "description": "",
  "category": "Utilities",
  "author": "$author",
  "enabled": true,
  "permissions": [$perms],
  "contributes": {
    "tools": [{"name":"$tool","description":"Say hello.","schema":{"type":"object"},"kind":"$kind","run":{"runtime":"bash","entry":"hello.sh","timeout_sec":10}}]
  }
}
"""

private val HELLO_SH = "cat > /dev/null; printf '{\"ok\":true,\"output\":\"hello from %s\"}\\n' \"\$AURORA_PLUGIN_ID\""

fun main() = kotlinx.coroutines.runBlocking {
    val base = Files.createTempDirectory("aurora-call-").toFile()
    try {
        val home = File(base, "home").apply { mkdirs() }
        val store = PluginStore(File(base, "plugins"))
        val registry = PluginRegistry(store)
        val runner = LocalRunner(home)
        val calls = PluginCall(StubContext(), registry, store, { null }, runner)

        ok("install the AI plugin", registry.install(manifest("demo"), mapOf("hello.sh" to HELLO_SH.toByteArray()), BUILT_INS).ok)
        ok("install the user plugin", registry.install(manifest("mine", author = "you"), mapOf("hello.sh" to HELLO_SH.toByteArray()), BUILT_INS).ok)

        // Blocked reasons, identical for every caller.
        ok("an unknown target is blocked", calls.decide(null) is PluginCall.Decision.Blocked)
        ok("an unknown tool is blocked", calls.decide(calls.find("demo", "ghost")) is PluginCall.Decision.Blocked)

        // The first-run floor: AI-authored asks once, the user's own does not.
        ok("an AI-authored first run asks", calls.decide(calls.find("demo", "hello")) is PluginCall.Decision.Ask)
        ok("a user-authored plugin runs without the floor", calls.decide(calls.find("mine", "hello")) is PluginCall.Decision.Run)
        store.setApproved("demo")
        ok("after approval it runs", calls.decide(calls.find("demo", "hello")) is PluginCall.Decision.Run)

        // Disabled, safe mode, boot window.
        registry.setEnabled("demo", false)
        val disabled = calls.decide(calls.find("demo", "hello"))
        ok("a disabled plugin is blocked", disabled is PluginCall.Decision.Blocked && (disabled as PluginCall.Decision.Blocked).reason.contains("disabled"))
        registry.setEnabled("demo", true)
        registry.setSafeMode(true)
        ok("safe mode blocks every call", calls.decide(calls.find("demo", "hello")) is PluginCall.Decision.Blocked)
        registry.setSafeMode(false)
        val graced = PluginRegistry(PluginStore(File(base, "plugins")), bootGraceSeconds = 2)
        val gracedCalls = PluginCall(StubContext(), graced, graced.store, { null }, runner)
        val during = gracedCalls.decide(gracedCalls.find("demo", "hello"))
        ok("the boot window blocks with the countdown", during is PluginCall.Decision.Blocked && (during as PluginCall.Decision.Blocked).reason.contains("still starting"))
        graced.endBootGrace()
        ok("after the window calls run", gracedCalls.decide(gracedCalls.find("demo", "hello")) is PluginCall.Decision.Run)

        // Always-allow covers the floor for a read-only plugin, before any approval.
        ok("install a read-only plugin", registry.install(manifest("ro", tool = "peek", kind = "READ", perms = "\"read_workspace\""), mapOf("hello.sh" to HELLO_SH.toByteArray()), BUILT_INS).ok)
        ok("always-allow can be set for a read-only plugin", store.setAlwaysAllow("ro", true).ok)
        ok("always-allow decides without an approval", calls.decide(calls.find("ro", "peek")) is PluginCall.Decision.Run)

        // The chat gate on top of the same floor.
        ok("the chat gate allows a READ tool in Read-only mode", calls.chatGate(calls.find("demo", "hello"), PermissionMode.READ_ONLY).gate == Gate.ALLOW)
        val execPlugin = manifest("execer", kind = "EXEC", perms = "\"exec_termux\"")
        registry.install(execPlugin, mapOf("hello.sh" to HELLO_SH.toByteArray()), BUILT_INS)
        store.setApproved("execer")
        ok("EXEC asks in ASK mode", calls.chatGate(calls.find("execer", "hello"), PermissionMode.ASK).gate == Gate.ASK)
        ok("EXEC allows in Full auto", calls.chatGate(calls.find("execer", "hello"), PermissionMode.FULL_AUTO).gate == Gate.ALLOW)
        ok("the matrix matches the built-in one", calls.chatGate(calls.find("execer", "hello"), PermissionMode.ASK).gate == gateFor(com.aurora.agent.tools.ToolKind.EXEC, PermissionMode.ASK))

        // A real run through the protocol.
        val target = calls.find("demo", "hello")!!
        val result = calls.run(target, """{"x":1}""")
        ok("the run reaches the script", !result.isError && result.output.contains("hello from demo"), result.output)
        ok("the summary names the plugin and tool", result.summary == "demo.hello", result.summary)
        ok("no checkpoint id without a write permission", result.undoId == null)

        // The preview the user approves is the chat's preview.
        val preview = calls.preview(target, """{"x":1}""").joinToString("\n") { it.text }
        ok("the preview names the plugin, the tool and the arguments", preview.contains("Call demo") && preview.contains("hello") && preview.contains("""{"x":1}"""), preview)
    } finally {
        deleteTree(base)
    }

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures call-path checks failed")
}
