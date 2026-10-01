package com.aurora.agent.tools

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.aurora.agent.model.Workspace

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
 * tree Android granted for this one folder, so nothing outside it can be named.
 *
 * Speed: a folder's children are fetched with one query returning id, name, type, size and date
 * together, and cached for the lifetime of this object (one tool call). Android's DocumentFile
 * would issue separate queries for each of those per child, and re-list the folder for every
 * path step, which is many times slower on big folders. Writes invalidate what they touch.
 * Blocking IO throughout; callers run it on Dispatchers.IO.
 */
class WorkspaceFs(context: Context, val workspace: Workspace) {
    private val resolver: ContentResolver = context.contentResolver
    private val treeUri: Uri = Uri.parse(workspace.treeUri)
    private val cache = HashMap<String, List<Node>>()

    val root: Node = try {
        Node(DocumentsContract.getTreeDocumentId(treeUri), workspace.name, DocumentsContract.Document.MIME_TYPE_DIR, 0L, 0L)
    } catch (e: Exception) {
        throw ToolError("The workspace folder can't be opened. Re-add it from the folder menu.")
    }

    fun uriOf(node: Node): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, node.docId)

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

    /** Children of [dir] in one query, cached. */
    fun children(dir: Node): List<Node> {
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

    fun child(dir: Node, name: String): Node? = children(dir).firstOrNull { it.name == name }

    fun find(segs: List<String>): Node? {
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

    // ---------------------------------------------------------------- content

    fun readBytes(node: Node, limit: Int = Int.MAX_VALUE): ByteArray {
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

    fun open(node: Node): java.io.InputStream =
        resolver.openInputStream(uriOf(node)) ?: throw ToolError("Couldn't open \"${node.name}\".")

    fun writeBytes(node: Node, bytes: ByteArray) {
        val out = resolver.openOutputStream(uriOf(node), "wt") ?: throw ToolError("Couldn't write \"${node.name}\".")
        out.use { it.write(bytes) }
    }

    // ---------------------------------------------------------------- changes

    /** octet-stream stops the storage provider from appending its own extension to the name. */
    fun createFile(parent: Node, name: String): Node = create(parent, "application/octet-stream", name)

    fun createDirectory(parent: Node, name: String): Node = create(parent, DocumentsContract.Document.MIME_TYPE_DIR, name)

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
