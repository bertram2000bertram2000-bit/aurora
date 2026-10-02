package com.aurora.agent.service

data class TermuxResult(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val error: String?,
    val stdoutTruncated: Boolean,
)

object TermuxRunner {
    const val HOME = "/data/data/com.termux/files/home"
    suspend fun run(context: android.content.Context, command: String, workdir: String?, timeoutSec: Int): TermuxResult =
        error("Termux only exists on the phone; tests pass their own ScriptRunner")
}
