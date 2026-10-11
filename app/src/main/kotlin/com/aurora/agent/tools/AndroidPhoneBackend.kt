package com.aurora.agent.tools

import android.content.Context
import com.aurora.agent.model.newId
import com.aurora.agent.service.SystemAccess
import com.aurora.agent.service.TermuxRunner

/** Runs PhoneTools' commands for real: Android's shell through Shizuku, and the Termux bash through the Aurora bridge. */
class AndroidPhoneBackend(private val context: Context) : PhoneBackend {
    override fun systemProblem(): String? {
        val s = SystemAccess.status()
        return if (s.permitted && s.uid != null) null else s.label + ". Connect it in Settings → Device access."
    }

    override suspend fun system(command: String, timeoutSec: Int): ShellOut {
        val r = SystemAccess.run(context, newId(), command, "/", timeoutSec)
        return ShellOut(
            exitCode = if (r.has("exit_code")) r.optInt("exit_code", -1) else null,
            stdout = r.optString("stdout"),
            stderr = r.optString("stderr"),
            error = if (r.has("error")) r.optString("error") else null,
            timedOut = r.optBoolean("timed_out"),
            truncated = r.optBoolean("truncated"),
        )
    }

    override fun appPackage(): String = context.packageName

    override fun hasDirectInput(): Boolean = true

    override suspend fun displayStart(width: Int, height: Int, dpi: Int): Int = SystemAccess.displayCreate(context, width, height, dpi)

    override suspend fun displayStop(display: Int?) = SystemAccess.displayDestroy(context, display)

    override suspend fun displayStats(display: Int): DisplayStats? = runCatching {
        val o = SystemAccess.displayStats(context, display)
        DisplayStats(
            frames = o.optLong("frames", 0),
            fps = o.optDouble("fps", 0.0),
            windowMs = o.optLong("window_ms", 0),
            lastFrameMsAgo = o.optLong("last_frame_ms_ago", -1),
            brightness = o.optInt("brightness", -1),
            changedPercent = o.optInt("changed_percent", -1),
            contrast = o.optInt("contrast", -1),
            contentWidthPercent = o.optInt("content_width_percent", -1),
            contentHeightPercent = o.optInt("content_height_percent", -1),
        )
    }.getOrNull()

    override suspend fun displayAlive(): List<Int>? = runCatching { SystemAccess.displayList(context) }.getOrNull()

    override suspend fun displayShot(display: Int, maxEdge: Int): com.aurora.agent.model.Attachment {
        val raw = SystemAccess.displayShot(context, display, maxEdge)
        val screen = BackgroundScreens.of(this).get(display)
        val bytes = if (screen == null) raw else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            runCatching { ShotGrid.draw(raw, screen.width, screen.height) }.getOrDefault(raw)
        }
        val f = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val dir = java.io.File(context.filesDir, "tool-images").apply { mkdirs() }
            java.io.File(dir, "background-$display-" + newId() + ".jpg").apply { writeBytes(bytes) }
        }
        return com.aurora.agent.model.Attachment(newId(), android.net.Uri.fromFile(f).toString(), f.name, "image/jpeg", f.length(), com.aurora.agent.model.AttachmentKind.IMAGE)
    }

    /** A small picture for the live preview in the chat; never saved to disk. */
    suspend fun displayPreview(display: Int, maxEdge: Int): ByteArray = SystemAccess.displayShot(context, display, maxEdge)

    /**
     * The phone's own screen at its current resolution and density, portrait (on a Note 9 at FHD+ that is 1080x2220 at 420 dpi;
     * at WQHD+ 1440x2960). An app on it lays out exactly as on the phone, and a picture of it is as sharp as a screenshot.
     */
    override fun defaultScreen(): Triple<Int, Int, Int> = runCatching {
        val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java)
        val display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") display.getRealMetrics(m)
        var w = minOf(m.widthPixels, m.heightPixels)
        var h = maxOf(m.widthPixels, m.heightPixels)
        var dpi = m.densityDpi
        if (h > MAX_EDGE) {
            val f = MAX_EDGE.toDouble() / h
            w = (w * f).toInt(); h = MAX_EDGE; dpi = (dpi * f).toInt()
        }
        if (w < 200 || h < 200 || dpi !in 80..800) super.defaultScreen() else Triple(w, h, dpi)
    }.getOrElse { super.defaultScreen() }

    override suspend fun displayResize(display: Int, width: Int, height: Int, dpi: Int) =
        SystemAccess.displayResize(context, display, width, height, dpi)

    /** Straight from the bridge (a Binder call per event); the `input` command only when that route fails on this phone. */
    override suspend fun displayTouch(display: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        val why = runCatching { SystemAccess.displayTouch(context, display, x1, y1, x2, y2, durationMs) }.getOrElse { it.message ?: it.javaClass.simpleName }
            ?: return
        com.aurora.agent.provider.DebugLog.info("screen", "Direct touch failed, using the input command", listOf("display" to "$display", "why" to why))
        super.displayTouch(display, x1, y1, x2, y2, durationMs)
    }

    override suspend fun displayKey(display: Int, keyCode: Int) {
        val why = runCatching { SystemAccess.displayKey(context, display, keyCode) }.getOrElse { it.message ?: it.javaClass.simpleName }
            ?: return
        com.aurora.agent.provider.DebugLog.info("screen", "Direct key failed, using the input command", listOf("display" to "$display", "why" to why))
        super.displayKey(display, keyCode)
    }

    override suspend fun termux(command: String, timeoutSec: Int): ShellOut {
        val r = TermuxRunner.run(context, command, null, timeoutSec)
        return ShellOut(r.exitCode, r.stdout, r.stderr, r.error, r.exitCode == 124, r.stdoutTruncated)
    }

    private companion object {
        /** The largest screen the bridge accepts. */
        const val MAX_EDGE = 4000
    }
}
