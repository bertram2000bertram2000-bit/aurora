package com.aurora.agent.data

import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** What an artifact is and how many versions it has. */
data class ArtifactMeta(
    val id: String,
    val title: String,
    /** "html", "svg" or "markdown". */
    val type: String,
    val versions: Int,
    val updatedAt: Long,
)

/**
 * Artifacts the agent made, per chat: every version is kept, so older cards still show what they
 * showed when they were made. Stored under files/artifacts/<chatId>/<artifactId>/.
 */
class ArtifactStore(filesDir: File) {
    private val root = File(filesDir, "artifacts")

    private fun dir(chatId: String, id: String) = File(File(root, safe(chatId)), safe(id))

    private fun safe(s: String) = s.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(80)

    @Synchronized
    fun create(chatId: String, title: String, type: String, content: String, wantedId: String?): ArtifactMeta {
        val chatDir = File(root, safe(chatId)).apply { mkdirs() }
        val base = slug(wantedId?.takeIf { it.isNotBlank() } ?: title)
        var id = base
        var n = 2
        while (File(chatDir, id).exists()) id = "$base-${n++}"
        val d = File(chatDir, id).apply { mkdirs() }
        File(d, "v1").writeText(content)
        val meta = ArtifactMeta(id, title.ifBlank { id }, type, 1, System.currentTimeMillis())
        writeMeta(d, meta)
        return meta
    }

    @Synchronized
    fun addVersion(chatId: String, id: String, content: String, title: String? = null): ArtifactMeta? {
        val d = dir(chatId, id)
        val old = readMeta(d) ?: return null
        val meta = old.copy(versions = old.versions + 1, updatedAt = System.currentTimeMillis(), title = title?.takeIf { it.isNotBlank() } ?: old.title)
        File(d, "v${meta.versions}").writeText(content)
        writeMeta(d, meta)
        return meta
    }

    fun meta(chatId: String, id: String): ArtifactMeta? = readMeta(dir(chatId, id))

    /** Content of [version], or of the newest version when null. */
    fun read(chatId: String, id: String, version: Int? = null): String? {
        val d = dir(chatId, id)
        val v = version ?: readMeta(d)?.versions ?: return null
        return File(d, "v$v").takeIf { it.exists() }?.readText()
    }

    fun list(chatId: String): List<ArtifactMeta> =
        File(root, safe(chatId)).listFiles()?.mapNotNull { readMeta(it) }?.sortedBy { it.updatedAt }.orEmpty()

    private fun writeMeta(d: File, m: ArtifactMeta) {
        File(d, "meta.json").writeText(
            JSONObject().put("id", m.id).put("title", m.title).put("type", m.type).put("versions", m.versions).put("updated", m.updatedAt).toString(),
        )
    }

    private fun readMeta(d: File): ArtifactMeta? = runCatching {
        val o = JSONObject(File(d, "meta.json").readText())
        ArtifactMeta(o.getString("id"), o.optString("title", d.name), o.optString("type", "html"), o.optInt("versions", 1), o.optLong("updated", 0L))
    }.getOrNull()

    companion object {
        fun slug(s: String): String =
            s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifBlank { "artifact" }

        /** "id@3" -> ("id", 3). */
        fun parseRef(ref: String): Pair<String, Int>? {
            val id = ref.substringBefore('@')
            val v = ref.substringAfter('@', "").toIntOrNull() ?: return null
            return if (id.isBlank()) null else id to v
        }
    }
}

/**
 * JavaScript errors from artifact previews, so the agent can see what broke when the user asks it
 * to fix something. Keyed by "chatId/artifactId"; only the latest few are kept.
 */
object ArtifactConsole {
    private val errors = ConcurrentHashMap<String, ArrayDeque<String>>()

    /** Bumped on every new error so cards can show them as they happen. */
    val changes = kotlinx.coroutines.flow.MutableStateFlow(0)

    fun report(chatId: String, artifactId: String, message: String) {
        val q = errors.getOrPut("$chatId/$artifactId") { ArrayDeque() }
        synchronized(q) {
            if (q.lastOrNull() == message) return
            q.addLast(message.take(500))
            while (q.size > 15) q.removeFirst()
        }
        changes.value = changes.value + 1
    }

    fun take(chatId: String, artifactId: String): List<String> {
        val q = errors["$chatId/$artifactId"] ?: return emptyList()
        return synchronized(q) { q.toList() }
    }

    fun clear(chatId: String, artifactId: String) {
        errors.remove("$chatId/$artifactId")
        changes.value = changes.value + 1
    }
}
