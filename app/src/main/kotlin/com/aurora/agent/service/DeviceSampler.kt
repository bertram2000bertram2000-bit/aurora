package com.aurora.agent.service

import android.app.ActivityManager
import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import java.io.File

/**
 * Reads the phone's current state for [Governor]. Each query is a quick local call and [Governor] reuses its
 * answer for a couple of seconds. Anything that can't be read counts as "unknown", which never throttles.
 */
class DeviceSampler(context: Context) {
    private val app = context.applicationContext
    private val power: PowerManager? = app.getSystemService(PowerManager::class.java)
    private val battery: BatteryManager? = app.getSystemService(BatteryManager::class.java)
    private val activity: ActivityManager? = app.getSystemService(ActivityManager::class.java)

    fun sample(): DeviceState {
        val thermal = runCatching { power?.currentThermalStatus ?: -1 }.getOrDefault(-1)
        val powerSave = runCatching { power?.isPowerSaveMode ?: false }.getOrDefault(false)
        val screenOn = runCatching { power?.isInteractive ?: true }.getOrDefault(true)
        val level = runCatching { battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1 }.getOrDefault(-1)
        val charging = runCatching { battery?.isCharging ?: false }.getOrDefault(false)
        val lowMemory = runCatching {
            val info = ActivityManager.MemoryInfo()
            activity?.getMemoryInfo(info)
            info.lowMemory
        }.getOrDefault(false)
        return DeviceState(
            cores = Runtime.getRuntime().availableProcessors(),
            thermal = thermal,
            powerSave = powerSave,
            // getIntProperty reports 0 or Integer.MIN_VALUE when the value is unavailable.
            batteryPercent = if (level in 1..100) level else -1,
            charging = charging,
            screenOn = screenOn,
            lowMemory = lowMemory,
            load1 = loadAverage(),
        )
    }

    /** Free memory in MB, or -1 when unknown. Used by the performance probe, not by the policy. */
    fun availableMemoryMb(): Long = runCatching {
        val info = ActivityManager.MemoryInfo()
        activity?.getMemoryInfo(info)
        info.availMem / (1024 * 1024)
    }.getOrDefault(-1L)

    companion object {
        /** The one-minute load average, or -1 when /proc/loadavg can't be read. */
        fun loadAverage(): Double = runCatching {
            File("/proc/loadavg").readText().trim().substringBefore(' ').toDouble()
        }.getOrDefault(-1.0)
    }
}
