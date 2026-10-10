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

    override suspend fun displayStart(width: Int, height: Int, dpi: Int): Int = SystemAccess.displayCreate(context, width, height, dpi)

    override suspend fun displayStop() = SystemAccess.displayDestroy(context)

    override suspend fun displayShot(): com.aurora.agent.model.Attachment {
        val bytes = SystemAccess.displayShot(context)
        val f = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val dir = java.io.File(context.filesDir, "tool-images").apply { mkdirs() }
            java.io.File(dir, "background-" + newId() + ".jpg").apply { writeBytes(bytes) }
        }
        return com.aurora.agent.model.Attachment(newId(), android.net.Uri.fromFile(f).toString(), f.name, "image/jpeg", f.length(), com.aurora.agent.model.AttachmentKind.IMAGE)
    }

    override suspend fun termux(command: String, timeoutSec: Int): ShellOut {
        val r = TermuxRunner.run(context, command, null, timeoutSec)
        return ShellOut(r.exitCode, r.stdout, r.stderr, r.error, r.exitCode == 124, r.stdoutTruncated)
    }
}
