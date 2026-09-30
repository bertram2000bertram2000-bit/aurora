package com.aurora.agent.tools

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.aurora.agent.model.Workspace

/**
 * The sandbox. Every path from the model goes through [segments], which resolves "." and ".."
 * and rejects anything that would leave the workspace root. Files are then reached only by
 * walking down from the tree URI Android granted for this one folder, so there is no way to
 * name a file outside it. Blocking IO throughout; callers run it on Dispatchers.IO.
 */
class WorkspaceFs(context: Context, val workspace: Workspace) {
    private val resolver = context.contentResolver
    private val appContext = context.applicationContext

    val root: DocumentFile = DocumentFile.fromTreeUri(appContext, Uri.parse(workspace.treeUri))
        ?.takeIf { it.exists() && it.isDirectory }
        ?: throw ToolError("The workspace folder can't be opened. Re-add it from the workspace menu.")

    fun segments(path: String): List<String> {
        val cleaned = path.trim().replace('\\', '/')
        if (cleaned.startsWith("/") || cleaned.startsWith("~") || DRIVE.containsMatchIn(cleaned) || cleaned.contains("://")) {
            throw ToolError("Use a path relative to the workspace root, like \"src/main.kt\". Got \"$path\".")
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

    fun find(segs: List<String>): DocumentFile? {
        var cur: DocumentFile = root
        for (s in segs) {
            cur = cur.findFile(s) ?: return null
        }
        return cur
    }

    fun require(segs: List<String>): DocumentFile =
        find(segs) ?: throw ToolError("\"${display(segs)}\" doesn't exist.")

    /** Parent directory for [segs], created if [create]. */
    fun parentOf(segs: List<String>, create: Boolean): DocumentFile {
        if (segs.isEmpty()) throw ToolError("That's the workspace root, not a file.")
        var cur: DocumentFile = root
        for (s in segs.dropLast(1)) {
            val next = cur.findFile(s)
            cur = when {
                next == null && create -> cur.createDirectory(s) ?: throw ToolError("Couldn't create folder \"$s\".")
                next == null -> throw ToolError("Folder \"$s\" doesn't exist.")
                !next.isDirectory -> throw ToolError("\"$s\" is a file, not a folder.")
                else -> next
            }
        }
        return cur
    }

    fun readBytes(doc: DocumentFile, limit: Int = Int.MAX_VALUE): ByteArray {
        val input = resolver.openInputStream(doc.uri) ?: throw ToolError("Couldn't open \"${doc.name}\".")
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

    fun writeBytes(doc: DocumentFile, bytes: ByteArray) {
        val out = resolver.openOutputStream(doc.uri, "wt") ?: throw ToolError("Couldn't write \"${doc.name}\".")
        out.use { it.write(bytes) }
    }

    /** Creates an empty file. octet-stream stops the provider from appending an extension. */
    fun createFile(parent: DocumentFile, name: String): DocumentFile =
        parent.createFile("application/octet-stream", name) ?: throw ToolError("Couldn't create \"$name\".")

    /** Moves [doc] into [targetDir], then renames it to [newName] if given. Returns the new document URI. */
    fun move(doc: DocumentFile, fromDir: DocumentFile, targetDir: DocumentFile, newName: String?): Uri {
        var uri: Uri = doc.uri
        if (fromDir.uri != targetDir.uri) {
            val moved: Uri? = try {
                DocumentsContract.moveDocument(resolver, doc.uri, fromDir.uri, targetDir.uri)
            } catch (e: Exception) {
                null
            }
            uri = moved ?: return copyThenDelete(doc, targetDir, newName ?: doc.name.orEmpty())
        }
        if (newName != null && newName != nameOf(uri)) {
            val renamed: Uri? = try {
                DocumentsContract.renameDocument(resolver, uri, newName)
            } catch (e: Exception) {
                null
            }
            uri = renamed ?: throw ToolError("Moved, but couldn't rename to \"$newName\".")
        }
        return uri
    }

    private fun nameOf(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    /** Fallback for providers that can't move (files only). */
    private fun copyThenDelete(doc: DocumentFile, targetDir: DocumentFile, name: String): Uri {
        if (doc.isDirectory) throw ToolError("This storage provider can't move folders.")
        val bytes = readBytes(doc)
        val created = createFile(targetDir, name)
        writeBytes(created, bytes)
        if (!doc.delete()) throw ToolError("Copied to the new place, but couldn't remove the original.")
        return created.uri
    }

    /** Folder where deleted files go, inside the workspace so the user can see and restore them. */
    fun trashDir(): DocumentFile =
        root.findFile(TRASH)?.takeIf { it.isDirectory }
            ?: root.createDirectory(TRASH)
            ?: throw ToolError("Couldn't create the .trash folder.")

    companion object {
        const val TRASH = ".trash"
        private val DRIVE = Regex("^[a-zA-Z]:")
        val SKIP_DIRS = setOf(".git", "node_modules", "build", ".gradle", ".idea", TRASH)
    }
}
