package com.aurora.agent.tools

import com.aurora.agent.service.Governor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.locks.LockSupport

/**
 * Plain file access to a workspace folder, for when Android's "All files access" is granted.
 *
 * The Storage Access Framework costs a binder round trip and a whole-folder query for every path
 * step; here a read is one stat per new folder level plus open/read/close, and a write is the same
 * plus one open. Everything is still confined to the workspace folder, and stricter than a plain
 * java.io path would be:
 *  - the model's path arrives as a list of names (already free of "." and ".."), and every folder
 *    on the way down is checked with lstat, so a symbolic link is never followed;
 *  - files are opened with NOFOLLOW_LINKS, and new files with CREATE_NEW, so a link planted
 *    between the check and the open can't redirect a read or write;
 *  - moves and deletes act on the entry itself and never reach through a link.
 *
 * Nothing in here knows about Android, so it is tested on a computer, including against emulated
 * slow storage ([statDelayNanos]). Blocking IO; callers run it on Dispatchers.IO.
 */
class DirectStore(val root: File) {
    enum class Kind { FILE, DIR, OTHER }

    class Entry(val name: String, val kind: Kind, val size: Long, val modified: Long) {
        val isDir: Boolean get() = kind == Kind.DIR
    }

    private val rootPath: Path = root.toPath()

    /** Folders already confirmed to be real folders (relative path, "" is the root), so a path step is checked once. */
    private val verified: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { add("") }

    // ---------------------------------------------------------------- paths

    private fun checkName(s: String) {
        if (s.isEmpty() || s == "." || s == ".." || s.indexOf('/') >= 0 || s.indexOf('\u0000') >= 0) {
            throw ToolError("\"$s\" isn't a valid file name.")
        }
        // 63 chars is at most 252 bytes in UTF-8; only longer names need counting.
        if (s.length > 63 && s.toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES) {
            throw ToolError("\"${s.take(40)}…\" is too long for a file name (limit $MAX_NAME_BYTES bytes).")
        }
    }

    private fun pathOf(segs: List<String>): Path {
        var p = rootPath
        for (s in segs) {
            checkName(s)
            p = try {
                p.resolve(s)
            } catch (e: InvalidPathException) {
                throw ToolError("\"$s\" isn't a valid file name.")
            }
        }
        return p
    }

    private fun rel(segs: List<String>): String = segs.joinToString("/")

    private fun linkError(name: String) =
        ToolError("\"$name\" is a symbolic link. Aurora doesn't follow links, so a workspace can't be escaped through one.")

    private fun failure(action: String, name: String, e: IOException): ToolError {
        val reason = (e as? FileSystemException)?.reason ?: e.message ?: e.javaClass.simpleName
        return when {
            e is AccessDeniedException ->
                ToolError("Permission denied while trying to $action \"$name\". Check that Aurora still has All files access.")
            reason.contains("No space left", ignoreCase = true) ->
                ToolError("The storage is full: couldn't $action \"$name\". Free some space and try again.")
            reason.contains("Read-only", ignoreCase = true) ->
                ToolError("The storage is read-only: couldn't $action \"$name\".")
            reason.contains("name too long", ignoreCase = true) ->
                ToolError("\"${name.take(40)}\" is too long for a file name.")
            else -> ToolError("Couldn't $action \"$name\": $reason")
        }
    }

    // ---------------------------------------------------------------- stat

    /** What is at [p] without following a link; null when nothing is there (or a parent isn't a folder). */
    private fun lstat(p: Path): BasicFileAttributes? = try {
        Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (e: NoSuchFileException) {
        null
    } catch (e: FileSystemException) {
        if (e.reason?.contains("Not a directory", ignoreCase = true) == true) null
        else throw failure("look at", p.fileName?.toString() ?: ".", e)
    } catch (e: IOException) {
        throw failure("look at", p.fileName?.toString() ?: ".", e)
    }

    private fun entry(name: String, at: BasicFileAttributes) = Entry(
        name,
        when {
            at.isDirectory -> Kind.DIR
            at.isRegularFile -> Kind.FILE
            else -> Kind.OTHER
        },
        if (at.isDirectory) 0L else at.size(),
        at.lastModifiedTime().toMillis(),
    )

    private class Missing(val seg: String, val isFile: Boolean)

    /**
     * Makes sure every folder in [segs] exists and is a real folder, creating missing ones when [create].
     * Returns null when all is well, or what stopped it. Throws for a link, which is never followed.
     */
    private fun ensureDirs(segs: List<String>, create: Boolean): Missing? {
        var key = ""
        var p = rootPath
        for (s in segs) {
            checkName(s)
            key = if (key.isEmpty()) s else "$key/$s"
            p = try {
                p.resolve(s)
            } catch (e: InvalidPathException) {
                throw ToolError("\"$s\" isn't a valid file name.")
            }
            if (key in verified) continue
            val at = lstat(p)
            when {
                at == null -> {
                    if (!create) return Missing(s, false)
                    makeDir(p, s)
                }
                at.isSymbolicLink -> throw linkError(s)
                !at.isDirectory -> return Missing(s, true)
            }
            verified += key
        }
        return null
    }

    private fun makeDir(p: Path, name: String) {
        try {
            Files.createDirectory(p)
        } catch (e: FileAlreadyExistsException) {
            // Something made it a moment ago; fine as long as it is a real folder.
            val at = lstat(p)
            if (at == null || at.isSymbolicLink || !at.isDirectory) throw ToolError("Couldn't create the folder \"$name\": something else is there.")
        } catch (e: IOException) {
            throw failure("create the folder", name, e)
        }
    }

    private fun forget(segs: List<String>) {
        val k = rel(segs)
        if (k.isEmpty()) return
        verified.removeIf { it == k || it.startsWith("$k/") }
    }

    /** What is at [segs]: null when it doesn't exist; throws when it is a link. The root is a folder. */
    fun stat(segs: List<String>): Entry? {
        if (segs.isEmpty()) return Entry("", Kind.DIR, 0L, 0L)
        if (ensureDirs(segs.dropLast(1), false) != null) return null
        val name = segs.last()
        checkName(name)
        val at = lstat(pathOf(segs)) ?: return null
        if (at.isSymbolicLink) throw linkError(name)
        val e = entry(name, at)
        if (e.isDir) verified += rel(segs)
        return e
    }

    /** Throws the same plain-language errors the picker-based path always did when a parent is missing or is a file. */
    fun ensureParent(segs: List<String>, create: Boolean) {
        if (segs.isEmpty()) throw ToolError("That's the workspace root, not a file.")
        val miss = ensureDirs(segs.dropLast(1), create) ?: return
        throw ToolError(if (miss.isFile) "\"${miss.seg}\" is a file, not a folder." else "Folder \"${miss.seg}\" doesn't exist.")
    }

    // ---------------------------------------------------------------- listing

    /**
     * The entries of a folder (links left out). One stat per entry gives type, size and date; folders
     * with many entries are stat'ed by several threads at once, since on shared storage each stat is a
     * round trip to the storage daemon and they overlap well.
     */
    fun list(segs: List<String>): List<Entry> {
        if (ensureDirs(segs, false) != null) throw ToolError("\"${rel(segs)}\" doesn't exist.")
        val dir = pathOf(segs)
        val names = ArrayList<String>()
        try {
            Files.newDirectoryStream(dir).use { ds -> for (p in ds) names += p.fileName.toString() }
        } catch (e: DirectoryIteratorException) {
            throw failure("list", segs.lastOrNull() ?: ".", e.cause ?: IOException("unreadable"))
        } catch (e: IOException) {
            throw failure("list", segs.lastOrNull() ?: ".", e)
        }
        val n = names.size
        val out = arrayOfNulls<Entry>(n)
        fun statRange(from: Int, to: Int) {
            val delay = statDelayNanos
            for (i in from until to) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                if (delay > 0) LockSupport.parkNanos(delay)
                val at = try {
                    lstat(dir.resolve(names[i]))
                } catch (e: ToolError) {
                    null // one unreadable entry shouldn't hide the rest
                }
                if (at != null && !at.isSymbolicLink) out[i] = entry(names[i], at)
            }
        }
        val workers = if (n < PARALLEL_MIN) 1 else minOf(Governor.current().jobs, MAX_STAT_THREADS, (n + CHUNK - 1) / CHUNK)
        if (workers <= 1) {
            statRange(0, n)
        } else {
            val step = (n + workers - 1) / workers
            val futures = ArrayList<Future<*>>()
            try {
                var from = 0
                while (from < n) {
                    val a = from
                    val b = minOf(n, from + step)
                    futures += pool.submit(Callable { statRange(a, b) })
                    from = b
                }
                for (f in futures) {
                    try {
                        f.get()
                    } catch (e: ExecutionException) {
                        throw (e.cause ?: e)
                    }
                }
            } finally {
                futures.forEach { it.cancel(true) }
            }
        }
        val result = ArrayList<Entry>(n)
        for (e in out) if (e != null) result += e
        return result
    }

    // ---------------------------------------------------------------- reading

    /**
     * The file's bytes, at most [limit]. With no limit the whole file is read, including anything
     * appended since it was sized, so an edit never rewrites a file with its tail cut off.
     * [known] says the caller just saw a regular file here, which saves one stat.
     */
    fun read(segs: List<String>, limit: Int = Int.MAX_VALUE, known: Boolean = false): ByteArray {
        if (segs.isEmpty()) throw ToolError("That's the workspace root, not a file.")
        if (ensureDirs(segs.dropLast(1), false) != null) throw ToolError("\"${rel(segs)}\" doesn't exist.")
        val name = segs.last()
        val p = pathOf(segs)
        if (!known) requireRegular(p, name)
        try {
            Files.newByteChannel(p, READ).use { ch -> return readAll(ch, limit, name) }
        } catch (e: ToolError) {
            throw e
        } catch (e: IOException) {
            if (isLoop(e)) throw linkError(name)
            throw failure("read", name, e)
        }
    }

    /** A stream over the file's content (links refused). */
    fun openRead(segs: List<String>): InputStream {
        if (segs.isEmpty()) throw ToolError("That's the workspace root, not a file.")
        if (ensureDirs(segs.dropLast(1), false) != null) throw ToolError("\"${rel(segs)}\" doesn't exist.")
        val name = segs.last()
        val p = pathOf(segs)
        requireRegular(p, name)
        return try {
            Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS)
        } catch (e: IOException) {
            if (isLoop(e)) throw linkError(name)
            throw failure("read", name, e)
        }
    }

    private fun requireRegular(p: Path, name: String) {
        val at = lstat(p) ?: throw ToolError("\"$name\" doesn't exist.")
        when {
            at.isSymbolicLink -> throw linkError(name)
            at.isDirectory -> throw ToolError("\"$name\" is a folder.")
            !at.isRegularFile -> throw ToolError("\"$name\" isn't a regular file (it's a device, pipe or socket).")
        }
    }

    private fun isLoop(e: IOException) =
        (e as? FileSystemException)?.reason?.contains("Too many levels of symbolic links", ignoreCase = true) == true

    /**
     * Reads up to [limit] bytes (no limit: the whole file, up to [MAX_WHOLE_FILE]). The size is only a hint for
     * the first buffer: anything the file gained since it was sized is read too, and a file that reports size 0
     * but has content (procfs, some FUSE files) is read as far as it goes.
     */
    private fun readAll(ch: SeekableByteChannel, limit: Int, name: String): ByteArray {
        val size = ch.size()
        val unlimited = limit == Int.MAX_VALUE
        val cap = if (unlimited) MAX_WHOLE_FILE else limit.toLong()
        if (unlimited && size > cap) throw ToolError("\"$name\" is too large to load whole (${size / 1_000_000} MB).")
        val first = minOf(size, cap).toInt()
        val head = ByteArray(first)
        var n = 0
        while (n < first) {
            val r = ch.read(ByteBuffer.wrap(head, n, first - n))
            if (r < 0) break
            n += r
        }
        if (n < first) return head.copyOf(n) // shrank since it was sized
        if (first.toLong() >= cap) return head
        val extra = ByteArrayOutputStream(0)
        val probe = ByteBuffer.allocate(8192)
        var total = first.toLong()
        while (total < cap) {
            probe.clear()
            probe.limit(minOf(probe.capacity().toLong(), cap - total).toInt())
            val r = ch.read(probe)
            if (r <= 0) break
            extra.write(probe.array(), 0, r)
            total += r
        }
        if (unlimited && total >= cap) throw ToolError("\"$name\" is too large to load whole.")
        return if (extra.size() == 0) head else head + extra.toByteArray()
    }

    // ---------------------------------------------------------------- writing

    /**
     * Creates or replaces the file at [segs] with [bytes], making missing parent folders. Written in
     * place (like the picker's "truncate" mode); the undo record holds the previous bytes, so an
     * interrupted write is recoverable, and this avoids the extra create + rename of a temp file.
     */
    fun write(segs: List<String>, bytes: ByteArray) {
        ensureParent(segs, create = true)
        val name = segs.last()
        val p = pathOf(segs)
        val at = lstat(p)
        val opts: Set<OpenOption> = when {
            at == null -> CREATE
            at.isSymbolicLink -> throw linkError(name)
            at.isDirectory -> throw ToolError("\"$name\" is a folder.")
            !at.isRegularFile -> throw ToolError("\"$name\" isn't a regular file (it's a device, pipe or socket).")
            else -> REPLACE
        }
        try {
            Files.newByteChannel(p, opts).use { ch ->
                val bb = ByteBuffer.wrap(bytes)
                while (bb.hasRemaining()) ch.write(bb)
            }
        } catch (e: FileAlreadyExistsException) {
            throw ToolError("\"$name\" was created by something else at the same moment. Try again.")
        } catch (e: IOException) {
            if (isLoop(e)) throw linkError(name)
            throw failure("write", name, e)
        }
    }

    /** A new empty file; fails if anything is already there. */
    fun createEmpty(segs: List<String>) {
        ensureParent(segs, create = true)
        val name = segs.last()
        try {
            Files.newByteChannel(pathOf(segs), CREATE).close()
        } catch (e: FileAlreadyExistsException) {
            throw ToolError("\"$name\" already exists.")
        } catch (e: IOException) {
            throw failure("create", name, e)
        }
    }

    /** Makes the folder (and its parents); fine if it is already there, an error if a file is. */
    fun mkdir(segs: List<String>) {
        if (segs.isEmpty()) return
        val miss = ensureDirs(segs, create = true) ?: return
        throw ToolError("\"${miss.seg}\" is a file, not a folder.")
    }

    // ---------------------------------------------------------------- move, delete

    /**
     * True when [from] and [to] name the same thing and differ only in letter case, which shared
     * storage (case-insensitive) reports as "already exists" although renaming it is what was asked.
     */
    fun isCaseRename(from: List<String>, to: List<String>): Boolean {
        if (from.isEmpty() || from.size != to.size || from == to) return false
        if (!from.indices.all { from[it].equals(to[it], ignoreCase = true) }) return false
        return try {
            Files.isSameFile(pathOf(from), pathOf(to))
        } catch (e: IOException) {
            false
        }
    }

    /** Moves (or renames) [from] to [to], creating the target's parent folders. Never replaces anything. */
    fun move(from: List<String>, to: List<String>) {
        if (from.isEmpty() || to.isEmpty()) throw ToolError("Can't move the workspace root.")
        ensureParent(from, create = false)
        val src = pathOf(from)
        val sat = lstat(src) ?: throw ToolError("\"${rel(from)}\" doesn't exist.")
        if (sat.isSymbolicLink) throw linkError(from.last())
        ensureParent(to, create = true)
        val dst = pathOf(to)
        if (lstat(dst) != null && !isCaseRename(from, to)) throw ToolError("\"${rel(to)}\" already exists.")
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            copyThenDelete(src, dst, sat.isDirectory)
        } catch (e: FileSystemException) {
            if (e.reason?.contains("cross-device", ignoreCase = true) == true) copyThenDelete(src, dst, sat.isDirectory)
            else throw failure("move", from.last(), e)
        } catch (e: IOException) {
            throw failure("move", from.last(), e)
        }
        if (sat.isDirectory) forget(from)
    }

    /** Fallback for a mount point inside the workspace, where a rename can't cross over (files only). */
    internal fun copyThenDelete(src: Path, dst: Path, isDir: Boolean) {
        if (isDir) throw ToolError("Can't move a folder across storage volumes. Use run_command with mv.")
        val name = src.fileName.toString()
        try {
            Files.copy(src, dst, LinkOption.NOFOLLOW_LINKS)
        } catch (e: FileAlreadyExistsException) {
            throw ToolError("\"${dst.fileName}\" already exists.") // not ours to clean up
        } catch (e: IOException) {
            runCatching { Files.deleteIfExists(dst) } // a partial copy we made
            throw failure("move", name, e)
        }
        try {
            Files.delete(src)
        } catch (e: IOException) {
            runCatching { Files.deleteIfExists(dst) } // keep exactly one copy
            throw failure("move", name, e)
        }
    }

    /** Deletes the file, link or folder (with everything in it) at [segs]. A link is removed itself, never entered. */
    fun delete(segs: List<String>) {
        if (segs.isEmpty()) throw ToolError("Can't delete the workspace root.")
        ensureParent(segs, create = false)
        val p = pathOf(segs)
        val at = lstat(p) ?: throw ToolError("\"${rel(segs)}\" doesn't exist.")
        try {
            if (at.isDirectory && !at.isSymbolicLink) {
                Files.walkFileTree(p, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        Files.delete(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (exc != null) throw exc
                        Files.delete(dir)
                        return FileVisitResult.CONTINUE
                    }
                })
                forget(segs)
            } else {
                Files.delete(p)
            }
        } catch (e: IOException) {
            throw failure("delete", segs.last(), e)
        }
    }

    companion object {
        private const val MAX_NAME_BYTES = 255
        private const val MAX_WHOLE_FILE = 200_000_000L
        private const val PARALLEL_MIN = 256
        private const val CHUNK = 64
        private const val MAX_STAT_THREADS = 8

        private val READ: Set<OpenOption> = setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        private val CREATE: Set<OpenOption> = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        private val REPLACE: Set<OpenOption> = setOf(StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)

        /** Test hook: pretend each directory entry takes this long to stat, to emulate slow shared storage. */
        @Volatile internal var statDelayNanos = 0L

        /** Waiting on storage, not computing, so a few more threads than cores still pay off. */
        private val pool: ExecutorService by lazy {
            Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors().coerceIn(4, 8)) { r ->
                Thread(r, "aurora-direct").apply { isDaemon = true }
            }
        }
    }
}
