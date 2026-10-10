// Just the Android signatures AttachmentTools.kt uses, so that file type-checks on a computer. They do nothing: the real
// classes only run on the phone, where the GitHub build compiles the app and the PDF renderer is exercised on the device.

package android.graphics

import java.io.OutputStream

class Color {
    companion object {
        const val WHITE = -1
    }
}

class Bitmap private constructor() {
    enum class CompressFormat { JPEG, PNG, WEBP }
    enum class Config { ARGB_8888 }

    companion object {
        fun createBitmap(width: Int, height: Int, config: Config): Bitmap = Bitmap()
    }

    fun eraseColor(color: Int) {}
    fun compress(format: CompressFormat, quality: Int, out: OutputStream): Boolean = true
    fun recycle() {}
}
