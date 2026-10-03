import android.content.StubContext
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.plugins.PluginStore
import com.aurora.agent.plugins.PluginTools
import com.aurora.agent.tools.Gate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files

/*
 * The boot window and crash recovery: for the first seconds of a process nothing plugin-related is
 * active (no tools, no calls), safe mode chosen during the window sticks, and a crash that happened
 * while plugins were active turns safe mode on at the next launch.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private val BUILT_INS = setOf("run_command", "read_file")
private val HELLO_SH = "printf '{\"ok\":true,\"output\":\"hello\"}\\n'"

private fun manifest(id: String = "demo") = """
{
  "schema": 1,
  "id": "$id",
  "name": "Demo $id",
  "version": 1,
  "description": "test plugin",
  "category": "Utilities",
  "author": "ai",
  "enabled": true,
  "permissions": ["exec_termux"],
  "contributes": {
    "tools": [{"name":"hello","description":"Say hello.","schema":{"type":"object"},"kind":"READ","run":{"runtime":"bash","entry":"hello.sh","timeout_sec":10}}]
  }
}
"""

private fun call(name: String, args: String) = ModelEvent.ToolCall("id-$name", name, args)

fun main() = runBlocking {
    val base = Files.createTempDirectory("aurora-plugin-boot-").toFile()
    try {
        // No grace: the default behaves exactly as before.
        val plain = PluginRegistry(PluginStore(File(base, "plain")))
        ok("a registry without boot grace is active at once", plain.bootGrace.value == 0)
        ok("and reports nothing enabled when nothing is installed", plain.enabled().isEmpty())

        // A plugin for the grace tests.
        val store = PluginStore(File(base, "plugins"))
        ok("install for the grace tests", store.install(manifest(), mapOf("hello.sh" to HELLO_SH.toByteArray()), BUILT_INS).ok)
        val runner = LocalRunner(File(base, "home"))

        // The window: the plugin is listed but contributes nothing and cannot be called.
        val grace = PluginRegistry(store, bootGraceSeconds = 5)
        ok("the grace starts counting at the given seconds", grace.bootGrace.value == 5)
        ok("the plugin is listed but not active", grace.plugins.value.size == 1 && grace.enabled().isEmpty())
        val gated = PluginTools(StubContext(), grace, store, { null }, runner)
        ok("the boot window keeps plugin specs out of the tool list", gated.specs.none { it.name.startsWith("plug__") }, gated.specs.map { it.name }.toString())
        val blocked = gated.gate(call("plugin_call", """{"plugin_id":"demo","tool":"hello"}"""), PermissionMode.FULL_AUTO)
        ok("a plugin call during the window blocks with the countdown", blocked?.gate == Gate.BLOCK && blocked.reason?.contains("starting") == true, blocked?.reason ?: "null")

        // Ending the grace activates it, and the normal gate contract resumes.
        grace.endBootGrace()
        ok("ending the grace activates the plugin", grace.enabled().size == 1)
        ok("the spec appears after the grace", PluginTools(StubContext(), grace, store, { null }, runner).specs.any { it.name == "plug__demo__hello" })
        val open = PluginTools(StubContext(), grace, store, { null }, runner).gate(call("plug__demo__hello", "{}"), PermissionMode.FULL_AUTO)
        ok("the first run goes back to the normal floor", open?.gate == Gate.ASK, open?.gate.toString())

        // The countdown reaches zero on its own.
        val ticking = PluginRegistry(store, bootGraceSeconds = 1)
        ok("the ticking registry starts at 1", ticking.bootGrace.value == 1)
        withTimeout(3000) { ticking.bootGrace.first { it == 0 } }
        ok("the countdown ends by itself", ticking.enabled().size == 1)

        // Safe mode chosen during the window keeps plugins off after it.
        val safeDuringBoot = PluginRegistry(store, bootGraceSeconds = 5)
        ok("safe mode can be turned on during the window", safeDuringBoot.setSafeMode(true).ok)
        safeDuringBoot.endBootGrace()
        ok("plugins stay off after a safe-mode choice in the window", safeDuringBoot.enabled().isEmpty() && safeDuringBoot.safeMode.value)
        safeDuringBoot.setSafeMode(false)

        // A crash marker: the next registry recovers into safe mode, once.
        store.markCrashWhileActive()
        val recovered = PluginRegistry(store)
        ok("a crash marker turns safe mode on at the next launch", recovered.safeMode.value)
        ok("the reason says crash", store.safeModeReason() == "crash")
        ok("the marker is consumed", store.takeCrashMarker() == null)
        ok("the recovery is audited", store.audit().any { it.contains("safemode") && it.contains("crash") })
        recovered.setSafeMode(false)

        // noteCrashIfActive only writes the marker when plugins are active.
        val noteStore = PluginStore(File(base, "note"))
        noteStore.install(manifest(), mapOf("hello.sh" to HELLO_SH.toByteArray()), BUILT_INS)
        val booting = PluginRegistry(noteStore, bootGraceSeconds = 5)
        booting.noteCrashIfActive()
        ok("no crash marker while the boot window runs", noteStore.takeCrashMarker() == null)
        booting.endBootGrace()
        booting.noteCrashIfActive()
        ok("a crash while active leaves the marker", noteStore.takeCrashMarker() != null)
        booting.setSafeMode(true)
        booting.noteCrashIfActive()
        ok("no crash marker in safe mode", noteStore.takeCrashMarker() == null)

        // With no plugins installed the window is skipped entirely.
        val empty = PluginRegistry(PluginStore(File(base, "empty")), bootGraceSeconds = 5)
        ok("a registry with no plugins skips the window", empty.bootGrace.value == 0)
    } finally {
        deleteTree(base)
    }

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures plugin boot checks failed")
}
