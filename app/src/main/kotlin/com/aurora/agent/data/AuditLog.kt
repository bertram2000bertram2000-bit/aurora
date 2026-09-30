package com.aurora.agent.data

import android.content.Context
import com.aurora.agent.model.AuditEntry
import org.json.JSONObject
import java.io.File
import java.io.OutputStream

/** Every tool call made in a workspace, append-only, one JSON object per line. Blocking IO. */
class AuditLog(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "audit").apply { mkdirs() }

    private fun file(workspaceId: String) = File(dir, "$workspaceId.jsonl")

    @Synchronized
    fun append(workspaceId: String, entry: AuditEntry) {
        val o = JSONObject()
            .put("time", entry.time)
            .put("tool", entry.tool)
            .put("args", entry.args.take(4000))
            .put("status", entry.status)
            .put("summary", entry.summary)
        file(workspaceId).appendText(o.toString() + "\n")
    }

    /** Newest first. */
    @Synchronized
    fun read(workspaceId: String, limit: Int = 1000): List<AuditEntry> {
        val f = file(workspaceId)
        if (!f.exists()) return emptyList()
        return f.readLines().asReversed().asSequence().take(limit).mapNotNull { line ->
            runCatching {
                val o = JSONObject(line)
                AuditEntry(
                    time = o.getLong("time"),
                    tool = o.getString("tool"),
                    args = o.optString("args", ""),
                    status = o.optString("status", ""),
                    summary = o.optString("summary", ""),
                )
            }.getOrNull()
        }.toList()
    }

    @Synchronized
    fun clear(workspaceId: String) {
        file(workspaceId).delete()
    }

    @Synchronized
    fun exportTo(workspaceId: String, out: OutputStream) {
        val f = file(workspaceId)
        out.use { stream -> if (f.exists()) f.inputStream().use { it.copyTo(stream) } }
    }
}
