package com.aurora.agent.tools

import android.os.Environment
import java.io.File
import java.io.InputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

/** A file found while walking a workspace, however it's reached. */
class FoundFile(
    /** Path relative to where the walk started, with '/' separators. */
    val path: String,
    val size: Long,
    val modified: Long,
    /** Stable identity for the cache: same key + size + date means same content. */
    val key: String,
    val open: () -> InputStream,
)

/**
 * Direct file access: with Android's "All files access" granted, workspace folders on internal
 * storage are read with plain java.io, which is many times faster than the Storage Access
 * Framework (one IPC round trip per file). Paths are still confined to the workspace folder.
 */
object DirectFiles {
    /** True when the user granted All files access to Aurora. */
    fun granted(): Boolean = runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)

    /** The workspace's folder for direct reads, or null when that isn't possible. */
    fun root(realPath: String?): File? {
        if (realPath == null || !granted()) return null
        val f = File(realPath)
        return f.takeIf { it.isDirectory && it.canRead() }
    }

    /** [segs] under [root], refusing anything a symlink would lead outside of. */
    fun resolve(root: File, segs: List<String>): File? {
        val f = segs.fold(root) { acc, s -> File(acc, s) }
        val rootPath = root.canonicalPath
        val p = f.canonicalPath
        return f.takeIf { p == rootPath || p.startsWith("$rootPath/") }
    }

    /** All files under [dir] in a stable order, skipping build and VCS folders. */
    fun walk(dir: File, limit: Int): List<FoundFile> {
        val out = ArrayList<FoundFile>()
        fun go(d: File, prefix: String) {
            val kids = d.listFiles() ?: return
            kids.sortWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
            for (c in kids) {
                if (out.size >= limit) return
                if (c.isDirectory) {
                    if (c.name !in WorkspaceFs.SKIP_DIRS) go(c, prefix + c.name + "/")
                } else {
                    val f = c
                    out += FoundFile(prefix + c.name, c.length(), c.lastModified(), "file:" + c.absolutePath) { f.inputStream() }
                }
            }
        }
        go(dir, "")
        return out
    }
}

/**
 * Recently searched file contents, kept in memory so repeated searches (the agent usually searches
 * the same project several times) don't read storage again. Entries are only reused when size and
 * modification date still match. Bounded to about [BUDGET_CHARS] characters.
 */
object SearchCache {
    private const val BUDGET_CHARS = 48_000_000L
    private class Item(val size: Long, val modified: Long, val text: String?)

    private val map = LinkedHashMap<String, Item>(256, 0.75f, true)
    private var chars = 0L

    /** Cached text (null text = known binary), or null when not cached or stale. */
    @Synchronized
    fun get(f: FoundFile): Pair<Boolean, String?>? {
        val it = map[f.key] ?: return null
        if (it.size != f.size || it.modified != f.modified) return null
        return true to it.text
    }

    @Synchronized
    fun put(f: FoundFile, text: String?) {
        map.remove(f.key)?.let { chars -= it.text?.length ?: 0 }
        map[f.key] = Item(f.size, f.modified, text)
        chars += text?.length ?: 0
        val iter = map.entries.iterator()
        while (chars > BUDGET_CHARS && iter.hasNext()) {
            val e = iter.next()
            chars -= e.value.text?.length ?: 0
            iter.remove()
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
        chars = 0
    }
}

/** Searches file contents on several threads at once, using the cache, in a stable output order. */
object ParallelSearch {
    private val pool = Executors.newFixedThreadPool(6) { r -> Thread(r, "aurora-search").apply { isDaemon = true } }

    class Result(val nameHits: List<String>, val lineHits: List<String>, val scanned: Int, val stoppedEarly: Boolean)

    /**
     * Finds [query] (plain text, case-insensitive) or [regex] in [files]. Each file is read once
     * (or taken from the cache), matched as a whole, and its hits mapped to line numbers.
     */
    fun run(files: List<FoundFile>, query: String, regex: Regex?, maxBytes: Long, maxHits: Int, prefix: String): Result {
        val needle = query.lowercase()
        val nameHits = files.filter { f ->
            val name = f.path.substringAfterLast('/')
            regex?.containsMatchIn(name) ?: name.lowercase().contains(needle)
        }.map { prefix + it.path }
        val found = AtomicInteger(0)
        val tasks: List<Future<List<String>>> = files.map { f ->
            pool.submit(
                Callable {
                    if (found.get() >= maxHits || Thread.currentThread().isInterrupted) return@Callable emptyList<String>()
                    val text = textOf(f, maxBytes) ?: return@Callable emptyList<String>()
                    val hits = matchLines(text, needle, regex, prefix + f.path, maxHits)
                    found.addAndGet(hits.size)
                    hits
                },
            )
        }
        val lines = ArrayList<String>()
        var stopped = false
        try {
            for (t in tasks) {
                if (lines.size >= maxHits) {
                    stopped = true
                    break
                }
                val hits = t.get()
                val room = maxHits - lines.size
                lines += if (hits.size > room) hits.take(room) else hits
            }
        } finally {
            tasks.forEach { it.cancel(true) }
        }
        return Result(nameHits, lines, files.size, stopped || lines.size >= maxHits)
    }

    private fun textOf(f: FoundFile, maxBytes: Long): String? {
        SearchCache.get(f)?.let { return it.second }
        if (f.size > maxBytes) return null
        val bytes = runCatching { f.open().use { it.readBytes() } }.getOrNull() ?: return null
        val n = minOf(bytes.size, 8000)
        var binary = false
        for (i in 0 until n) {
            if (bytes[i] == 0.toByte()) {
                binary = true
                break
            }
        }
        val text = if (binary) null else bytes.toString(Charsets.UTF_8).replace("\r\n", "\n")
        SearchCache.put(f, text)
        return text
    }

    /** All matches in [text], as "path:line: text" lines (one per matching line). */
    internal fun matchLines(text: String, needle: String, regex: Regex?, path: String, maxHits: Int): List<String> {
        val offsets = ArrayList<Int>()
        if (regex != null) {
            for (m in regex.findAll(text)) {
                offsets += m.range.first
                if (offsets.size >= maxHits * 4) break
            }
        } else {
            if (needle.isEmpty()) return emptyList()
            val hay = text.lowercase()
            var i = hay.indexOf(needle)
            while (i >= 0 && offsets.size < maxHits * 4) {
                offsets += i
                i = hay.indexOf(needle, i + needle.length)
            }
        }
        if (offsets.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        var lastLine = -1
        var lineNo = 1
        var lineStart = 0
        var cursor = 0
        for (off in offsets) {
            // Advance line counting from the previous position to this hit.
            while (cursor < off) {
                if (text[cursor] == '\n') {
                    lineNo++
                    lineStart = cursor + 1
                }
                cursor++
            }
            if (lineNo == lastLine) continue
            lastLine = lineNo
            val end = text.indexOf('\n', off).let { if (it < 0) text.length else it }
            out += "$path:$lineNo: " + text.substring(lineStart, end).trim().take(200)
            if (out.size >= maxHits) break
        }
        return out
    }
}
