package android.provider

import android.content.ContentResolver
import android.net.Uri
import java.net.URLDecoder
import java.net.URLEncoder

/** Uris look like content://auth/tree/<enc tree id>[/document/<enc doc id>]. */
object DocumentsContract {
    object Document {
        const val MIME_TYPE_DIR = "vnd.android.document/directory"
        const val COLUMN_DOCUMENT_ID = "document_id"
        const val COLUMN_DISPLAY_NAME = "_display_name"
        const val COLUMN_MIME_TYPE = "mime_type"
        const val COLUMN_SIZE = "_size"
        const val COLUMN_LAST_MODIFIED = "last_modified"
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun dec(s: String) = URLDecoder.decode(s, "UTF-8")

    fun getTreeDocumentId(uri: Uri): String {
        val s = uri.toString()
        val i = s.indexOf("/tree/")
        require(i >= 0) { "not a tree uri" }
        return dec(s.substring(i + 6).substringBefore('/'))
    }

    fun getDocumentId(uri: Uri): String {
        val s = uri.toString()
        val i = s.lastIndexOf("/document/")
        if (i < 0) return getTreeDocumentId(uri)
        return dec(s.substring(i + 10).substringBefore('/'))
    }

    private fun authOf(uri: Uri) = uri.toString().substringAfter("://").substringBefore('/')

    fun buildDocumentUriUsingTree(tree: Uri, docId: String): Uri =
        Uri.parse("content://${authOf(tree)}/tree/${enc(getTreeDocumentId(tree))}/document/${enc(docId)}")

    fun buildChildDocumentsUriUsingTree(tree: Uri, parentId: String): Uri =
        Uri.parse("content://${authOf(tree)}/tree/${enc(getTreeDocumentId(tree))}/document/${enc(parentId)}/children")

    fun createDocument(r: ContentResolver, parent: Uri, mime: String, name: String): Uri? {
        val id = r.backend?.create(getDocumentId(parent), mime, name) ?: return null
        return buildDocumentUriUsingTree(parent, id)
    }

    fun deleteDocument(r: ContentResolver, uri: Uri): Boolean = r.backend?.delete(getDocumentId(uri)) ?: false

    fun moveDocument(r: ContentResolver, src: Uri, fromParent: Uri, toParent: Uri): Uri? {
        val id = r.backend?.move(getDocumentId(src), getDocumentId(fromParent), getDocumentId(toParent)) ?: return null
        return buildDocumentUriUsingTree(src, id)
    }

    fun renameDocument(r: ContentResolver, uri: Uri, name: String): Uri? {
        val id = r.backend?.rename(getDocumentId(uri), name) ?: return null
        return buildDocumentUriUsingTree(uri, id)
    }
}
