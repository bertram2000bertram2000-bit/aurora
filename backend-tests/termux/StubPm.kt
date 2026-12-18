package android.content.pm

import android.content.Intent

class PackageManager {
    class NameNotFoundException : Exception()
    var installed = true
    /** What the launcher intent is, or null when the app has no launcher entry. */
    var launchIntent: Intent? = Intent("android.intent.action.MAIN")
    fun getPackageInfo(name: String, flags: Int): Any = if (installed) Any() else throw NameNotFoundException()
    fun getLaunchIntentForPackage(name: String): Intent? = if (installed) launchIntent else null
    companion object { const val PERMISSION_GRANTED = 0; const val PERMISSION_DENIED = -1 }
}
