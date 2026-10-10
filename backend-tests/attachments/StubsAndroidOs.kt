// Just the Android signatures AttachmentTools.kt uses, so that file type-checks on a computer. They do nothing: the real
// classes only run on the phone, where the GitHub build compiles the app and the PDF renderer is exercised on the device.

package android.os

import java.io.File

class ParcelFileDescriptor private constructor() : java.io.Closeable {
    companion object {
        const val MODE_READ_ONLY = 0x10000000

        fun open(file: File, mode: Int): ParcelFileDescriptor = ParcelFileDescriptor()
    }

    override fun close() {}
}
