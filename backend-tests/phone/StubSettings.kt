package com.aurora.agent.data

/** The three timeouts Tools.kt reads from the app's Settings. */
data class Settings(val toolTimeoutSec: Int = 90, val commandTimeoutSec: Int = 300, val maxTimeoutSec: Int = 1800)
