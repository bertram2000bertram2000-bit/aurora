package android.content

abstract class Context {
    abstract val packageName: String
    abstract val filesDir: java.io.File
    open fun <T> getSystemService(cls: Class<T>): T = throw UnsupportedOperationException("no system services here")
}
