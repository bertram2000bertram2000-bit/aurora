package com.aurora.agent.data

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File

/** Saved before execution, including failed/interrupted commands that might have partially run. */
data class SystemRecoveryRecord(
    val id: String,
    val command: String,
    val cwd: String?,
    val undoCommand: String?,
    val uid: Int,
    val time: Long = System.currentTimeMillis(),
    val state: String = "prepared",
    val exitCode: Int? = null,
    /** For typed settings, refuse to overwrite a later change when restoring. */
    val verifyCommand: String? = null,
    val expectedOutput: String? = null,
)

class SystemRecoveryStore(context: Context) {
    private val root = File(context.applicationContext.filesDir, "system-recovery").apply { mkdirs() }
    private fun file(id: String): AtomicFile {
        require(id.matches(Regex("system-[A-Za-z0-9_-]+"))) { "Invalid recovery id" }
        return AtomicFile(File(root, "$id.json"))
    }
    @Synchronized fun put(r: SystemRecoveryRecord) {
        val json = JSONObject().put("id", r.id).put("command", r.command).put("uid", r.uid)
            .put("time", r.time).put("state", r.state)
        r.cwd?.let { json.put("cwd", it) }
        r.undoCommand?.let { json.put("undo", it) }
        r.exitCode?.let { json.put("exit", it) }
        r.verifyCommand?.let { json.put("verify", it) }
        r.expectedOutput?.let { json.put("expected", it) }
        val atomic = file(r.id)
        val stream = atomic.startWrite()
        try {
            stream.write(json.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (e: Exception) { atomic.failWrite(stream); throw e }
    }
    @Synchronized fun get(id: String): SystemRecoveryRecord? {
        val atomic = file(id)
        if (!atomic.baseFile.exists() && !File(atomic.baseFile.path + ".bak").exists()) return null
        val o = JSONObject(String(atomic.readFully(), Charsets.UTF_8))
        fun str(key: String): String? = if (o.has(key) && !o.isNull(key)) o.getString(key) else null
        return SystemRecoveryRecord(o.getString("id"), o.getString("command"), str("cwd"), str("undo"),
            o.getInt("uid"), o.getLong("time"), o.getString("state"),
            if (o.has("exit")) o.getInt("exit") else null, str("verify"), str("expected"))
    }
    @Synchronized fun list(): List<SystemRecoveryRecord> = root.listFiles().orEmpty()
        .filter { it.name.endsWith(".json") || it.name.endsWith(".json.bak") }
        .map { it.name.removeSuffix(".bak").removeSuffix(".json") }.distinct()
        .mapNotNull { runCatching { get(it) }.getOrNull() }.sortedByDescending { it.time }
    // No silent pruning. Recovery records remain until the user restores them.
}
