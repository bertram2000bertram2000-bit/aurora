// Just enough of the platform for AndroidPhoneBackend to compile here: its real behavior only exists on the phone.
package com.aurora.agent.service

import org.json.JSONObject

object SystemAccess {
    data class Status(val running: Boolean, val permitted: Boolean, val uid: Int?) {
        val label: String get() = if (!running) "Shizuku is not running" else "ADB shell (UID 2000)"
    }
    fun status(): Status = Status(false, false, null)
    suspend fun run(context: android.content.Context, id: String, command: String, cwd: String?, seconds: Int): JSONObject = JSONObject()
    suspend fun displayCreate(context: android.content.Context, width: Int, height: Int, dpi: Int): Int = 0
    suspend fun displayShot(context: android.content.Context, display: Int, maxEdge: Int = 1280): ByteArray = ByteArray(0)
    suspend fun displayStats(context: android.content.Context, display: Int): org.json.JSONObject = org.json.JSONObject()
    suspend fun displayList(context: android.content.Context): List<Int> = emptyList()
    suspend fun displayDestroy(context: android.content.Context, display: Int? = null) {}
}

data class TermuxResult(val exitCode: Int?, val stdout: String, val stderr: String, val error: String?, val stdoutTruncated: Boolean)

object TermuxRunner {
    suspend fun run(context: android.content.Context, command: String, workdir: String?, timeoutSec: Int): TermuxResult = TermuxResult(0, "", "", null, false)
}
