package com.aurora.agent.tools

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import com.aurora.agent.model.Workspace
import java.io.File

/** One file or folder in the workspace, with everything the tools need from a single query. */
data class Node(
    val docId: String,
    val name: String,
    val mime: String,
    val size: Long,
    val lastModified: Long,
) {
    val isDirectory: Boolean get() = mime == DocumentsContract.Document.MIME_TYPE_DIR
    val isFile: Boolean get() = !isDirectory
}

/**
 * The sandbox and the fast path to storage.
 *
 * Every path from the model goes through [segments], which resolves "." and ".." and rejects
 * anything that would leave the workspace root. Files are only reached by walking down from the
 * folder the user granted, so nothing outside it can be named.
 *
 * Two ways to reach the files, same behaviour:
 *  - Direct (when Android's "All files access" is granted and the folder is on local storage): plain
 *    file calls through [DirectStore]. A read is a stat per new folder level plus open/read/close,
 *    a write the same plus one open; symbolic links are never followed. Several times faster, and
 *    far more for big folders and deep paths.
 *  - Picker grant (Storage Access Framework): a folder's children are fetched with one query
 *    returning id, name, type, size and date together, and cached for the lifetime of this object
 *    (one tool call). Android's DocumentFile would issue separate queries for each of those per
 *    child, and re-list the folder for every path step. Writes invalidate what they touch.
 * Blocking IO throughout; callers run it on Dispatchers.IO.
 *
 * [directRoot] is where direct access points. It defaults to the workspace's own folder when the
 * permission allows it; tests pass their own.
 */
class WorkspaceFs(
    context: Context,
    val workspace: Workspace,
    directRoot: File? = DirectFiles.root(realPathOf(workspace.treeUri)),
) {
    private val direct: DirectStore? = directRoot?.let { DirectStore(it) }
    private val resolver: ContentResolver = context.contentResolver
    private val treeUri: Uri = Uri.parse(workspace.treeUri)
    private val cache = HashMap<String, List<Node>>()

    /** True when files are reached directly instead of through the folder picker's grant. */
    val isDirect: Boolean get() = direct != null

    val root: Node = if (direct != null) {
        // In direct mode a node's id is its path below the workspace root ("" is the root itself).
        Node("", workspace.name, DocumentsContract.Document.MIME_TYPE_DIR, 0L, 0L)
    } else {
        try {
            Node(DocumentsContract.getTreeDocumentId(treeUri), workspace.name, DocumentsContract.Document.MIME_TYPE_DIR, 0L, 0L)
        } catch (e: Exception) {
            throw ToolError("The workspace folder can't be opened. Re-add it from the folder menu.")
        }
    }

    private fun uriOf(node: Node): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, node.docId)

    // ---------------------------------------------------------------- direct-mode nodes

    private fun segsOf(node: Node): List<String> = if (node.docId.isEmpty()) emptyList() else node.docId.split('/')

    private fun idUnder(parentId: String, name: String) = if (parentId.isEmpty()) name else "$parentId/$name"

    private fun nodeOf(id: String, e: DirectStore.Entry): Node = Node(
        id,
        e.name,
        when (e.kind) {
            DirectStore.Kind.DIR -> DocumentsContract.Document.MIME_TYPE_DIR
            DirectStore.Kind.OTHER -> SPECIAL_MIME
            DirectStore.Kind.FILE -> mimeOf(e.name)
        },
        e.size,
        e.modified,
    )

    private fun mimeOf(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return OCTET
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).lowercase()) ?: OCTET
    }

    private fun dirNode(segs: List<String>): Node =
        if (segs.isEmpty()) root else Node(segs.joinToString("/"), segs.last(), DocumentsContract.Document.MIME_TYPE_DIR, 0L, 0L)

    // ---------------------------------------------------------------- paths

    fun segments(path: String): List<String> {
        val cleaned = path.trim().replace('\\', '/')
        if (cleaned.startsWith("/") || cleaned.startsWith("~") || DRIVE.containsMatchIn(cleaned) || cleaned.contains("://")) {
            throw ToolError(
                "\"$path\" is outside the workspace. Workspace paths are relative, like \"src/main.kt\". " +
                    "For files elsewhere on the phone use device_list / device_read / device_find / device_search (always allowed) " +
                    "or device_write / device_edit / device_delete (always need the user's approval).",
            )
        }
        val out = ArrayList<String>()
        for (part in cleaned.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    if (out.isEmpty()) throw ToolError("\"$path\" points outside the workspace.")
                    out.removeAt(out.lastIndex)
                }
                else -> out += part
            }
        }
        return out
    }

    fun display(segs: List<String>): String = if (segs.isEmpty()) "." else segs.joinToString("/")

    // ---------------------------------------------------------------- listing

    /** Children of [dir]: one query (picker grant, cached) or one listing with parallel stats (direct). */
    fun children(dir: Node): List<Node> {
        if (direct != null) {
            val entries = direct.list(segsOf(dir))
            return entries.map { nodeOf(idUnder(dir.docId, it.name), it) }
        }
        cache[dir.docId]?.let { return it }
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dir.docId)
        val out = ArrayList<Node>()
        val cursor = try {
            resolver.query(uri, PROJECTION, null, null, null)
        } catch (e: SecurityException) {
            throw ToolError("Access to the workspace folder was revoked. Re-add it from the folder menu.")
        }
        cursor?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: "application/octet-stream"
                val size = if (c.isNull(3)) 0L else c.getLong(3)
                val modified = if (c.isNull(4)) 0L else c.getLong(4)
                out += Node(id, name, mime, size, modified)
            }
        }
        cache[dir.docId] = out
        return out
    }

    fun child(dir: Node, name: String): Node? {
        if (direct != null) return find(segsOf(dir) + name)
        return children(dir).firstOrNull { it.name == name }
    }

    fun find(segs: List<String>): Node? {
        if (direct != null) {
            val e = direct.stat(segs) ?: return null
            return if (segs.isEmpty()) root else nodeOf(segs.joinToString("/"), e)
        }
        var cur = root
        for (s in segs) {
            if (!cur.isDirectory) return null
            cur = child(cur, s) ?: return null
        }
        return cur
    }

    fun require(segs: List<String>): Node =
        find(segs) ?: throw ToolError("\"${display(segs)}\" doesn't exist.")

    /** Parent folder of [segs], created along the way if [create]. */
    fun parentOf(segs: List<String>, create: Boolean): Node {
        if (segs.isEmpty()) throw ToolError("That's the workspace root, not a file.")
        if (direct != null) {
            direct.ensureParent(segs, create)
            return dirNode(segs.dropLast(1))
        }
        var cur = root
        for (s in segs.dropLast(1)) {
            val next = child(cur, s)
            cur = when {
                next == null && create -> createDirectory(cur, s)
                next == null -> throw ToolError("Folder \"$s\" doesn't exist.")
                !next.isDirectory -> throw ToolError("\"$s\" is a file, not a folder.")
                else -> next
            }
        }
        return cur
    }

    /**
     * True when [from] and [to] are the same thing differing only in letter case. Shared storage ignores
     * case, so it reports the new name as "already there" although renaming it is what was asked.
     */
    fun isCaseRename(from: List<String>, to: List<String>): Boolean = direct?.isCaseRename(from, to) ?: false

    // ---------------------------------------------------------------- content

    fun readBytes(node: Node, limit: Int = Int.MAX_VALUE): ByteArray {
        if (direct != null) {
            if (node.isDirectory) throw ToolError("\"${node.name}\" is a folder.")
            if (node.mime == SPECIAL_MIME) throw ToolError("\"${node.name}\" isn't a regular file (it's a device, pipe or socket).")
            return direct.read(segsOf(node), limit, known = true)
        }
        val input = resolver.openInputStream(uriOf(node)) ?: throw ToolError("Couldn't open \"${node.name}\".")
        return input.use { stream ->
            if (limit == Int.MAX_VALUE) {
                stream.readBytes()
            } else {
                val buf = ByteArray(limit)
                var n = 0
                while (n < limit) {
                    val r = stream.read(buf, n, limit - n)
                    if (r < 0) break
                    n += r
                }
                buf.copyOf(n)
            }
        }
    }

    fun open(node: Node): java.io.InputStream {
        if (direct != null) return direct.openRead(segsOf(node))
        return resolver.openInputStream(uriOf(node)) ?: throw ToolError("Couldn't open \"${node.name}\".")
    }

    fun writeBytes(node: Node, bytes: ByteArray) {
        if (direct != null) {
            direct.write(segsOf(node), bytes)
            return
        }
        val out = resolver.openOutputStream(uriOf(node), "wt") ?: throw ToolError("Couldn't write \"${node.name}\".")
        out.use { it.write(bytes) }
        cache.clear() // a folder listing made before this write would still show the old size and date
    }

    /** Creates [name] in [parent], or replaces its content if it exists, in one step (one open when direct). */
    fun writeFile(parent: Node, name: String, bytes: ByteArray) {
        if (direct != null) {
            direct.write(segsOf(parent) + name, bytes)
            return
        }
        writeBytes(child(parent, name) ?: createFile(parent, name), bytes)
    }

    // ---------------------------------------------------------------- changes

    /** octet-stream stops the storage provider from appending its own extension to the name. */
    fun createFile(parent: Node, name: String): Node {
        if (direct != null) {
            val segs = segsOf(parent) + name
            direct.createEmpty(segs)
            return Node(segs.joinToString("/"), name, OCTET, 0L, System.currentTimeMillis())
        }
        return create(parent, OCTET, name)
    }

    fun createDirectory(parent: Node, name: String): Node {
        if (direct != null) {
            val segs = segsOf(parent) + name
            direct.mkdir(segs)
            return dirNode(segs)
        }
        return create(parent, DocumentsContract.Document.MIME_TYPE_DIR, name)
    }

    private fun create(parent: Node, mime: String, name: String): Node {
        val uri = try {
            DocumentsContract.createDocument(resolver, uriOf(parent), mime, name)
        } catch (e: Exception) {
            null
        } ?: throw ToolError("Couldn't create \"$name\".")
        cache.remove(parent.docId)
        return Node(DocumentsContract.getDocumentId(uri), name, mime, 0L, System.currentTimeMillis())
    }

    fun delete(parent: Node, node: Node) {
        if (direct != null) {
            direct.delete(segsOf(node))
            return
        }
        val ok = try {
            DocumentsContract.deleteDocument(resolver, uriOf(node))
        } catch (e: Exception) {
            false
        }
        if (!ok) throw ToolError("Couldn't delete \"${node.name}\".")
        cache.remove(parent.docId)
        cache.remove(node.docId)
    }

    /** Moves [node] into [targetDir] and renames it to [newName] if given. */
    fun move(node: Node, fromDir: Node, targetDir: Node, newName: String?) {
        if (direct != null) {
            direct.move(segsOf(node), segsOf(targetDir) + (newName ?: node.name))
            return
        }
        var uri = uriOf(node)
        if (fromDir.docId != targetDir.docId) {
            val moved: Uri? = try {
                DocumentsContract.moveDocument(resolver, uri, uriOf(fromDir), uriOf(targetDir))
            } catch (e: Exception) {
                null
            }
            if (moved == null) {
                copyThenDelete(node, fromDir, targetDir, newName ?: node.name)
                return
            }
            uri = moved
        }
        if (newName != null && newName != node.name) {
            val renamed: Uri? = try {
                DocumentsContract.renameDocument(resolver, uri, newName)
            } catch (e: Exception) {
                null
            }
            if (renamed == null) throw ToolError("Moved, but couldn't rename to \"$newName\".")
        }
        cache.remove(fromDir.docId)
        cache.remove(targetDir.docId)
    }

    /** Fallback for storage providers that can't move (files only). */
    private fun copyThenDelete(node: Node, fromDir: Node, targetDir: Node, name: String) {
        if (node.isDirectory) throw ToolError("This storage provider can't move folders.")
        val bytes = readBytes(node)
        val created = createFile(targetDir, name)
        writeBytes(created, bytes)
        delete(fromDir, node)
        cache.remove(targetDir.docId)
    }

    /** Folder where deleted files go, inside the workspace so the user can see and restore them. */
    fun trashDir(): Node = child(root, TRASH)?.takeIf { it.isDirectory } ?: createDirectory(root, TRASH)

    /**
     * Real filesystem path of the workspace, for running commands in Termux. Works for folders on
     * internal storage and SD cards (the usual case); null for cloud or app-specific providers.
     */
    fun realPath(): String? = realPathOf(workspace.treeUri)

    companion object {
        const val TRASH = ".trash"
        private const val OCTET = "application/octet-stream"
        /** A device, pipe or socket in direct mode: listed, never read. */
        private const val SPECIAL_MIME = "application/x-aurora-special"
        private val DRIVE = Regex("^[a-zA-Z]:")
        val SKIP_DIRS = setOf(".git", "node_modules", "build", ".gradle", ".idea", TRASH)

        private val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        /** "primary:Documents/proj" -> /storage/emulated/0/Documents/proj; "1A2B-3C4D:x" -> /storage/1A2B-3C4D/x. */
        fun realPathOf(treeUri: String): String? {
            val uri = Uri.parse(treeUri)
            if (uri.authority != "com.android.externalstorage.documents") return null
            val docId = try {
                DocumentsContract.getTreeDocumentId(uri)
            } catch (e: Exception) {
                return null
            }
            val volume = docId.substringBefore(':')
            val rel = docId.substringAfter(':', "")
            val base = if (volume == "primary") "/storage/emulated/0" else "/storage/$volume"
            return if (rel.isEmpty()) base else "$base/$rel"
        }
    }
}
