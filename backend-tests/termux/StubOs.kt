// Just enough of Android, org.json and two Aurora helpers for service/Termux.kt to compile and run on a computer.
// The real classes only exist on the phone; nothing here changes what Termux.kt does.
package android.os

class Bundle {
    private val m = HashMap<String, Any?>()
    fun put(k: String, v: Any?): Bundle { m[k] = v; return this }
    fun containsKey(k: String) = m.containsKey(k)
    fun getInt(k: String, d: Int): Int = (m[k] as? Int) ?: d
    fun getInt(k: String): Int = (m[k] as? Int) ?: 0
    fun getString(k: String): String? = m[k] as? String
}

object Environment { fun isExternalStorageManager(): Boolean = false }

object Process {
    const val THREAD_PRIORITY_BACKGROUND = 10
    fun setThreadPriority(p: Int) {}
}
