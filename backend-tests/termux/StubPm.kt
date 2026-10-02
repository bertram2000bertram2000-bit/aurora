package android.content.pm

class PackageManager {
    class NameNotFoundException : Exception()
    var installed = true
    fun getPackageInfo(name: String, flags: Int): Any = if (installed) Any() else throw NameNotFoundException()
    companion object { const val PERMISSION_GRANTED = 0; const val PERMISSION_DENIED = -1 }
}
