import com.aurora.agent.plugins.PluginLimits
import com.aurora.agent.plugins.PluginManifest
import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.plugins.PluginStore
import com.aurora.agent.plugins.PluginValidation
import java.io.File
import java.nio.file.Files

/*
 * The plugin store: install, update with history, rollback, enable/disable, per-plugin settings,
 * the audit log and safe mode, on a throw-away folder. Plus the safety properties the folder
 * layout must keep: no path escapes, no symlink following, no resurrection of a disabled plugin.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private val BUILT_INS = setOf("run_command", "read_file")

private fun manifest(id: String = "demo", version: Int = 1, text: String = "use wisely", tool: String = "hello"): String = """
{
  "schema": 1,
  "id": "$id",
  "name": "Demo $version",
  "version": $version,
  "description": "$text",
  "category": "Utilities",
  "author": "ai",
  "enabled": true,
  "permissions": ["exec_termux"],
  "contributes": {
    "tools": [{"name":"$tool","description":"Say hello.","schema":{"type":"object"},"kind":"EXEC","run":{"runtime":"python","entry":"hello.py","timeout_sec":30}}],
    "settings": [{ "key": "greeting", "type": "string", "label": "Greeting", "default": "hi" }]
  }
}
"""

private fun files(vararg pairs: Pair<String, String>) = pairs.associate { it.first to it.second.toByteArray() }

fun main() {
    val base = Files.createTempDirectory("aurora-plugins-").toFile()
    try {
        val store = PluginStore(File(base, "plugins"))
        val registry = PluginRegistry(store)

        // Install and read back.
        ok("install succeeds", store.install(manifest(), files("hello.py" to "print(1)"), BUILT_INS).ok)
        ok("the plugin is listed", store.loadAll().size == 1)
        ok("the manifest came back whole", store.manifestOf("demo")?.name == "Demo 1")
        ok("the files came back", store.readFile("demo", "hello.py")?.decodeToString() == "print(1)")
        ok("the file list is right", store.listFiles("demo") == listOf("hello.py"))
        ok("a nested file is listed", store.install(manifest(), files("hello.py" to "print(1)", "ui/main.json" to "{}"), BUILT_INS).ok &&
            store.listFiles("demo") == listOf("hello.py", "ui/main.json"))

        // Validation is enforced by the store, not just the validator.
        ok("an invalid manifest is refused", !store.install(manifest(id = "Bad/Id"), files(), BUILT_INS).ok)
        ok("and nothing was written for it", File(base, "plugins/Bad/Id").exists().not() && store.loadAll().size == 1)
        ok("a tool shadowing a built-in is refused", !store.install(manifest(tool = "run_command"), files(), BUILT_INS).ok)
        ok("a traversal file name is refused", !store.install(manifest(), files("../escape.py" to "x"), BUILT_INS).ok)
        ok("and the traversal file was not written", File(base, "escape.py").exists().not())

        // History: an update preserves the old content in a slot.
        ok("update to version 2", store.install(manifest(version = 2, text = "second"), files("hello.py" to "print(2)"), BUILT_INS).ok)
        ok("the live content is the new one", store.manifestOf("demo")?.description == "second")
        val slots = store.historySlots("demo")
        ok("every update kept a slot (the nested-file install was one too)", slots.size == 2, slots.toString())
        ok("the newest slot holds the state before this update", slots.firstOrNull()?.second == 1, slots.toString())

        ok("rollback to slot ${slots.first().first} works", store.rollback("demo", slots.first().first).ok)
        ok("rollback restored version 1", store.manifestOf("demo")?.description == "use wisely", store.manifestOf("demo")?.description ?: "null")
        ok("rollback restored the old file", store.readFile("demo", "hello.py")?.decodeToString() == "print(1)")
        ok("the pre-rollback content is preserved too", store.historySlots("demo").size == 3, store.historySlots("demo").toString())

        // History is bounded like checkpoints are.
        for (v in 3..9) store.install(manifest(version = v, text = "v$v"), files("hello.py" to "print($v)"), BUILT_INS)
        ok("history is pruned to ${PluginStore.HISTORY_KEPT} slots", store.historySlots("demo").size == PluginStore.HISTORY_KEPT, store.historySlots("demo").toString())
        ok("the newest slot holds the state before the last update", store.historySlots("demo").first().second == 8, store.historySlots("demo").toString())

        // Enable/disable, and an update never resurrects what the user turned off.
        ok("disable works", registry.setEnabled("demo", false).ok)
        ok("the disable is visible", registry.plugins.value.single().let { it.manifest.id == "demo" && !it.enabled })
        ok("the disable is persisted", PluginRegistry(PluginStore(File(base, "plugins"))).plugins.value.single().enabled.not())
        ok("update keeps the disabled state", store.install(manifest(version = 10), files("hello.py" to "print(10)"), BUILT_INS).ok &&
            store.manifestOf("demo")?.enabled == false)
        ok("re-enable works", registry.setEnabled("demo", true).ok)

        // Settings live in the plugin's own file and are checked against the schema.
        ok("a valid setting is stored", store.writeSetting("demo", "greeting", "hello").ok)
        ok("and reads back", store.readSettings("demo").optString("greeting", "") == "hello")
        ok("a wrong-type setting is refused", !store.writeSetting("demo", "greeting", 42).ok)
        ok("an unknown setting is refused", !store.writeSetting("demo", "unknown", "x").ok)
        ok("settings survive an update", store.install(manifest(version = 11), files("hello.py" to "x"), BUILT_INS).ok &&
            store.readSettings("demo").optString("greeting", "") == "hello")

        // Reads never escape the plugin folder and never follow links.
        ok("a traversal read returns nothing", store.readFile("demo", "../plugin.json") == null)
        ok("a traversal name is refused outright", !PluginValidation.isSafeRelPath("../plugin.json"))
        val outside = Files.createTempDirectory("aurora-outside-").toFile()
        try {
            File(outside, "secret.txt").writeText("hit")
            Files.createSymbolicLink(File(base, "plugins/demo/files/link.txt").toPath(), File(outside, "secret.txt").toPath())
            ok("a symlinked file is not listed", store.listFiles("demo").none { it.contains("link") }, store.listFiles("demo").toString())
            ok("a symlinked file cannot be read", store.readFile("demo", "link.txt") == null)
            ok("update leaves the outside file alone", store.install(manifest(version = 12), files("hello.py" to "x"), BUILT_INS).ok &&
                File(outside, "secret.txt").readText() == "hit")
        } finally {
            deleteTree(outside)
        }

        // The phone-side editor's save: inside files/ only, audited, no history slot.
        val slotsBeforeEdit = store.historySlots("demo").size
        ok("a file edit saves", store.writeFile("demo", "hello.py", "print(99)".toByteArray()).ok)
        ok("and reads back", store.readFile("demo", "hello.py")?.decodeToString() == "print(99)")
        ok("a file edit takes no history slot", store.historySlots("demo").size == slotsBeforeEdit)
        ok("a traversal save is refused", !store.writeFile("demo", "../escape.py", "x".toByteArray()).ok)
        ok("a traversal save writes nothing", !File(base, "plugins/demo/escape.py").exists() && !File(base, "plugins/escape.py").exists())
        ok("an absolute save is refused", !store.writeFile("demo", "/tmp/escape.py", "x".toByteArray()).ok)
        val linkTarget = File(base, "link-target.txt").apply { writeText("hit") }
        Files.createSymbolicLink(File(base, "plugins/demo/files/alink.txt").toPath(), linkTarget.toPath())
        ok("a save over a symlink is refused", !store.writeFile("demo", "alink.txt", "x".toByteArray()).ok)
        ok("a save to an unknown plugin is refused", !store.writeFile("ghost", "a.py", "x".toByteArray()).ok)
        ok("an oversized save is refused", !store.writeFile("demo", "big.py", ByteArray(PluginLimits.FILE_BYTES_MAX + 1)).ok)
        ok("the edit is audited", store.audit().any { it.contains("\"action\":\"file\"") })

        // Safe mode: the emergency stop reads every plugin as disabled and persists.
        registry.setSafeMode(true)
        ok("safe mode marks everything disabled", registry.plugins.value.none { it.enabled })
        ok("safe mode is visible as state", registry.safeMode.value)
        ok("safe mode survives a new registry", PluginRegistry(PluginStore(File(base, "plugins"))).safeMode.value)
        registry.setSafeMode(false)
        ok("safe mode off brings plugins back", registry.plugins.value.single().enabled)

        // Safe mode can carry a reason, and the crash marker is consumed exactly once.
        ok("a manual safe mode has no reason", store.safeModeReason() == null)
        store.setSafeMode(true, "crash")
        ok("a crash reason is stored", PluginStore(File(base, "plugins")).safeModeReason() == "crash")
        store.setSafeMode(false)
        ok("turning safe mode off clears the reason", PluginStore(File(base, "plugins")).safeModeReason() == null)
        store.markCrashWhileActive()
        val firstMarker = store.takeCrashMarker()
        val secondMarker = store.takeCrashMarker()
        ok("a crash marker is consumed once", firstMarker != null && secondMarker == null)

        // Delete and audit.
        ok("delete works", registry.delete("demo").ok)
        ok("delete removes the folder", !File(base, "plugins/demo").exists())
        ok("deleting twice fails clearly", !registry.delete("demo").ok)
        val log = store.audit()
        ok("the audit log recorded the install", log.any { it.contains("\"action\":\"install\"") })
        ok("the audit log recorded the enable change", log.any { it.contains("\"action\":\"enable\"") })
        ok("the audit log recorded the rollback", log.any { it.contains("\"action\":\"rollback\"") })
        ok("the audit log recorded the delete", log.any { it.contains("\"action\":\"delete\"") })
        ok("the audit log recorded safe mode", log.any { it.contains("\"action\":\"safemode\"") })
    } finally {
        deleteTree(base)
    }

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures plugin store checks failed")
}
