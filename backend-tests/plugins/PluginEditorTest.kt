import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.plugins.PluginStore
import java.io.File
import java.nio.file.Files

/*
 * Editing everything about a plugin from the phone: the manifest saves through the full validator
 * and the file-reference checks, files can be added, renamed and deleted (never out from under a
 * reference), and the built-in name list a chat captured is what the editor validates against.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private val BUILT_INS = setOf("run_command", "read_file")

private fun manifest(
    id: String = "editable",
    version: Int = 1,
    description: String = "editable",
    entry: String = "act.sh",
    page: String = "ui/main.json",
    settings: String = """{"key":"loud","type":"bool","label":"Loud","default":false}""",
    toolName: String = "act",
): String = """
{
  "schema": 1,
  "id": "$id",
  "name": "Editable",
  "version": $version,
  "description": "$description",
  "category": "Tools",
  "author": "ai",
  "enabled": true,
  "permissions": [],
  "contributes": {
    "tools": [{"name":"$toolName","description":"Act.","schema":{"type":"object"},"kind":"READ","run":{"runtime":"bash","entry":"$entry","timeout_sec":10}}],
    "settings": [$settings],
    "ui": {"page": "$page"}
  }
}
"""

private val PAGE = """{"nodes":[{"type":"switch","setting":"loud","label":"Loud"},{"type":"image","file":"pic.png"}]}"""

fun main() {
    val base = Files.createTempDirectory("aurora-editor-").toFile()
    try {
        val store = PluginStore(File(base, "plugins"))
        val registry = PluginRegistry(store)
        ok("install with a page and an image", store.install(
            manifest(), mapOf("act.sh" to "#!/bin/bash\necho ok".toByteArray(), "ui/main.json" to PAGE.toByteArray(), "pic.png" to ByteArray(8)),
            BUILT_INS,
        ).ok)

        // Manifest saves: validated, referenced, snapshotted, enabled state kept.
        registry.setEnabled("editable", false)
        val bad = store.saveManifest("editable", manifest(description = "").replace("\"description\": \"\"", "\"description\": \"\" \"\""), BUILT_INS)
        ok("a malformed manifest is refused with problems", !bad.ok && bad.error!!.isNotEmpty())
        ok("and nothing changed", store.manifestOf("editable")?.description == "editable")

        val unknownKey = manifest().replace("\"category\": \"Tools\",", "\"category\": \"Tools\", \"sidebar\": true,")
        ok("an unknown manifest key is refused", !store.saveManifest("editable", unknownKey, BUILT_INS).ok)
        ok("the manifest is untouched after a refusal", store.manifestOf("editable")?.description == "editable")

        val slotsBefore = store.historySlots("editable").size
        ok("a valid manifest save works", store.saveManifest("editable", manifest(version = 2, description = "edited by hand"), BUILT_INS).ok)
        ok("the change landed", store.manifestOf("editable")?.description == "edited by hand" && store.manifestOf("editable")?.version == 2)
        ok("the user's disabled choice is kept", store.manifestOf("editable")?.enabled == false)
        ok("the old content took a history slot", store.historySlots("editable").size == slotsBefore + 1)
        ok("the save is audited", store.audit().any { it.contains("\"action\":\"manifest\"") })
        registry.setEnabled("editable", true)

        ok("changing the id is refused", !store.saveManifest("editable", manifest(id = "other"), BUILT_INS).ok)
        ok("an entry that is not a file is refused", !store.saveManifest("editable", manifest(entry = "missing.sh"), BUILT_INS).ok)
        ok("a page that no longer exists is refused", !store.saveManifest("editable", manifest(page = "ui/ghost.json"), BUILT_INS).ok)
        val unbound = manifest(settings = """{"key":"quiet","type":"bool","label":"Quiet","default":false}""")
        ok("a page bound to a removed setting is refused", !store.saveManifest("editable", unbound, BUILT_INS).ok)
        ok("the refusals name the reference", store.saveManifest("editable", unbound, BUILT_INS).error!!.contains("setting"), store.saveManifest("editable", unbound, BUILT_INS).error ?: "")

        // Files: add, rename, delete — with references protected.
        ok("a new file can be added", store.writeFile("editable", "notes.txt", "hello".toByteArray()).ok)
        ok("deleting the tool's script is refused", !store.deleteFile("editable", "act.sh").ok)
        ok("deleting the page is refused", !store.deleteFile("editable", "ui/main.json").ok)
        ok("deleting a page image is refused", !store.deleteFile("editable", "pic.png").ok)
        ok("deleting a traversal path is refused", !store.deleteFile("editable", "../plugin.json").ok)
        ok("deleting an unreferenced file works", store.deleteFile("editable", "notes.txt").ok)
        ok("and it is gone", store.readFile("editable", "notes.txt") == null && store.listFiles("editable").none { it == "notes.txt" })
        ok("the delete is audited", store.audit().any { it.contains("\"action\":\"filedelete\"") })

        ok("a new file for the rename", store.writeFile("editable", "old.txt", "x".toByteArray()).ok)
        ok("renaming a referenced file is refused", !store.renameFile("editable", "act.sh", "act2.sh").ok)
        ok("renaming a traversal source is refused", !store.renameFile("editable", "../x", "y").ok)
        ok("renaming onto an existing file is refused", !store.renameFile("editable", "old.txt", "pic.png").ok)
        ok("renaming an unreferenced file works", store.renameFile("editable", "old.txt", "new.txt").ok)
        ok("the new name exists and the old one does not", store.readFile("editable", "new.txt")?.decodeToString() == "x" && store.readFile("editable", "old.txt") == null)
        ok("the rename is audited", store.audit().any { it.contains("\"action\":\"filerename\"") })

        // The built-in names captured from a chat's tool build gate the editor.
        val store2 = PluginStore(File(base, "plugins2"))
        val registry2 = PluginRegistry(store2)
        ok("before any chat, a shadowing manifest can be saved", store2.install(
            manifest(id = "shadow", toolName = "act"), mapOf("act.sh" to "x".toByteArray(), "ui/main.json" to PAGE.toByteArray(), "pic.png" to ByteArray(1)),
            BUILT_INS,
        ).ok)
        val shadow = manifest(id = "shadow", toolName = "read_file")
        ok("before any chat the editor does not know the built-ins", store2.saveManifest("shadow", shadow, emptySet()).ok)
        registry2.noteBuiltInToolNames(setOf("read_file"))
        ok("after a chat captured them the editor refuses the shadow",
            !registry2.saveManifest("shadow", shadow).ok)
        ok("the captured refusal names the collision", registry2.saveManifest("shadow", shadow).error!!.contains("built-in"),
            registry2.saveManifest("shadow", shadow).error ?: "")
    } finally {
        deleteTree(base)
    }

    println(if (failures == 0) "ALL PASSED" else "FAILURES: $failures")
    if (failures != 0) throw IllegalStateException("$failures editor checks failed")
}
