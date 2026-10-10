// Just the Android signatures AttachmentTools.kt uses, so that file type-checks on a computer. They do nothing: the real
// classes only run on the phone, where the GitHub build compiles the app and the PDF renderer is exercised on the device.

package android.graphics.pdf

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor

class PdfRenderer(descriptor: ParcelFileDescriptor) : java.io.Closeable {
    val pageCount: Int get() = 3 // a fake three-page document: enough to test page selection

    fun openPage(index: Int): Page = Page()

    override fun close() {}

    class Page : java.io.Closeable {
        val width: Int get() = 612
        val height: Int get() = 792

        fun render(destination: Bitmap, clip: Any?, transform: Any?, renderMode: Int) {}

        override fun close() {}

        companion object {
            const val RENDER_MODE_FOR_DISPLAY = 1
        }
    }
}
