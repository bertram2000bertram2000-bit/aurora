import android.content.StubContext
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.plugins.PluginAdminTools
import com.aurora.agent.plugins.PluginManifest
import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.plugins.PluginRunner
import com.aurora.agent.plugins.PluginStore
import com.aurora.agent.plugins.PluginTool
import java.io.File
import java.nio.file.Files
import org.json.JSONObject

/*
 * The script protocol against real bash and Python: the JSON contract on stdin and stdout, the
 * environment a plugin gets, and every way a script can misbehave (error result, non-zero exit,
 * garbage on stdout, no output, too much output, running past its limit). Plus export/import.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private fun tool(runtime: String, entry: String, timeout: Int = 5): PluginTool =
    PluginTool("hello", "Say hello.", JSONObject(), "READ", com.aurora.agent.plugins.PluginRun(runtime, entry, timeout))

private fun manifest(id: String = "demo"): String = """
{
  "schema": 1,
  "id": "$id",
  "name": "Demo",
  "version": 1,
  "description": "protocol test",
  "category": "Utilities",
  "author": "you",
  "enabled": true,
  "permissions": ["read_workspace"],
  "contributes": {
    "tools": [{"name":"hello","description":"Say hello.","schema":{"type":"object"},"kind":"READ","run":{"runtime":"python","entry":"hello.py","timeout_sec":5}}],
    "settings": [{ "key": "greeting", "type": "string", "label": "Greeting", "default": "hi" }]
  }
}
"""

private fun run(
    runner: PluginRunner,
    entry: String,
    runtime: String = "python",
    code: String,
    args: String = "{}",
    timeout: Int = 5,
): PluginRunner.Outcome {
    val files = mapOf(entry to code.toByteArray())
    return kotlinx.coroutines.runBlocking {
        runner.run(StubContext(), "demo", tool(runtime, entry, timeout), files, args, null, """{"greeting":"hi"}""")
    }
}

fun main() {
    val base = Files.createTempDirectory("aurora-plugin-protocol-").toFile()
    try {
        val home = File(base, "home")
        val runner = PluginRunner(LocalRunner(home))

        // Happy path, Python: reads the protocol input and answers per the protocol.
        val protocolPy = """
import json, sys
req = json.load(sys.stdin)
print(json.dumps({"ok": True, "output": req["tool"] + "/" + req["args"].get("name", "?") + "/" + req["settings"]["greeting"]}))
""".trim()
        val good = run(runner, "hello.py", code = protocolPy, args = """{"name":"name"}""")
        ok("python success: one JSON object in, one out", good.ok && good.output == "hello/name/hi", good.output + (good.error ?: ""))
        ok("and no error is set", good.error == null)

        // The environment the design promises, and nothing more.
        val env = run(runner, "env.py", code = """
import json, os
print(json.dumps({"ok": True, "output": "|".join([os.environ.get("AURORA_PLUGIN_ID", ""), os.environ.get("AURORA_PLUGIN_DIR", ""), os.environ.get("AURORA_WORKSPACE", ""), os.environ.get("AURORA_SETTINGS", "")])}))
""".trim())
        ok("the environment carries the plugin id and settings",
            env.ok && env.output.startsWith("demo|") && env.output.contains("greeting"), env.output + (env.error ?: ""))

        // Failure shapes.
        val reported = run(runner, "hello.py", code = "print('{\"ok\":false,\"error\":\"it broke\"}')")
        ok("ok:false comes back as an error", !reported.ok && reported.error == "it broke", reported.error ?: "")

        val crashed = run(runner, "hello.py", code = "import sys; sys.exit(3)")
        ok("a non-zero exit is an error naming the exit", !crashed.ok && crashed.error!!.contains("3"), crashed.error ?: "")

        val garbage = run(runner, "hello.py", code = "print('not json at all')")
        ok("garbage on stdout is refused", !garbage.ok && garbage.error!!.contains("not one JSON object"), garbage.error ?: "")

        val quiet = run(runner, "hello.py", code = "pass")
        ok("no output at all is refused", !quiet.ok && quiet.error!!.contains("no output"), quiet.error ?: "")

        val huge = run(runner, "hello.py", code = "print('x' * 200000)")
        ok("oversize output is refused", !huge.ok && huge.error!!.contains("too much output"), huge.error ?: "")

        val slow = run(runner, "hello.sh", runtime = "bash", code = "sleep 5", timeout = 1)
        ok("a script past its limit is stopped", !slow.ok && slow.error!!.contains("limit"), slow.error ?: "")

        // The files are synced once by content hash and reused.
        val markerFiles = mapOf("hello.py" to "print(1)".toByteArray())
        kotlinx.coroutines.runBlocking { runner.sync(StubContext(), "demo2", markerFiles) }
        ok("the content hash marker exists after a sync", File(home, ".aurora/plugins/demo2/.content-hash").isFile)
        ok("and holds exactly the content hash",
            File(home, ".aurora/plugins/demo2/.content-hash").readText().trim() == runner.contentHash(markerFiles))

        // Settings round trip: what the user set reaches the script.
        val store = PluginStore(File(base, "plugins"))
        val registry = PluginRegistry(store)
        val admin = PluginAdminTools(registry, store) { setOf("run_command") }
        fun call(name: String, args: String) = ModelEvent.ToolCall("t-$name", name, args)
        val create = kotlinx.coroutines.runBlocking {
            admin.execute(call("plugin_create", """{"manifest":${jsonOf(manifest())},"files":{"hello.py":${jsonOf(protocolPy)}}}"""))
        }
        ok("create works for the round trip", !create.isError, create.output)
        ok("a setting is stored", store.writeSetting("demo", "greeting", "hello").ok)
        val seen = kotlinx.coroutines.runBlocking {
            PluginRunner(LocalRunner(home)).run(
                StubContext(), "demo",
                tool("python", "hello.py"),
                store.readAllFiles("demo"), "{}", null, store.readSettings("demo").toString(),
            )
        }
        ok("the stored setting reaches the script", seen.ok && seen.output.contains("hello"), seen.output + (seen.error ?: ""))

        // Export / import round trip.
        val exported = kotlinx.coroutines.runBlocking { admin.execute(call("plugin_export", """{"id":"demo"}""")) }
        ok("export returns base64", !exported.isError && exported.output.length > 20, exported.output.take(60))
        val store2 = PluginStore(File(base, "plugins2"))
        val registry2 = PluginRegistry(store2)
        val admin2 = PluginAdminTools(registry2, store2) { setOf("run_command") }
        val imported = kotlinx.coroutines.runBlocking {
            admin2.execute(call("plugin_import", """{"zip_base64":${jsonOf(exported.output)}}"""))
        }
        ok("import restores the plugin", !imported.isError, imported.output)
        ok("import restores the manifest", store2.manifestOf("demo")?.name == "Demo")
        ok("import restores the files", String(store2.readFile("demo", "hello.py") ?: ByteArray(0)) == protocolPy)

        val badImport = kotlinx.coroutines.runBlocking { admin2.execute(call("plugin_import", """{"zip_base64":"not-a-zip"}""")) }
        ok("importing garbage fails cleanly", badImport.isError, badImport.output)

        // The validation still stands at the admin tools' door.
        val badCreate = kotlinx.coroutines.runBlocking {
            admin2.execute(call("plugin_create", """{"manifest":"{}","files":{}}"""))
        }
        ok("a bad manifest is refused with its problems", badCreate.isError && badCreate.output.contains("Refused"), badCreate.output)

        ok("the manifest of the created plugin round trips",
            PluginManifest.from(JSONObject(store.manifestOf("demo")!!.toJson().toString())).id == "demo")
    } finally {
        deleteTree(base)
    }

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures plugin protocol checks failed")
}

private fun jsonOf(s: String): String {
    val wrapped = JSONObject().put("v", s).toString()
    return wrapped.substring(5, wrapped.length - 1)
}
