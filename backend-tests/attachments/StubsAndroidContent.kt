// Just the Android signatures AttachmentTools.kt uses, so that file type-checks on a computer. They do nothing: the real
// classes only run on the phone, where the GitHub build compiles the app and the PDF renderer is exercised on the device.

package android.content

import android.net.Uri
import java.io.File
import java.io.InputStream

abstract class Context {
    open val applicationContext: Context get() = this
    abstract val filesDir: File
    abstract val cacheDir: File
    abstract val contentResolver: ContentResolver
}

/** Reads file:// attachments from disk, which is all the tests need. */
class ContentResolver {
    fun openInputStream(uri: Uri): InputStream? = uri.path?.let { java.io.File(it).inputStream() }
}
