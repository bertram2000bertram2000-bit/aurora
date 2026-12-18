package android.content

import android.content.pm.PackageManager
import android.os.Bundle

class ComponentName(val pkg: String, val cls: String)

class Intent {
    private val extras = HashMap<String, Any?>()
    constructor(action: String)
    constructor(c: Context, cls: Class<*>)
    fun setComponent(c: ComponentName): Intent = this
    fun addFlags(flags: Int): Intent = this
    fun putExtra(k: String, v: Any?): Intent { extras[k] = v; return this }
    fun getStringExtra(k: String): String? = extras[k] as? String
    fun getExtra(k: String): Any? = extras[k]
    fun getBundleExtra(k: String): Bundle? = extras[k] as? Bundle
    companion object { const val FLAG_ACTIVITY_NEW_TASK = 0x10000000 }
}

abstract class BroadcastReceiver {
    abstract fun onReceive(context: Context, intent: Intent)
}

interface SharedPreferences {
    fun getString(k: String, d: String?): String?
    fun getBoolean(k: String, d: Boolean): Boolean
    fun edit(): Editor
    interface Editor {
        fun putString(k: String, v: String?): Editor
        fun putBoolean(k: String, v: Boolean): Editor
        fun apply()
    }
}

/** A phone-less Context: preferences in memory, Termux "installed" or not, permission granted or not. */
abstract class Context {
    abstract val packageManager: PackageManager
    val assets: Assets = Assets()
    abstract fun checkSelfPermission(p: String): Int
    abstract fun getSharedPreferences(name: String, mode: Int): SharedPreferences
    open fun startService(i: Intent): ComponentName? = null
    open fun startForegroundService(i: Intent): ComponentName? = null
    open fun startActivity(i: Intent) {}

    companion object { const val MODE_PRIVATE = 0 }
}

class Assets { fun open(name: String): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0)) }
