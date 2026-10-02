package android.content

import android.database.Cursor
import android.net.Uri

/** What a storage provider does for one workspace tree; the tests implement it over a temp folder. */
interface DocumentBackend {
    /** Rows of (id, name, mime, size, modified) for the children of a folder, or null if it isn't one. */
    fun children(docId: String): List<Array<Any?>>?
    fun openIn(docId: String): java.io.InputStream?
    fun openOut(docId: String, mode: String): java.io.OutputStream?
    fun create(parentId: String, mime: String, name: String): String?
    fun delete(docId: String): Boolean
    fun move(docId: String, fromParent: String, toParent: String): String?
    fun rename(docId: String, name: String): String?
}

open class ContentResolver {
    var backend: DocumentBackend? = null

    fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor? {
        val b = backend ?: return null
        val parent = android.provider.DocumentsContract.getDocumentId(uri)
        val rows = b.children(parent) ?: return null
        val it = rows.iterator()
        var cur: Array<Any?>? = null
        return object : Cursor {
            override fun moveToNext(): Boolean { if (!it.hasNext()) return false; cur = it.next(); return true }
            override fun getString(i: Int): String? = cur!![i] as String?
            override fun getLong(i: Int): Long = (cur!![i] as Number).toLong()
            override fun isNull(i: Int): Boolean = cur!![i] == null
            override fun close() {}
        }
    }

    fun openInputStream(uri: Uri): java.io.InputStream? = backend?.openIn(android.provider.DocumentsContract.getDocumentId(uri))
    fun openOutputStream(uri: Uri, mode: String): java.io.OutputStream? =
        backend?.openOut(android.provider.DocumentsContract.getDocumentId(uri), mode)
}

open class Context(val contentResolver: ContentResolver) {
    val applicationContext: Context get() = this
    var filesDirPath: java.io.File = java.io.File(".")
    val filesDir: java.io.File get() = filesDirPath
}
