package android.util

import java.io.File
import java.io.FileOutputStream

/** Same contract as the real AtomicFile: write to a side file, sync, then rename over the real one. */
class AtomicFile(private val base: File) {
    private val side = File(base.path + ".new")
    fun startWrite(): FileOutputStream = FileOutputStream(side)
    fun finishWrite(s: FileOutputStream) { s.flush(); s.fd.sync(); s.close(); side.renameTo(base) }
    fun failWrite(s: FileOutputStream) { runCatching { s.close() }; side.delete() }
    fun readFully(): ByteArray = base.readBytes()
    fun delete() { base.delete(); side.delete(); File(base.path + ".bak").delete() }
}
