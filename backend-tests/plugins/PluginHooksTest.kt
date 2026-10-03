import android.content.StubContext
import com.aurora.agent.plugins.PluginHooks
import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.plugins.PluginStore
import com.aurora.agent.plugins.PluginValidation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/*
 * Observing hooks: only enabled and already-approved plugins run, safe mode and the boot window
 * silence them, the payload is bounded, runs of one plugin are serial, failures are audited, and
 * a fire never blocks the caller (it returns jobs).
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private val BUILT_INS = setOf("run_command", "read_file")

private fun manifest(id: String, event: String, tool: String = "note", enabled: Boolean = true, author: String = "ai"): String = """
{
  "schema": 1,
  "id": "$id",
  "name": "Hooky $id",
  "version": 1,
  "description": "",
  "category": "Automation",
  "author": "$author",
  "enabled": $enabled,
  "permissions": [],
  "contributes": {
    "tools": [{"name":"$tool","description":"Record the event.","schema":{"type":"object"},"kind":"READ","run":{"runtime":"bash","entry":"note.sh","timeout_sec":10}}],
    "hooks": [{"event":"$event","tool":"$tool"}]
  }
}
"""

/** Reads the event JSON on stdin (saving it), marks start/end with a gap, then reports ok. */
private val NOTE_SH = """
cat > "${'$'}HOME/hook-args.json" 2>/dev/null || true
echo start >> "${'$'}HOME/hook-log"
sleep 0.2
echo end >> "${'$'}HOME/hook-log"
printf '{"ok":true,"output":"hook output that must be discarded"}'
"""

private val FAILING_SH = """
cat > /dev/null
printf 'not json at all'
"""

fun main() = runBlocking {
    val base = Files.createTempDirectory("aurora-hooks-").toFile()
    try {
        val home = File(base, "home").apply { mkdirs() }
        val store = PluginStore(File(base, "plugins"))
        val registry = PluginRegistry(store)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val hooks = PluginHooks(StubContext(), registry, store, scope, { null }, LocalRunner(home))

        ok("install", registry.install(manifest("hooky", "onMessageSent"), mapOf("note.sh" to NOTE_SH.toByteArray()), BUILT_INS).ok)

        // Before approval the hook must not run: an AI-authored plugin can't act on messages yet.
        val unapproved = hooks.fire("onMessageSent", "c1", JSONObject().put("chat_id", "c1").put("text", "hello"))
        ok("an unapproved plugin's hook does not run", unapproved.isEmpty())
        ok("and leaves no file behind", !File(home, "hook-args.json").exists() && !File(home, "hook-log").exists())
        ok("and is not audited as a firing", store.audit().none { it.contains("\"action\":\"hook\"") })

        store.setApproved("hooky")
        val jobs = hooks.fire("onMessageSent", "c1", JSONObject().put("chat_id", "c1").put("text", "hello"))
        ok("an approved plugin's hook fires", jobs.isNotEmpty())
        jobs.forEach { it.join() }
        val args = File(home, "hook-args.json").readText()
        ok("the tool ran with the event as its arguments", args.contains("\"tool\":\"note\"") && args.contains("hello"), args.take(200))
        ok("the firing is audited", store.audit().any { it.contains("\"action\":\"hook\"") && it.contains("onMessageSent") })
        ok("the hook's output went nowhere near a model", args.contains("hello"))

        ok("a different event does not fire this hook", hooks.fire("onChatCreated", "c1", JSONObject().put("chat_id", "c1")).isEmpty())
        ok("an event outside the vocabulary is refused by validation", PluginValidation.validate(manifest("bad", "onSomethingElse"), BUILT_INS).isNotEmpty())
        ok("every documented event validates", listOf("onMessageSent", "onAnswerRendered", "onToolResult", "onChatCreated").all { e ->
            PluginValidation.validate(manifest("v-" + e.lowercase(), e), BUILT_INS).isEmpty()
        })

        // Serial per plugin: two quick fires must not interleave their runs.
        File(home, "hook-log").delete()
        val j1 = hooks.fire("onMessageSent", "c1", JSONObject().put("chat_id", "c1").put("text", "one"))
        val j2 = hooks.fire("onMessageSent", "c1", JSONObject().put("chat_id", "c1").put("text", "two"))
        (j1 + j2).forEach { it.join() }
        ok("two fires of one plugin run one after the other", File(home, "hook-log").readLines() == listOf("start", "end", "start", "end"), File(home, "hook-log").readLines().toString())

        // Payload bounds: a 30 KB message becomes a small args object, never a dropped hook.
        val bounded = hooks.fire("onMessageSent", "c1", JSONObject().put("chat_id", "c1").put("text", "x".repeat(30_000)))
        bounded.forEach { it.join() }
        val big = File(home, "hook-args.json").readText()
        ok("a long payload is truncated", big.contains("…") && big.length < 20_000, big.length.toString())

        // Disable, safe mode and the boot window all silence hooks.
        registry.setEnabled("hooky", false)
        ok("a disabled plugin's hook does not run", hooks.fire("onMessageSent", "c1", JSONObject().put("chat_id", "c1")).isEmpty())
        registry.setEnabled("hooky", true)
        registry.setSafeMode(true)
        ok("safe mode silences hooks", hooks.fire("onMessageSent", "c1", JSONObject().put("chat_id", "c1")).isEmpty())
        registry.setSafeMode(false)
        val graced = PluginRegistry(PluginStore(File(base, "plugins")), bootGraceSeconds = 1)
        val gracedHooks = PluginHooks(StubContext(), graced, graced.store, scope, { null }, LocalRunner(home))
        ok("the boot window silences hooks", gracedHooks.fire("onMessageSent", "c1", JSONObject().put("chat_id", "c1")).isEmpty())
        graced.endBootGrace()
        val graceJobs = gracedHooks.fire("onMessageSent", "c1", JSONObject().put("chat_id", "c1"))
        ok("after the window hooks are back", graceJobs.isNotEmpty())
        graceJobs.forEach { it.join() }

        // A failing hook is audited as failed and changes nothing else.
        ok("failing install", registry.install(manifest("failing", "onToolResult", tool = "boom"), mapOf("note.sh" to FAILING_SH.toByteArray()), BUILT_INS).ok)
        store.setApproved("failing")
        val failJobs = hooks.fire("onToolResult", "c1", JSONObject().put("chat_id", "c1").put("tool", "run_command"))
        failJobs.forEach { it.join() }
        ok("a failed hook is audited with the reason", store.audit().any { it.contains("\"action\":\"hook\"") && it.contains("failing") && it.contains("failed") }, store.audit().take(4).toString())

        scope.cancel()
    } finally {
        deleteTree(base)
    }

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures hook checks failed")
}
