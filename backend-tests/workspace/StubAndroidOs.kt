package android.os

object Environment {
    @Volatile var granted = true
    fun isExternalStorageManager(): Boolean = granted
}

object Process {
    const val THREAD_PRIORITY_BACKGROUND = 10
    fun setThreadPriority(p: Int) {}
}
