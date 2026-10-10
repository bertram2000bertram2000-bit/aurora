// Just the Android signatures AttachmentTools.kt uses, so that file type-checks on a computer. They do nothing: the real
// classes only run on the phone, where the GitHub build compiles the app and the PDF renderer is exercised on the device.

package android.net

import java.io.File

class Uri private constructor(private val text: String) {
    companion object {
        fun parse(text: String): Uri = Uri(text)
        fun fromFile(file: File): Uri = Uri("file://" + file.absolutePath)
    }

    val path: String? get() = if (text.startsWith("file://")) text.removePrefix("file://") else null

    override fun toString(): String = text
}
