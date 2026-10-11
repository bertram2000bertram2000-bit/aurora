package com.aurora.agent.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.aurora.agent.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Permission stays in the user's hands. No fallback silently upgrades a Termux command. */
object SystemAccess {
    data class Status(val running: Boolean, val permitted: Boolean, val uid: Int?) {
        val label: String get() = when {
            !running -> "Shizuku is not running"
            !permitted -> "Shizuku permission is not granted"
            uid == 0 -> "Root (UID 0)"
            uid == 2000 -> "ADB shell (UID 2000)"
            else -> "Shizuku UID $uid"
        }
    }
    fun status(): Status = runCatching {
        val live = Shizuku.pingBinder()
        val allowed = live && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        Status(live, allowed, if (allowed) Shizuku.getUid() else null)
    }.getOrDefault(Status(false, false, null))

    fun requestPermission() {
        check(status().running) { "Start Shizuku first, then return to Aurora." }
        Shizuku.requestPermission(1100)
    }
    private val lock = Mutex()
    @Volatile private var service: ISystemBridge? = null
    private var connection: ServiceConnection? = null
    private var serviceArgs: Shizuku.UserServiceArgs? = null
    private var generation = 0
    private val workers = Executors.newCachedThreadPool { task -> Thread(task, "aurora-system-ipc").apply { isDaemon = true } }

    private suspend fun bridge(context: Context): ISystemBridge = lock.withLock {
        val state = status()
        check(state.permitted) { state.label + ". Open Settings → Device access to connect it." }
        service?.takeIf { it.asBinder().pingBinder() }?.let { return@withLock it }
        val ready = CompletableDeferred<ISystemBridge>()
        val myGeneration = ++generation
        val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, SystemBridgeService::class.java.name))
            .daemon(false).processNameSuffix("device_bridge").debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE).tag("aurora-device-bridge")
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (myGeneration == generation) {
                    val remote = ISystemBridge.Stub.asInterface(binder)
                    service = remote
                    ready.complete(remote)
                }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (myGeneration == generation) service = null
                ready.completeExceptionally(IllegalStateException("Shizuku bridge disconnected."))
            }
        }
        connection = conn
        serviceArgs = args
        try {
            Shizuku.bindUserService(args, conn)
            withTimeout(15_000) { ready.await() }
        } catch (e: Exception) {
            ++generation
            service = null
            runCatching { Shizuku.unbindUserService(args, conn, true) }
            throw e
        }
    }
    /** Connects the bridge ahead of the first command, so it is ready when the agent needs it. Does nothing without permission. */
    suspend fun warmUp(context: Context) {
        if (status().permitted) bridge(context)
    }

    suspend fun run(context: Context, id: String, command: String, cwd: String?, seconds: Int): JSONObject {
        val remote = bridge(context)
        return cancellableCall(remote, id) { JSONObject(remote.runCommand(id, command, cwd, seconds)) }
    }
    suspend fun screenshot(context: Context, id: String): ByteArray {
        val remote = bridge(context)
        return cancellableCall(remote, id) { remote.screenshot(id) }
    }
    /** Opens one more invisible screen in the bridge (up to four) and returns its display number. */
    suspend fun displayCreate(context: Context, width: Int, height: Int, dpi: Int): Int {
        val remote = bridge(context)
        return withContext(Dispatchers.IO) { remote.displayCreate(width, height, dpi) }
    }
    /** A JPEG of background screen [display], its longest side at most [maxEdge] pixels. */
    suspend fun displayShot(context: Context, display: Int, maxEdge: Int = 1280): ByteArray {
        val remote = bridge(context)
        return withContext(Dispatchers.IO) { remote.displayShotOf(display, maxEdge) }
    }
    /** Frames, frames per second, brightness and change since the last call, as JSON. */
    suspend fun displayStats(context: Context, display: Int): JSONObject {
        val remote = bridge(context)
        return withContext(Dispatchers.IO) { JSONObject(remote.displayStats(display)) }
    }
    /** Display numbers the bridge has open right now (empty after the bridge restarted). */
    suspend fun displayList(context: Context): List<Int> {
        val remote = bridge(context)
        return withContext(Dispatchers.IO) {
            val a = org.json.JSONArray(remote.displayList())
            (0 until a.length()).map { a.getInt(it) }
        }
    }
    /** A finger on background screen [display], straight from the bridge. Null when sent, otherwise why not. */
    suspend fun displayTouch(context: Context, display: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String? {
        val remote = bridge(context)
        return withContext(Dispatchers.IO) { remote.displayTouch(display, x1, y1, x2, y2, durationMs).ifEmpty { null } }
    }
    /** One key press on background screen [display]. Null when sent, otherwise why not. */
    suspend fun displayKey(context: Context, display: Int, keyCode: Int): String? {
        val remote = bridge(context)
        return withContext(Dispatchers.IO) { remote.displayKey(display, keyCode).ifEmpty { null } }
    }
    /** Changes background screen [display]'s size in place; the apps on it stay. */
    suspend fun displayResize(context: Context, display: Int, width: Int, height: Int, dpi: Int) {
        val remote = bridge(context)
        withContext(Dispatchers.IO) { remote.displayResize(display, width, height, dpi) }
    }
    suspend fun displayDestroy(context: Context, display: Int? = null) {
        val remote = bridge(context)
        withContext(Dispatchers.IO) { if (display == null) remote.displayDestroy() else remote.displayDestroyOne(display) }
    }
    private suspend fun <T> cancellableCall(remote: ISystemBridge, id: String, block: () -> T): T =
        suspendCancellableCoroutine { cont ->
            // A synchronous Binder call does not notice coroutine cancellation by itself.
            cont.invokeOnCancellation { workers.execute { runCatching { remote.cancel(id) } } }
            workers.execute {
                try { val result = block(); if (cont.isActive) cont.resume(result) }
                catch (e: Exception) { if (cont.isActive) cont.resumeWithException(e) }
            }
    }
    suspend fun disconnect() = lock.withLock {
        ++generation
        val args = serviceArgs
        val conn = connection
        service = null
        connection = null
        serviceArgs = null
        if (args != null && conn != null) withContext(Dispatchers.IO) {
            Shizuku.unbindUserService(args, conn, true)
        }
    }
}
