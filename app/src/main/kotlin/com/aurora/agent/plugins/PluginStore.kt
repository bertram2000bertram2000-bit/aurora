package com.aurora.agent.plugins

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Where plugins live: `<root>/<id>/` with `plugin.json`, the contributed `files/`, the user's
 * `settings.json`, and `history/<n>/` snapshots for rollback. `<root>/audit.jsonl` records every
 * create, edit, delete, enable/disable and rollback, one JSON object per line.
 *
 * History model: before a change lands, the live content is copied into the next history slot, so
 * every slot is "the content as it was". Rollback preserves the present the same way before
 * restoring a slot, which makes a rollback itself undoable. The newest [HISTORY_KEPT] slots are
 * kept, matching how checkpoints prune. Settings are the user's and survive updates and rollbacks.
 *
 * Everything a plugin can name is a path: paths are checked with [PluginValidation.isSafeRelPath]
 * and symlinks are never followed (plugins are app-written plain files; the checks keep it that way).
 */
class PluginStore(private val root: File) {

    companion object {
        const val HISTORY_KEPT = 3
        const val MANIFEST_FILE = "plugin.json"
        const val SETTINGS_FILE = "settings.json"
        const val FILES_DIR = "files"
        const val HISTORY_DIR = "history"
        const val CRASH_FILE = "crash.json"
    }

    data class PluginResult(val error: String? = null) {
        val ok: Boolean get() = error == null
        companion object {
            val OK = PluginResult()
            fun fail(message: String) = PluginResult(message)
        }
    }

    init {
        root.mkdirs()
    }

    private fun dir(id: String) = File(root, id)

    /** All installed plugins, newest history slot first per plugin, in folder order. */
    @Synchronized
    fun loadAll(): List<Pair<PluginManifest, Int>> {
        val out = ArrayList<Pair<PluginManifest, Int>>()
        val dirs = root.listFiles { f -> f.isDirectory && !Files.isSymbolicLink(f.toPath()) } ?: return emptyList()
        for (d in dirs.sortedBy { it.name }) {
            val manifestFile = File(d, MANIFEST_FILE)
            if (!manifestFile.isFile) continue
            val manifest = runCatching {
                PluginManifest.from(JSONObject(String(manifestFile.readBytes(), Charsets.UTF_8)))
            }.getOrNull() ?: continue
            out.add(manifest to revisionOf(d))
        }
        return out
    }

    @Synchronized
    fun manifestOf(id: String): PluginManifest? {
        val f = File(dir(id), MANIFEST_FILE)
        if (!f.isFile) return null
        return runCatching { PluginManifest.from(JSONObject(String(f.readBytes(), Charsets.UTF_8))) }.getOrNull()
    }

    /**
     * Creates or updates a plugin. The manifest is validated first (with [builtInToolNames] so a
     * plugin can never shadow a built-in tool). On update the user's enabled choice is kept, no
     * matter what the incoming manifest says.
     */
    @Synchronized
    fun install(manifestText: String, files: Map<String, ByteArray>, builtInToolNames: Set<String>): PluginResult {
        val problems = PluginValidation.validate(manifestText, builtInToolNames) + PluginValidation.validateFiles(files)
        if (problems.isNotEmpty()) return PluginResult.fail(problems.joinToString("; "))
        val manifest = PluginManifest.from(JSONObject(manifestText))
        val refProblems = PluginValidation.validateReferences(manifest, files)
        if (refProblems.isNotEmpty()) return PluginResult.fail(refProblems.joinToString("; "))
        val d = dir(manifest.id)
        val existed = File(d, MANIFEST_FILE).isFile
        if (existed) {
            val current = manifestOf(manifest.id) ?: return PluginResult.fail("plugin is unreadable: ${manifest.id}")
            snapshot(d)
            writeManifest(d, manifest.copy(enabled = current.enabled))
        } else {
            d.mkdirs()
            writeManifest(d, manifest)
        }
        replaceFiles(File(d, FILES_DIR), files)
        audit("install", manifest.id, if (existed) "updated to version ${manifest.version}" else "created version ${manifest.version}")
        return PluginResult.OK
    }

    /**
     * Saves a manifest written by hand in the editor. It goes through the full validator and the
     * file-reference checks, so a bad edit is refused with its problems and nothing changes. The
     * id may not change and the user's enabled choice is kept; the old content takes a history slot.
     */
    @Synchronized
    fun saveManifest(id: String, manifestText: String, builtInToolNames: Set<String>): PluginResult {
        val d = dir(id)
        if (!File(d, MANIFEST_FILE).isFile) return PluginResult.fail("no such plugin: $id")
        val current = manifestOf(id) ?: return PluginResult.fail("plugin is unreadable: $id")
        val problems = PluginValidation.validate(manifestText, builtInToolNames)
        if (problems.isNotEmpty()) return PluginResult.fail(problems.joinToString("; "))
        val manifest = runCatching { PluginManifest.from(JSONObject(manifestText)) }.getOrNull()
            ?: return PluginResult.fail("manifest is not a JSON object")
        if (manifest.id != id) return PluginResult.fail("the manifest's id must stay \"$id\" (a plugin's folder is its id)")
        val refProblems = PluginValidation.validateReferences(manifest, readAllFiles(id))
        if (refProblems.isNotEmpty()) return PluginResult.fail(refProblems.joinToString("; "))
        snapshot(d)
        writeManifest(d, manifest.copy(enabled = current.enabled))
        audit("manifest", id, "saved by hand")
        return PluginResult.OK
    }

    /**
     * Deletes one file from the plugin's `files/`. Refused while the manifest or its page still
     * refers to it: every saved state of a plugin has its files, so nothing can half-break.
     */
    @Synchronized
    fun deleteFile(id: String, path: String): PluginResult {
        val d = dir(id)
        if (!File(d, MANIFEST_FILE).isFile) return PluginResult.fail("no such plugin: $id")
        val target = safeFileTarget(d, path) ?: return PluginResult.fail("not a safe plugin file path: $path")
        if (!target.isFile || Files.isSymbolicLink(target.toPath())) return PluginResult.fail("no such file: $path")
        val manifest = manifestOf(id) ?: return PluginResult.fail("plugin is unreadable: $id")
        referenceOf(manifest, id, path)?.let { return PluginResult.fail("$path is still used by $it; change plugin.json first") }
        if (!target.delete()) return PluginResult.fail("could not delete $path")
        audit("filedelete", id, path)
        return PluginResult.OK
    }

    /** Renames one file inside `files/`. Refused while the manifest still refers to the old name. */
    @Synchronized
    fun renameFile(id: String, from: String, to: String): PluginResult {
        val d = dir(id)
        if (!File(d, MANIFEST_FILE).isFile) return PluginResult.fail("no such plugin: $id")
        val source = safeFileTarget(d, from) ?: return PluginResult.fail("not a safe plugin file path: $from")
        val target = safeFileTarget(d, to) ?: return PluginResult.fail("not a safe plugin file path: $to")
        if (!source.isFile || Files.isSymbolicLink(source.toPath())) return PluginResult.fail("no such file: $from")
        if (Files.exists(target.toPath())) return PluginResult.fail("there is already a file named $to")
        val manifest = manifestOf(id) ?: return PluginResult.fail("plugin is unreadable: $id")
        referenceOf(manifest, id, from)?.let { return PluginResult.fail("$from is still used by $it; change plugin.json first") }
        target.parentFile?.mkdirs()
        val moved = runCatching { Files.move(source.toPath(), target.toPath()) }.isSuccess
        if (!moved) return PluginResult.fail("could not rename $from")
        audit("filerename", id, "$from -> $to")
        return PluginResult.OK
    }

    @Synchronized
    fun delete(id: String): PluginResult {
        val d = dir(id)
        if (!File(d, MANIFEST_FILE).isFile) return PluginResult.fail("no such plugin: $id")
        deleteTree(d)
        if (d.exists()) return PluginResult.fail("could not delete plugin: $id")
        audit("delete", id, "")
        return PluginResult.OK
    }

    /** Enable or disable one plugin. State change only: no history snapshot, but it is audited. */
    @Synchronized
    fun setEnabled(id: String, enabled: Boolean): PluginResult {
        val manifest = manifestOf(id) ?: return PluginResult.fail("no such plugin: $id")
        writeManifest(dir(id), manifest.copy(enabled = enabled))
        audit("enable", id, enabled.toString())
        return PluginResult.OK
    }

    /** Restores history slot [slot] (as listed by [historySlots]) over the live content. */
    @Synchronized
    fun rollback(id: String, slot: Int): PluginResult {
        val d = dir(id)
        if (!File(d, MANIFEST_FILE).isFile) return PluginResult.fail("no such plugin: $id")
        val from = File(File(d, HISTORY_DIR), slot.toString())
        if (!File(from, MANIFEST_FILE).isFile) return PluginResult.fail("no such history slot: $slot")
        snapshot(d)
        writeManifest(d, PluginManifest.from(JSONObject(String(File(from, MANIFEST_FILE).readBytes(), Charsets.UTF_8))))
        replaceFiles(File(d, FILES_DIR), readSnapshotFiles(from))
        audit("rollback", id, "restored slot $slot")
        return PluginResult.OK
    }

    /** History slot numbers with the manifest version each slot holds, newest first. */
    @Synchronized
    fun historySlots(id: String): List<Pair<Int, Int>> {
        val h = File(dir(id), HISTORY_DIR)
        val dirs = h.listFiles { f -> f.isDirectory && !Files.isSymbolicLink(f.toPath()) } ?: return emptyList()
        return dirs.mapNotNull { d ->
            val m = File(d, MANIFEST_FILE)
            if (!m.isFile) return@mapNotNull null
            val version = runCatching {
                JSONObject(String(m.readBytes(), Charsets.UTF_8)).optInt("version", -1)
            }.getOrDefault(-1)
            d.name.toIntOrNull()?.let { it to version }
        }.sortedByDescending { it.first }
    }

    @Synchronized
    fun listFiles(id: String): List<String> {
        val files = File(dir(id), FILES_DIR)
        val out = ArrayList<String>()
        collectFiles(files, "", out)
        return out.sorted()
    }

    @Synchronized
    fun readFile(id: String, path: String): ByteArray? {
        if (!PluginValidation.isSafeRelPath(path)) return null
        val f = File(File(dir(id), FILES_DIR), path)
        if (!f.isFile || Files.isSymbolicLink(f.toPath())) return null
        return runCatching { f.readBytes() }.getOrNull()
    }

    /** Every file a plugin ships, for running, exporting or previewing its scripts. */
    @Synchronized
    fun readAllFiles(id: String): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>()
        for (path in listFiles(id)) readFile(id, path)?.let { out[path] = it }
        return out
    }

    /**
     * Writes one file inside the plugin's `files/` folder: the phone-side editor's save. The
     * manifest is not writable here (it goes through [install], which validates it); manual saves
     * are audited but do not take a history slot, so history stays the install versions.
     */
    @Synchronized
    fun writeFile(id: String, path: String, bytes: ByteArray): PluginResult {
        if (!PluginValidation.isSafeRelPath(path)) return PluginResult.fail("not a safe plugin file path: $path")
        if (bytes.size > PluginLimits.FILE_BYTES_MAX) return PluginResult.fail("file is larger than ${PluginLimits.FILE_BYTES_MAX} bytes")
        val d = dir(id)
        if (!File(d, MANIFEST_FILE).isFile) return PluginResult.fail("no such plugin: $id")
        val target = safeFileTarget(d, path) ?: return PluginResult.fail("not a safe plugin file path: $path")
        if (Files.isSymbolicLink(target.toPath())) return PluginResult.fail("cannot write over a link: $path")
        if (Files.exists(target.toPath()) && !target.isFile) return PluginResult.fail("cannot write over a folder: $path")
        val write = runCatching {
            target.parentFile?.mkdirs()
            atomicWrite(target, bytes)
        }
        if (write.isFailure) return PluginResult.fail("could not write $path: ${write.exceptionOrNull()?.message ?: "I/O error"}")
        audit("file", id, "$path updated")
        return PluginResult.OK
    }

    /** A path inside the plugin's `files/` folder, resolved and checked; null when unsafe. */
    private fun safeFileTarget(d: File, path: String): File? {
        if (!PluginValidation.isSafeRelPath(path)) return null
        val rootPath = File(d, FILES_DIR).toPath().toAbsolutePath().normalize()
        val target = File(File(d, FILES_DIR), path)
        val targetPath = target.toPath().toAbsolutePath().normalize()
        if (targetPath == rootPath || !targetPath.startsWith(rootPath)) return null
        return target
    }

    /**
     * What still points at a file in a saved plugin: a tool's script, the page, or an image on that
     * page. The reason is what a refused delete or rename shows; null when nothing references it.
     */
    private fun referenceOf(manifest: PluginManifest, id: String, path: String): String? {
        for (tool in manifest.contributes.tools) {
            if (tool.run.entry == path) return "tool \"${tool.name}\" (its script)"
        }
        val page = manifest.contributes.ui?.page
        if (page == path) return "the page in plugin.json"
        if (page != null) {
            val bytes = readFile(id, page) ?: return null
            if (path in PluginPage.parse(String(bytes, Charsets.UTF_8), manifest).imageFiles) return "an image on the page"
        }
        return null
    }

    /** Writes one per-plugin setting, checked against the manifest's schema. */
    @Synchronized
    fun writeSetting(id: String, key: String, value: Any?): PluginResult {
        val manifest = manifestOf(id) ?: return PluginResult.fail("no such plugin: $id")
        val field = manifest.contributes.settings.find { it.key == key }
            ?: return PluginResult.fail("no such setting: $key")
        if (!field.accepts(value)) return PluginResult.fail("value does not match type ${field.type}")
        val o = readSettings(id)
        o.put(key, value)
        atomicWrite(File(dir(id), SETTINGS_FILE), o.toString().toByteArray(Charsets.UTF_8))
        audit("setting", id, "$key updated")
        return PluginResult.OK
    }

    @Synchronized
    fun readSettings(id: String): JSONObject {
        val f = File(dir(id), SETTINGS_FILE)
        if (!f.isFile) return JSONObject()
        return runCatching { JSONObject(String(f.readBytes(), Charsets.UTF_8)) }.getOrDefault(JSONObject())
    }

    /** The audit log, newest first. */
    @Synchronized
    fun audit(limit: Int = 200): List<String> {
        val f = File(root, "audit.jsonl")
        if (!f.isFile) return emptyList()
        return f.readLines().asReversed().take(limit)
    }

    /** Records one hook firing in the same audit log as installs, runs and edits. */
    @Synchronized
    fun auditHook(id: String, event: String, result: String) {
        audit("hook", id, "$event: $result".take(500))
    }

    /** Safe mode is the emergency stop: it survives restarts, so a broken plugin cannot keep it off. */
    @Synchronized
    fun safeMode(): Boolean = readState().optBoolean("safeMode", false)

    /** Why safe mode is on, when the app turned it on itself (the only reason today is "crash"). */
    @Synchronized
    fun safeModeReason(): String? = readState().optString("safeModeReason", "").ifBlank { null }

    @Synchronized
    fun setSafeMode(on: Boolean, reason: String? = null): PluginResult {
        val write = runCatching {
            val o = readState()
            o.put("safeMode", on)
            if (on && reason != null) o.put("safeModeReason", reason) else o.remove("safeModeReason")
            atomicWrite(stateFile(), o.toString().toByteArray(Charsets.UTF_8))
        }
        if (write.isFailure) return PluginResult.fail("could not persist safe mode")
        audit("safemode", "", if (on) "on" + (reason?.let { " ($it)" } ?: "") else "off")
        return PluginResult.OK
    }

    /**
     * A marker left behind when the app crashed while plugins were active. The next launch reads it
     * (and deletes it) and turns safe mode on, so a plugin that takes the app down cannot keep it down.
     */
    @Synchronized
    fun markCrashWhileActive() {
        runCatching {
            atomicWrite(File(root, CRASH_FILE), JSONObject().put("at", System.currentTimeMillis()).toString().toByteArray(Charsets.UTF_8))
        }
    }

    /** When the last crash-while-active marker was written, consuming it; null when there is none. */
    @Synchronized
    fun takeCrashMarker(): Long? {
        val f = File(root, CRASH_FILE)
        if (!f.isFile) return null
        val at = runCatching { JSONObject(String(f.readBytes(), Charsets.UTF_8)).optLong("at", 0L) }.getOrDefault(0L)
        f.delete()
        return at
    }

    /** Has the user let this plugin's code run at least once? The first run of an AI-authored plugin always asks. */
    @Synchronized
    fun isApproved(id: String): Boolean = stateFlag("approved", id)

    @Synchronized
    fun setApproved(id: String) {
        putStateFlag("approved", id, true)
        audit("approve", id, "")
    }

    /** "Always allow": the user marked a read-only plugin as harmless, so its runs stop asking. */
    @Synchronized
    fun alwaysAllow(id: String): Boolean = stateFlag("alwaysAllow", id)

    @Synchronized
    fun setAlwaysAllow(id: String, on: Boolean): PluginResult {
        if (on) {
            val manifest = manifestOf(id) ?: return PluginResult.fail("no such plugin: $id")
            val readOnly = manifest.permissions.all { it == PluginPermissions.READ_WORKSPACE } &&
                manifest.contributes.tools.all { it.kind == "READ" }
            if (!readOnly) return PluginResult.fail("only a read-only plugin can be marked always allow")
        }
        putStateFlag("alwaysAllow", id, on)
        audit("alwaysallow", id, on.toString())
        return PluginResult.OK
    }

    private fun stateFile() = File(root, "state.json")

    private fun readState(): JSONObject =
        if (stateFile().isFile) runCatching { JSONObject(String(stateFile().readBytes(), Charsets.UTF_8)) }.getOrDefault(JSONObject())
        else JSONObject()

    private fun stateFlag(map: String, id: String): Boolean =
        readState().optJSONObject(map)?.optBoolean(id, false) ?: false

    private fun putStateFlag(map: String, id: String, on: Boolean) {
        val o = readState()
        val m = o.optJSONObject(map) ?: JSONObject()
        m.put(id, on)
        o.put(map, m)
        atomicWrite(stateFile(), o.toString().toByteArray(Charsets.UTF_8))
    }

    /** The plugin as a zip (`plugin.json` plus `files/…`) for plugin_export and the UI's Export. */
    @Synchronized
    fun exportZip(id: String): ByteArray? {
        val manifest = manifestOf(id) ?: return null
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("plugin.json"))
            z.write(manifest.toJson().toString().toByteArray(Charsets.UTF_8))
            z.closeEntry()
            for ((path, bytes) in readAllFiles(id).toSortedMap()) {
                z.putNextEntry(java.util.zip.ZipEntry("files/$path"))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun audit(action: String, id: String, detail: String) {
        File(root, "audit.jsonl").appendText(
            JSONObject().put("time", System.currentTimeMillis()).put("action", action).put("id", id).put("detail", detail).toString() + "\n"
        )
    }

    private fun revisionOf(d: File): Int {
        val h = File(d, HISTORY_DIR)
        val dirs = h.listFiles { f -> f.isDirectory } ?: return 1
        return (dirs.mapNotNull { it.name.toIntOrNull() }.maxOrNull() ?: 0) + 1
    }

    /** Copies the live content into the next history slot and prunes old slots. */
    private fun snapshot(d: File) {
        val slot = revisionOf(d)
        val to = File(File(d, HISTORY_DIR), slot.toString())
        to.mkdirs()
        writeBytesIfPresent(File(d, MANIFEST_FILE), File(to, MANIFEST_FILE))
        copyTree(File(d, FILES_DIR), File(to, FILES_DIR))
        val slots = (File(d, HISTORY_DIR).listFiles { f -> f.isDirectory } ?: return)
            .mapNotNull { it.name.toIntOrNull() }.sortedDescending()
        for (old in slots.drop(HISTORY_KEPT)) deleteTree(File(File(d, HISTORY_DIR), old.toString()))
    }

    private fun readSnapshotFiles(snapshotDir: File): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>()
        val files = File(snapshotDir, FILES_DIR)
        val names = ArrayList<String>()
        collectFiles(files, "", names)
        for (name in names) {
            val f = File(files, name)
            if (f.isFile && !Files.isSymbolicLink(f.toPath())) out[name] = f.readBytes()
        }
        return out
    }

    private fun replaceFiles(filesDir: File, files: Map<String, ByteArray>) {
        deleteTree(filesDir)
        filesDir.mkdirs()
        for ((path, bytes) in files) {
            val target = File(filesDir, path)
            target.parentFile?.mkdirs()
            atomicWrite(target, bytes)
        }
    }

    private fun writeManifest(d: File, manifest: PluginManifest) {
        atomicWrite(File(d, MANIFEST_FILE), manifest.toJson().toString().toByteArray(Charsets.UTF_8))
    }

    private fun collectFiles(dir: File, prefix: String, out: MutableList<String>) {
        val children = dir.listFiles() ?: return
        for (child in children.sortedBy { it.name }) {
            val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
            when {
                Files.isSymbolicLink(child.toPath()) -> Unit
                child.isDirectory -> collectFiles(child, rel, out)
                child.isFile -> out.add(rel)
            }
        }
    }

    private fun copyTree(from: File, to: File) {
        to.mkdirs()
        val children = from.listFiles() ?: return
        for (child in children) {
            val target = File(to, child.name)
            when {
                Files.isSymbolicLink(child.toPath()) -> Unit
                child.isDirectory -> copyTree(child, target)
                child.isFile -> atomicWrite(target, child.readBytes())
            }
        }
    }

    private fun writeBytesIfPresent(from: File, to: File) {
        if (from.isFile && !Files.isSymbolicLink(from.toPath())) atomicWrite(to, from.readBytes())
    }

    /** Temp file plus rename in the same folder, so a crash leaves either the old or the new bytes. */
    private fun atomicWrite(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Deletes a tree without ever following a symlink: links are removed as links. */
    private fun deleteTree(target: File) {
        if (Files.isSymbolicLink(target.toPath()) || !target.isDirectory) {
            target.delete()
            return
        }
        for (child in target.listFiles().orEmpty()) deleteTree(child)
        target.delete()
    }
}
