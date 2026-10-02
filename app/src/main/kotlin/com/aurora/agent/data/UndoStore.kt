package com.aurora.agent.data

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File

/**
 * What a change replaced, kept in app-private storage so it can be reverted.
 * [backup] holds the previous file bytes for writes to an existing file.
 */
data class UndoRecord(
    val id: String,
    val workspaceId: String,
    val action: String,
    val path: String,
    val existed: Boolean,
    val fromPath: String? = null,
    val trashPath: String? = null,
    val time: Long = System.currentTimeMillis(),
    val afterHash: String? = null,
    val applied: Boolean = true,
)

class UndoStore(context: Context) {
    private val root = File(context.applicationContext.filesDir, "undo").apply { mkdirs() }

    private fun dir(workspaceId: String) = File(root, workspaceId).apply { mkdirs() }

    @Synchronized
    fun put(record: UndoRecord, backup: ByteArray?) {
        val d = dir(record.workspaceId)
        // Persist the backup first; a failed backup must prevent the original mutation.
        backup?.let { atomicWrite(File(d, "${record.id}.bin"), it) }
        val o = JSONObject()
            .put("id", record.id)
            .put("ws", record.workspaceId)
            .put("action", record.action)
            .put("path", record.path)
            .put("existed", record.existed)
            .put("time", record.time)
            .put("applied", record.applied)
        record.fromPath?.let { o.put("from", it) }
        record.trashPath?.let { o.put("trash", it) }
        record.afterHash?.let { o.put("afterHash", it) }
        atomicWrite(File(d, "${record.id}.json"), o.toString().toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    fun get(workspaceId: String, id: String): Pair<UndoRecord, ByteArray?>? {
        val d = dir(workspaceId)
        val meta = File(d, "$id.json")
        if (!meta.exists() && !File(meta.path + ".bak").exists()) return null
        return runCatching {
            val o = JSONObject(String(AtomicFile(meta).readFully(), Charsets.UTF_8))
            val rec = UndoRecord(
                id = o.getString("id"),
                workspaceId = o.getString("ws"),
                action = o.getString("action"),
                path = o.getString("path"),
                existed = o.getBoolean("existed"),
                fromPath = if (o.has("from")) o.getString("from") else null,
                trashPath = if (o.has("trash")) o.getString("trash") else null,
                time = o.optLong("time", meta.lastModified()),
                afterHash = if (o.has("afterHash")) o.getString("afterHash") else null,
                // The record is written (and synced) before the change, as "not applied". Once the change has
                // gone through, an empty "<id>.ok" file says so; that is one cheap create instead of
                // re-reading the backup and rewriting + syncing the record. Losing it in a power cut
                // leaves "not applied", which only makes undo more tolerant (it also accepts the original bytes).
                applied = o.optBoolean("applied", true) || File(d, "$id.ok").exists(),
            )
            val bin = File(d, "$id.bin")
            rec to (if (bin.exists() || File(bin.path + ".bak").exists()) AtomicFile(bin).readFully() else null)
        }.getOrNull()
    }

    @Synchronized
    fun remove(workspaceId: String, id: String) {
        val d = dir(workspaceId)
        AtomicFile(File(d, "$id.json")).delete()
        AtomicFile(File(d, "$id.bin")).delete()
        File(d, "$id.ok").delete()
    }

    @Synchronized
    fun markApplied(workspaceId: String, id: String) {
        val d = dir(workspaceId)
        val meta = File(d, "$id.json")
        if (!meta.exists() && !File(meta.path + ".bak").exists()) error("Undo record is missing; original backup retained if present.")
        File(d, "$id.ok").createNewFile()
    }

    @Synchronized
    fun list(): List<UndoRecord> = root.listFiles().orEmpty().filter { it.isDirectory }.flatMap { d ->
        d.listFiles().orEmpty().filter { it.name.endsWith(".json") || it.name.endsWith(".json.bak") }
            .map { it.name.removeSuffix(".bak").removeSuffix(".json") }.distinct()
            .mapNotNull { get(d.name, it)?.first }
    }.sortedByDescending { it.time }

    private fun atomicWrite(file: File, bytes: ByteArray) {
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try { stream.write(bytes); atomic.finishWrite(stream) }
        catch (e: Exception) { atomic.failWrite(stream); throw e }
    }

    companion object {
        fun hash(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
