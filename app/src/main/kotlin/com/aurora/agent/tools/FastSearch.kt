package com.aurora.agent.tools

import android.os.Environment
import com.aurora.agent.service.Governor
import java.io.File
import java.io.InputStream
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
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

    /** Test hook: pretend each directory entry takes this long to stat, to emulate slow shared storage. */
    @Volatile internal var statDelayNanos = 0L

    private class Kid(val file: File, val dir: Boolean, val size: Long, val modified: Long, val lname: String)

    /**
     * One directory's entries, directories first, then by lower-case name (then by exact name, so the order never depends on what the storage returns); symlinks are dropped (no cycles, nothing
     * outside the granted folder). One stat per entry gives type, size and date together. Sorting by File.isDirectory
     * instead would stat every entry again on each comparison, which is very slow on shared storage.
     */
    private fun listKids(d: File): List<Kid> {
        // Stop interrupts the thread; a walk over a big tree on shared storage must notice, not run to the end.
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val raw = d.listFiles() ?: return emptyList()
        val delay = statDelayNanos
        return raw.mapNotNull { f ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (delay > 0) java.util.concurrent.locks.LockSupport.parkNanos(delay)
            val at = try {
                java.nio.file.Files.readAttributes(f.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            } catch (e: Exception) {
                null
            }
            if (at == null || at.isSymbolicLink) null
            else Kid(f, at.isDirectory, at.size(), at.lastModifiedTime().toMillis(), f.name.lowercase())
        }.sortedWith(compareBy<Kid>({ !it.dir }, { it.lname }, { it.file.name }))
    }

    /** Threads that list directories ahead of the walk. Idle ones cost nothing. */
    private val walkPool: ExecutorService = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors().coerceIn(2, 8)) { r ->
        Thread(r, "aurora-walk").apply { isDaemon = true }
    }

    /**
     * Lists directories on worker threads before the walk needs them. The walk itself still visits everything in
     * the same depth-first order as before, so the result is identical; only the waiting for storage overlaps.
     * Look-ahead is bounded, and whatever was listed but not used is cancelled when the walk ends.
     */
    private class Lister(private val maxAhead: Int, private val priority: Int) {
        private val tasks = ConcurrentHashMap<String, Future<List<Kid>>>()
        private val ahead = AtomicInteger()

        private fun key(d: File) = d.path

        /** Starts listing [d] in the background unless that is already under way or enough listings are waiting. */
        fun prefetch(d: File) {
            if (ahead.get() >= maxAhead || tasks.containsKey(key(d))) return
            ahead.incrementAndGet()
            val fut = try {
                walkPool.submit(Callable {
                    setPriority()
                    val kids = listKids(d)
                    // Keep the pipeline full: start on this directory's own subfolders without waiting for the walk to arrive.
                    for (k in kids) if (k.dir && k.file.name !in WorkspaceFs.SKIP_DIRS) prefetch(k.file)
                    kids
                })
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                ahead.decrementAndGet()
                return
            }
            if (tasks.putIfAbsent(key(d), fut) != null) { fut.cancel(true); ahead.decrementAndGet() }
        }

        /** A pool thread keeps the priority it was last given, so every listing sets its own. */
        private fun setPriority() {
            runCatching { android.os.Process.setThreadPriority(priority) }
        }

        /** The entries of [d]: from a listing already made, or made now. */
        fun take(d: File): List<Kid> {
            val fut = tasks.remove(key(d)) ?: return listKids(d)
            ahead.decrementAndGet()
            return try {
                fut.get()
            } catch (e: ExecutionException) {
                val c = e.cause
                if (c is InterruptedException) throw c
                emptyList()
            } catch (e: java.util.concurrent.CancellationException) {
                listKids(d)
            }
        }

        fun close() {
            tasks.values.forEach { it.cancel(true) }
            tasks.clear()
        }
    }

    /**
     * All files under [dir] in a stable order, skipping build and VCS folders. Directory listings are fetched in
     * parallel (see [Lister]) according to the [Governor]'s plan; the order and the contents never depend on it.
     */
    fun walk(dir: File, limit: Int): List<FoundFile> {
        val plan = Governor.current()
        val lister = if (plan.jobs >= 2) Lister(maxAhead = plan.jobs * 24, priority = plan.threadPriority) else null
        val out = ArrayList<FoundFile>()
        fun go(d: File, prefix: String) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val kids = lister?.take(d) ?: listKids(d)
            if (lister != null) for (k in kids) if (k.dir && k.file.name !in WorkspaceFs.SKIP_DIRS) lister.prefetch(k.file)
            for (k in kids) {
                if (out.size >= limit) return
                val c = k.file
                if (k.dir) {
                    if (c.name !in WorkspaceFs.SKIP_DIRS) go(c, prefix + c.name + "/")
                } else {
                    out += FoundFile(prefix + c.name, k.size, k.modified, "file:" + c.absolutePath) { c.inputStream() }
                }
            }
        }
        try {
            go(dir, "")
        } finally {
            lister?.close()
        }
        return out
    }
}

/**
 * Recently searched file contents, kept in memory so repeated searches (the agent usually searches
 * the same project several times) don't read storage again. Entries are only reused when size and
 * modification date still match. Bounded to about [BUDGET_CHARS] characters.
 */
object SearchCache {
    private const val BUDGET_CHARS = 4_000_000L
    private const val MAX_ENTRIES = 2048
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
        while ((chars > BUDGET_CHARS || map.size > MAX_ENTRIES) && iter.hasNext()) {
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
    // The pool is as big as the phone can use; how many of its threads one search keeps busy, and at what
    // priority, comes from the Governor's plan for that search (see GovernorPolicy): all cores when nobody is
    // using the phone, fewer and lower when it is hot, low on battery or its screen is in use.
    private val maxWorkers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
    private val pool = Executors.newFixedThreadPool(maxWorkers) { r ->
        Thread(r, "aurora-search").apply { isDaemon = true }
    }

    /** Files that are never text: not even opened by a normal search. (The binary search still reads them.) */
    private val BINARY_EXT = hashSetOf(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "heic", "mp3", "mp4", "m4a", "mkv", "avi", "mov", "wav", "ogg", "flac", "webm",
        "zip", "gz", "tgz", "bz2", "xz", "7z", "rar", "jar", "apk", "aab", "dex", "so", "a", "o", "class", "pdf",
        "ttf", "otf", "woff", "woff2", "sqlite", "pyc", "exe", "dll", "obb",
    )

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
        val (lines, consumed) = bounded(files, maxHits) { f ->
            val text = textOf(f, maxBytes)
            if (text == null) emptyList() else matchLines(text, needle, regex, prefix + f.path, maxHits)
        }
        return Result(nameHits, lines, consumed, consumed < files.size || lines.size >= maxHits)
    }

    /** At most two tasks per worker are outstanding per search, regardless of tree size.
     * Consume in file order: later fast files cannot steal the match budget from earlier slow ones. */
    private fun bounded(files: List<FoundFile>, maxHits: Int, scan: (FoundFile) -> List<String>): Pair<List<String>, Int> {
        val pending = ArrayDeque<Future<List<String>>>()
        val lines = ArrayList<String>()
        val plan = Governor.current()
        val width = plan.jobs.coerceIn(1, maxWorkers)
        val priority = plan.threadPriority
        var submitted = 0
        var consumed = 0
        fun fill() {
            while (submitted < files.size && pending.size < width * 2) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val file = files[submitted++]
                pending.addLast(pool.submit(Callable {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    // A pool thread keeps the priority it was last given, so every task sets the plan's.
                    runCatching { android.os.Process.setThreadPriority(priority) }
                    scan(file)
                }))
            }
        }
        try {
            fill()
            while (pending.isNotEmpty() && lines.size < maxHits) {
                // Leave the awaited task in the deque until complete, so Stop cancels it too.
                val hits = pending.first.get()
                pending.removeFirst()
                consumed++
                lines += hits.take(maxHits - lines.size)
                if (lines.size < maxHits) fill()
            }
        } finally {
            pending.forEach { it.cancel(true) }
        }
        return lines to consumed
    }

    /**
     * Searches INSIDE binary files too (programs, .so libraries, databases, images): streams each file in
     * small pieces, so even a large file needs little memory and nothing is cached. A plain query is matched
     * as text and as UTF-16 text; a regex is matched against the bytes read as Latin-1. Hits are reported as
     * "path @0xOFFSET: printable text around the hit".
     */
    fun runBinary(files: List<FoundFile>, query: String, regex: Regex?, maxBytes: Long, maxHits: Int, prefix: String): Result {
        val needle = query.lowercase()
        val candidates = files.filter { it.size in 1..maxBytes }
        val (lines, consumed) = bounded(candidates, maxHits) { f ->
            try { scanBinary(f.open, needle, regex, prefix + f.path, maxHits) }
            catch (e: InterruptedException) { throw e }
            catch (e: java.io.IOException) { emptyList() }
        }
        return Result(emptyList(), lines, consumed, consumed < candidates.size || lines.size >= maxHits)
    }

    internal fun scanBinary(open: () -> InputStream, needle: String, regex: Regex?, path: String, maxHits: Int): List<String> {
        val out = ArrayList<String>()
        val wide = if (regex == null) buildString { needle.forEach { append(it).append('\u0000') } } else null
        val tailKeep = maxOf(256, needle.length * 2 + 2)
        val buf = ByteArray(256 * 1024)
        var tail = ""
        var offset = 0L // file offset of the first byte of the next chunk
        open().use { input ->
            while (out.size < maxHits) {
                val n = input.read(buf)
                if (n <= 0) break
                val window = tail + String(buf, 0, n, Charsets.ISO_8859_1)
                val base = offset - tail.length
                val tailLen = tail.length
                val starts = ArrayList<Int>()
                if (regex != null) {
                    for (m in regex.findAll(window)) {
                        if (m.range.last + 1 > tailLen) starts += m.range.first
                        if (starts.size >= maxHits) break
                    }
                } else {
                    val lower = window.lowercase()
                    for (pat in listOf(needle, wide!!)) {
                        var i = lower.indexOf(pat)
                        while (i >= 0 && starts.size < maxHits * 2) {
                            if (i + pat.length > tailLen) starts += i
                            i = lower.indexOf(pat, i + 1)
                        }
                    }
                    starts.sort()
                }
                var lastEnd = -1
                for (s in starts) {
                    if (s < lastEnd) continue
                    var a = s
                    while (a > 0 && s - a < 60 && isShown(window[a - 1])) a--
                    var b = s
                    while (b < window.length && b - s < 110 && isShown(window[b])) b++
                    lastEnd = b
                    out += "$path @0x${java.lang.Long.toHexString(base + s)}: " + window.substring(a, b).replace("\u0000", "").trim()
                    if (out.size >= maxHits) break
                }
                offset += n
                tail = window.takeLast(tailKeep)
            }
        }
        return out
    }

    private fun isShown(c: Char): Boolean = c in ' '..'~' || c == '\u0000'

    private fun textOf(f: FoundFile, maxBytes: Long): String? {
        SearchCache.get(f)?.let { return it.second }
        if (f.size > maxBytes) return null
        if (f.path.substringAfterLast('.', "").lowercase() in BINARY_EXT) {
            SearchCache.put(f, null)
            return null
        }
        // Look at the first 8 KB before reading the rest, so a binary file costs one small read, not a whole one.
        val bytes: ByteArray? = try {
            f.open().use { input ->
                val head = ByteArray(minOf(8000L, maxBytes + 1).toInt())
                var got = 0
                while (got < head.size) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val r = input.read(head, got, head.size - got)
                    if (r < 0) break
                    got += r
                }
                if ((0 until got).any { head[it] == 0.toByte() }) null
                else {
                    val out = java.io.ByteArrayOutputStream(got)
                    out.write(head, 0, got)
                    val chunk = ByteArray(16 * 1024)
                    while (out.size() <= maxBytes) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        val n = input.read(chunk, 0, minOf(chunk.size.toLong(), maxBytes + 1 - out.size()).toInt())
                        if (n < 0) break
                        out.write(chunk, 0, n)
                    }
                    // A growing file must not defeat the stat-based size cap or poison the cache.
                    if (out.size() > maxBytes) return null
                    out.toByteArray()
                }
            }
        } catch (e: InterruptedException) { throw e }
          catch (e: java.io.IOException) { return null }
        val text = bytes?.toString(Charsets.UTF_8)?.replace("\r\n", "\n")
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
