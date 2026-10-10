package com.aurora.agent.tools

/*
 * The device_control tool's actions: switches and settings of the phone itself (Wi-Fi, brightness, rotation, volume, Do Not
 * Disturb, screen on/off, animations), stopping an app, and two read-outs. Pure Kotlin: it builds the shell text that Shizuku's
 * shell runs, and nothing the model supplies reaches a command except through a fixed list of words, a number in a fixed range
 * or a package name that matches a strict pattern. Tested on a computer (backend-tests/phone).
 */

/** How much a device_control action matters: reads run freely, effects follow the permission mode, network changes always ask. */
enum class ControlRisk { READ, EFFECT, NETWORK }

class ControlCommand(
    val action: String,
    /** Shell text for Android's shell (one command per line). */
    val command: String,
    val risk: ControlRisk,
    /** One line for the approval card and the result. */
    val describe: String,
    val timeoutSec: Int = 20,
)

object DeviceControl {
    val NAMES = listOf(
        "wifi", "bluetooth", "mobile_data", "airplane", "dnd", "brightness", "rotation", "stay_awake", "screen",
        "volume", "animations", "force_stop", "foreground", "screen_info",
    )

    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")

    /** Volume streams by name, with Android's stream numbers. */
    val STREAMS: Map<String, Int> = mapOf("call" to 0, "system" to 1, "ring" to 2, "music" to 3, "alarm" to 4, "notification" to 5)

    private val ROTATIONS = mapOf("portrait" to 0, "landscape" to 1, "reverse_portrait" to 2, "reverse_landscape" to 3)
    private val DND = mapOf("off" to "off", "priority" to "priority", "alarms" to "alarms", "total" to "none")

    /** on/off in the words a model is likely to use; null for anything else. */
    fun onOff(value: String?): Boolean? = when (value?.trim()?.lowercase()) {
        "on", "true", "enable", "enabled", "1", "yes" -> true
        "off", "false", "disable", "disabled", "0", "no" -> false
        else -> null
    }

    /** True when [pkg] is shaped like an Android package name (so it can't carry shell syntax). */
    fun isPackage(pkg: String): Boolean = PACKAGE.matches(pkg)

    /** [args] holds `value`, `package` and `stream`. Throws IllegalArgumentException with a sentence the model can act on. */
    fun build(action: String, args: Map<String, String>): ControlCommand {
        val value = args["value"]?.trim().orEmpty()
        fun need(what: String): Nothing = throw IllegalArgumentException("$action needs value = $what.")
        fun toggle(name: String, enable: String, disable: String, risk: ControlRisk, label: String): ControlCommand {
            val on = onOff(value) ?: need("on or off")
            return ControlCommand(name, if (on) enable else disable, risk, "$label ${if (on) "on" else "off"}")
        }
        return when (action.trim().lowercase()) {
            "wifi" -> toggle("wifi", "svc wifi enable", "svc wifi disable", ControlRisk.NETWORK, "Wi-Fi")
            "bluetooth" -> toggle("bluetooth", "svc bluetooth enable", "svc bluetooth disable", ControlRisk.EFFECT, "Bluetooth")
            "mobile_data" -> toggle("mobile_data", "svc data enable", "svc data disable", ControlRisk.NETWORK, "Mobile data")
            "airplane" -> toggle("airplane", "cmd connectivity airplane-mode enable", "cmd connectivity airplane-mode disable", ControlRisk.NETWORK, "Airplane mode")
            "stay_awake" -> toggle("stay_awake", "svc power stayon true", "svc power stayon false", ControlRisk.EFFECT, "Keep the screen on while charging:")
            "screen" -> {
                val on = onOff(value) ?: need("on or off")
                ControlCommand("screen", "input keyevent ${if (on) 224 else 223}", ControlRisk.EFFECT, "Screen ${if (on) "on" else "off"}")
            }
            "animations" -> {
                val on = onOff(value) ?: need("on (normal speed) or off (instant, faster for automation)")
                val v = if (on) "1" else "0"
                ControlCommand(
                    "animations",
                    listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale").joinToString("\n") { "settings put global $it $v" },
                    ControlRisk.EFFECT, "System animations ${if (on) "on" else "off"}",
                )
            }
            "dnd" -> {
                val mode = DND[value.lowercase()] ?: need("off, priority, alarms or total")
                ControlCommand("dnd", "cmd notification set_dnd $mode", ControlRisk.EFFECT, "Do Not Disturb: ${value.lowercase()}")
            }
            "brightness" -> {
                if (value.equals("auto", true)) {
                    ControlCommand("brightness", "settings put system screen_brightness_mode 1", ControlRisk.EFFECT, "Automatic brightness")
                } else {
                    val n = value.toIntOrNull()?.takeIf { it in 0..255 } ?: need("a number from 0 to 255, or auto")
                    ControlCommand("brightness", "settings put system screen_brightness_mode 0\nsettings put system screen_brightness $n", ControlRisk.EFFECT, "Brightness $n of 255")
                }
            }
            "rotation" -> {
                if (value.equals("auto", true)) {
                    ControlCommand("rotation", "settings put system accelerometer_rotation 1", ControlRisk.EFFECT, "Rotation: automatic")
                } else {
                    val r = ROTATIONS[value.lowercase()] ?: need("auto, portrait, landscape, reverse_portrait or reverse_landscape")
                    ControlCommand("rotation", "settings put system accelerometer_rotation 0\nsettings put system user_rotation $r", ControlRisk.EFFECT, "Rotation locked to ${value.lowercase()}")
                }
            }
            "volume" -> {
                val name = (args["stream"]?.trim()?.lowercase()).orEmpty().ifEmpty { "music" }
                val stream = STREAMS[name] ?: throw IllegalArgumentException("volume: stream must be one of ${STREAMS.keys.joinToString(", ")}.")
                if (value.isEmpty()) {
                    ControlCommand("volume", "cmd media_session volume --stream $stream --get", ControlRisk.READ, "Read the $name volume")
                } else {
                    val level = value.toIntOrNull()?.takeIf { it in 0..30 } ?: throw IllegalArgumentException("volume: value must be a level from 0 to 30 (phones have 7 to 25 steps), or empty to read it.")
                    ControlCommand("volume", "cmd media_session volume --stream $stream --set $level", ControlRisk.EFFECT, "Set the $name volume to $level")
                }
            }
            "force_stop" -> {
                val pkg = args["package"]?.trim().orEmpty()
                if (!isPackage(pkg)) throw IllegalArgumentException("force_stop needs package = a package name like com.example.app (find it with device_apps).")
                ControlCommand("force_stop", "am force-stop $pkg", ControlRisk.EFFECT, "Force-stop $pkg")
            }
            "foreground" -> ControlCommand(
                "foreground", "dumpsys activity activities | grep -m 3 -E 'topResumedActivity|mResumedActivity|ResumedActivity'",
                ControlRisk.READ, "Which app is in front", 25,
            )
            "screen_info" -> ControlCommand("screen_info", "wm size\nwm density\nsettings get system screen_brightness\nsettings get system accelerometer_rotation", ControlRisk.READ, "Screen size, density, brightness, rotation")
            "" -> throw IllegalArgumentException("device_control needs an action: ${NAMES.joinToString(", ")}.")
            else -> throw IllegalArgumentException("Unknown action \"$action\". Actions: ${NAMES.joinToString(", ")}.")
        }
    }
}
