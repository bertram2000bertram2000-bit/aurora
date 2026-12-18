import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

// Shared by the tests that run the real Termux.kt: a phone-less Context and a bridge that counts what it is asked.

internal class MemPrefs : SharedPreferences {
    val m = HashMap<String, Any?>()
    override fun getString(k: String, d: String?) = m[k] as? String ?: d
    override fun getBoolean(k: String, d: Boolean) = m[k] as? Boolean ?: d
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        override fun putString(k: String, v: String?) = apply { m[k] = v }
        override fun putBoolean(k: String, v: Boolean) = apply { m[k] = v }
        override fun apply() {}
    }
}

internal class TestContext(val pm: PackageManager, var permission: Boolean) : Context() {
    val prefs = MemPrefs()
    val started = ArrayList<Intent>()
    val launched = ArrayList<Intent>()
    var onStart: (Intent) -> Unit = {}
    var onLaunch: (Intent) -> Unit = {}
    override val packageManager get() = pm
    override fun checkSelfPermission(p: String) = if (permission) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
    override fun startService(i: Intent): android.content.ComponentName? { started.add(i); onStart(i); return null }
    override fun startActivity(i: Intent) { launched.add(i); onLaunch(i) }
}

internal class FakeBridge {
    val health = AtomicInteger()
    val runs = AtomicInteger()
    /** What the fake bridge answers as a command's standard output. */
    @Volatile var runStdout = "ok"
    /** The version the fake bridge reports; by default the app's own, so no update is started. */
    @Volatile var version = com.aurora.agent.service.TermuxBridge.LATEST
    private var server: HttpServer? = null

    fun start() {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 8732), 0)
        s.createContext("/health") { ex ->
            health.incrementAndGet()
            val b = """{"ok":true,"version":$version,"home":"/h","storage":true}""".toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        s.createContext("/run") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            // Aurora releases an old Termux wake lock once, through the bridge; that is not a command of the test's.
            if (!body.contains("termux-wake-unlock")) runs.incrementAndGet()
            val b = ("{\"exit\":0,\"stdout\":\"" + runStdout + "\",\"stderr\":\"\",\"truncated\":false}").toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        s.start()
        server = s
    }

    fun stop() { server?.stop(0); server = null; Thread.sleep(100) }
}

