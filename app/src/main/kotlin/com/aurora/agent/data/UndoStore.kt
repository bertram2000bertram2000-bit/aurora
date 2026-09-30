package com.aurora.agent.data

import android.content.Context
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
)

class UndoStore(context: Context) {
    private val root = File(context.applicationContext.filesDir, "undo").apply { mkdirs() }

    private fun dir(workspaceId: String) = File(root, workspaceId).apply { mkdirs() }

    @Synchronized
    fun put(record: UndoRecord, backup: ByteArray?) {
        val d = dir(record.workspaceId)
        backup?.let { File(d, "${record.id}.bin").writeBytes(it) }
        val o = JSONObject()
            .put("id", record.id)
            .put("ws", record.workspaceId)
            .put("action", record.action)
            .put("path", record.path)
            .put("existed", record.existed)
        record.fromPath?.let { o.put("from", it) }
        record.trashPath?.let { o.put("trash", it) }
        File(d, "${record.id}.json").writeText(o.toString())
        prune(d)
    }

    @Synchronized
    fun get(workspaceId: String, id: String): Pair<UndoRecord, ByteArray?>? {
        val d = dir(workspaceId)
        val meta = File(d, "$id.json")
        if (!meta.exists()) return null
        return runCatching {
            val o = JSONObject(meta.readText())
            val rec = UndoRecord(
                id = o.getString("id"),
                workspaceId = o.getString("ws"),
                action = o.getString("action"),
                path = o.getString("path"),
                existed = o.getBoolean("existed"),
                fromPath = if (o.has("from")) o.getString("from") else null,
                trashPath = if (o.has("trash")) o.getString("trash") else null,
            )
            val bin = File(d, "$id.bin")
            rec to (if (bin.exists()) bin.readBytes() else null)
        }.getOrNull()
    }

    @Synchronized
    fun remove(workspaceId: String, id: String) {
        val d = dir(workspaceId)
        File(d, "$id.json").delete()
        File(d, "$id.bin").delete()
    }

    /** Keeps the newest 300 records per workspace. */
    private fun prune(d: File) {
        val metas = d.listFiles()?.filter { f -> f.name.endsWith(".json") }?.sortedByDescending { it.lastModified() } ?: return
        metas.drop(300).forEach { m ->
            m.delete()
            File(d, m.name.removeSuffix(".json") + ".bin").delete()
        }
    }
}
