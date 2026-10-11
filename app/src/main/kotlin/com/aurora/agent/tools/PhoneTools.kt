package com.aurora.agent.tools

import com.aurora.agent.data.Settings
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** What a shell command returned, from either shell. */
class ShellOut(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val error: String? = null,
    val timedOut: Boolean = false,
    val truncated: Boolean = false,
) {
    val ok: Boolean get() = error == null && exitCode == 0 && !timedOut
}

/** The two shells PhoneTools drives. The app's own implementation is [AndroidPhoneBackend]; tests use a scripted one. */
interface PhoneBackend {
    /** Null when the Shizuku shell can be used; otherwise why not, in a sentence for the user. */
    fun systemProblem(): String?

    /** Android's own shell (as the Shizuku user): input, uiautomator, am, monkey. */
    suspend fun system(command: String, timeoutSec: Int): ShellOut

    /** The Termux bash: Termux:API commands and package installs. */
    suspend fun termux(command: String, timeoutSec: Int): ShellOut

    /** This app's own package name, for "bring Aurora back" and to keep device_control from stopping Aurora. Null when unknown. */
    fun appPackage(): String? = null

    /** Opens one more invisible screen (up to four); returns its display number. Throws with a sentence when the phone refuses. */
    suspend fun displayStart(width: Int, height: Int, dpi: Int): Int = throw UnsupportedOperationException("This build can't create a background screen.")

    /** The newest picture of background screen [display], saved as a file for the chat. */
    suspend fun displayShot(display: Int, maxEdge: Int = 1600): com.aurora.agent.model.Attachment =
        throw UnsupportedOperationException("This build can't create a background screen.")

    /** Frames per second, brightness and change since the previous call; null when the bridge can't say. */
    suspend fun displayStats(display: Int): DisplayStats? = null

    /** The display numbers the bridge really has open; null when it can't tell. */
    suspend fun displayAlive(): List<Int>? = null

    /** Closes background screen [display], or every one when null. */
    suspend fun displayStop(display: Int? = null) {}

    /**
     * Width, height and dpi a new background screen gets when the agent doesn't say: the phone's own screen (portrait), so an
     * app on it looks and lays out the way it does on the phone. Tests keep the fixed 720x1280 at 240 dpi.
     */
    fun defaultScreen(): Triple<Int, Int, Int> = Triple(720, 1280, 240) // PhoneTools.BG_WIDTH, BG_HEIGHT, BG_DPI

    /** Changes background screen [display]'s size in place (the apps on it stay). */
    suspend fun displayResize(display: Int, width: Int, height: Int, dpi: Int): Unit =
        throw UnsupportedOperationException("This build can't resize a background screen.")

    /**
     * A finger on background screen [display] from (x1, y1) to (x2, y2) over [durationMs]: a tap when both points match. Throws
     * with the reason when it couldn't be sent. This default uses the `input` command; the app's backend sends it directly.
     */
    suspend fun displayTouch(display: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        val cmd = if (x1 == x2 && y1 == y2 && durationMs < 300) "input -d $display tap $x1 $y1"
        else "input -d $display swipe $x1 $y1 $x2 $y2 ${durationMs.coerceAtLeast(1)}"
        val r = system(cmd, 15)
        if (!r.ok) throw IllegalStateException((r.error ?: r.stderr.trim().ifEmpty { r.stdout.trim() }).ifEmpty { "input exited with ${r.exitCode}" }.take(300))
    }

    /**
     * True when [displayTouch] and [displayKey] reach a background screen directly (a Binder call per event, a real finger-down
     * time) rather than through the `input` command. screen_ui then sends its taps, swipes, scrolls and keys on background
     * screens that way: faster, and game engines that ignore a zero-length `input tap` see a proper press.
     */
    fun hasDirectInput(): Boolean = false

    /** One key press on background screen [display] (4 = back). Throws with the reason when it couldn't be sent. */
    suspend fun displayKey(display: Int, keyCode: Int) {
        val r = system("input -d $display keyevent $keyCode", 15)
        if (!r.ok) throw IllegalStateException((r.error ?: r.stderr.trim().ifEmpty { r.stdout.trim() }).ifEmpty { "input exited with ${r.exitCode}" }.take(300))
    }

    /** Wall-clock time, so the tests can control it. */
    fun now(): Long = System.currentTimeMillis()

    /** Waits; the tests skip the wait. */
    suspend fun pause(ms: Long) = delay(ms)
}

/**
 * Five tools that widen what the agent can reach: [screen_ui] (read and operate the screen as text, with touch input),
 * [background_display] (an invisible second screen: apps run on it while Aurora stays in front; screen_ui's `display` drives it),
 * [device_control] (Wi-Fi, brightness, rotation, volume, Do Not Disturb, screen on/off, stopping an app), [phone] (Termux:API:
 * notifications, sensors, torch, camera, clipboard, messages) and [ensure_tools] (the standard command-line toolbox with the
 * right Termux package names). They ask like the equivalent raw commands do, and the kinds of data that are personal always ask.
 */
class PhoneTools(
    private val backend: PhoneBackend,
    private val settings: () -> Settings,
) : ToolRuntime {

    private fun stringArray(description: String) =
        JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", description)

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "screen_ui",
            "Read and operate the phone's screen as text, through Shizuku (no screenshot needed). With no actions it returns the current " +
                "screen: every readable or tappable item with its kind, state and centre coordinates. `actions` runs steps in order in ONE call, " +
                "so several taps, typing and a final look cost one approval: " +
                "tap TEXT | tap X Y | tap id:NAME | tap desc:TEXT (end with \" #2\" for the 2nd match) · long (same, as long press) · " +
                "swipe X1 Y1 X2 Y2 [ms] · scroll down|up|left|right [times] · type TEXT (ASCII only) · " +
                "key back|home|recents|enter|delete|tab|paste|power|volume_up|volume_down|… or a key code · key notifications|quick_settings|collapse · " +
                "open_app PACKAGE · url https://… · wait SECONDS · wait_for TEXT [@SECONDS] · " +
                "touch input: hold X Y [ms] (finger stays down) · double_tap X Y · drag X1 Y1 X2 Y2 [ms] (press, hold, move: reorder a list, move an icon) · " +
                "touch down|move|up|cancel X Y (raw touch events, chain them for any one-finger path; each takes about 0.2 s, so keep gestures short) · " +
                "any X Y may be percentages of the screen, e.g. tap 50% 90% (use % on every number of that step) · " +
                "combo ctrl+a|ctrl+c|ctrl+v|alt+tab|… (keys pressed together) · clear (empties the focused text field) · aurora (brings Aurora back to the front). " +
                "No pinch or two-finger gestures: the phone's shell can't make them. With display=N every step runs on the background screen (see background_display) instead of the visible one, so apps work out of sight while Aurora stays in front; read tap spots off its pictures' pixel grid. It stops at the first step that fails and then returns the " +
                "screen as it is. After the steps it returns the new screen (look=false skips that). Prefer tapping by text: coordinates differ " +
                "between apps and phones. Secure screens (banking, password prompts) may show nothing.",
            schema(
                "actions" to stringArray("Steps, one per entry, e.g. [\"open_app com.android.settings\", \"wait 1\", \"tap Wi-Fi\"]. At most 40."),
                "display" to prop("integer", "Run on this display number: the one background_display start returned. Omit for the visible screen."),
                "look" to prop("boolean", "Return the screen after the steps. Default true."),
                "limit" to prop("integer", "Most items to list (default 250, max 600)."),
                "timeout_seconds" to prop("integer", "Time limit for the whole call."),
                required = emptyList(),
            ),
        ),
        ToolSpec(
            "background_display",
            "Invisible second screens for apps: an app runs, is played and tested on one while the user keeps looking at Aurora " +
                "(up to 4 at once, one per app; the user sees a live thumbnail of each in the chat and can tap it to watch). Actions:\n" +
                "start: opens a screen (width, height, dpi; default: the phone's own size, portrait; label); a landscape app turns it " +
                "to landscape after launch. With package it launches that app on it right away. Returns the display number N.\n" +
                "rotate: swaps screen N's width and height.\n" +
                "launch: starts an app on screen N: package; optional activity; apk (an APK file in shared storage to install first, " +
                "e.g. one you just built); restart (stop it first, default true); clear_data (wipe its data first, default false). Waits " +
                "for its first frames and returns a picture and a health line.\n" +
                "look: a picture of screen N; frames 2-6 with interval_ms takes a burst, to see motion (an animation, a game running).\n" +
                "check: playtest health of the app on screen N: still running, crashes and ANRs since launch with their stack trace, " +
                "error log lines, frames per second, frozen or blank screen; perf=true adds frame jank (gfxinfo) and memory.\n" +
                "logcat: the app's log since launch (lines, level V/D/I/W/E, grep).\n" +
                "fuzz: random taps and swipes (and back presses if kinds has back) on screen N to shake out crashes: count, seed, " +
                "throttle_ms; ends with a check.\n" +
                "list (or status): every open screen with its app and frame rate.\n" +
                "stop: closes screen N, or every screen with all=true, and the apps on them.\n" +
                "Operate the app with screen_ui display=N (tap, type, swipe, key, wait_for). To test several apps, open one screen per " +
                "app and go through them in turn. Reading the text of a background screen doesn't work on every phone; pictures always do. " +
                "Some apps refuse a second screen. Screens close when the Shizuku bridge restarts. Needs Shizuku.",
            schema(
                "action" to prop("string", "start, launch, look, check, logcat, fuzz, rotate, list, status or stop."),
                "display" to prop("integer", "The screen's number (from start). May be left out when exactly one screen is open."),
                "package" to prop("string", "App package, e.g. com.example.game (start, launch; check/logcat default to the app launched there)."),
                "activity" to prop("string", "launch: activity to start instead of the launcher one, e.g. .DebugActivity or com.example/.Main."),
                "apk" to prop("string", "launch: APK to install first, a path in shared storage (/sdcard/... or ~/Download/...)."),
                "restart" to prop("boolean", "launch: force-stop the app before starting it. Default true."),
                "clear_data" to prop("boolean", "launch: wipe the app's data first (a fresh install state). Default false."),
                "label" to prop("string", "start: a short name shown on the screen's thumbnail."),
                "width" to prop("integer", "start: pixels (200-4000). Default: the phone's."),
                "height" to prop("integer", "start: pixels (200-4000). Default: the phone's."),
                "dpi" to prop("integer", "start: density (80-800). Default: the phone's."),
                "frames" to prop("integer", "look: pictures in a burst, 1-6. Default 1."),
                "interval_ms" to prop("integer", "look: time between burst pictures, 100-5000. Default 500."),
                "perf" to prop("boolean", "check: add frame jank and memory figures. Default false."),
                "lines" to prop("integer", "logcat: most lines, 10-1000. Default 120."),
                "level" to prop("string", "logcat: lowest level, V, D, I, W, E or F. Default I."),
                "grep" to prop("string", "logcat: only lines containing this text (case ignored)."),
                "count" to prop("integer", "fuzz: number of random events, 1-2000. Default 80."),
                "seed" to prop("integer", "fuzz: random seed, to repeat a run exactly. Default: a new one (reported)."),
                "throttle_ms" to prop("integer", "fuzz: pause between events, 30-2000. Default 150."),
                "kinds" to stringArray("fuzz: event kinds from tap, swipe, long, back. Default [\"tap\",\"swipe\"]."),
                "all" to prop("boolean", "stop: close every background screen."),
                "run_in_background" to prop("boolean", "Run as a background job (a long fuzz while you test another app); collect it with job_output."),
                required = listOf("action"),
            ),
        ),
        ToolSpec(
            "device_control",
            "Control the phone itself through Shizuku. Actions (value in brackets): wifi, bluetooth, mobile_data, airplane (on|off) · " +
                "dnd (off|priority|alarms|total) · brightness (0-255 or auto) · rotation (auto|portrait|landscape|reverse_portrait|reverse_landscape) · " +
                "stay_awake (on|off: screen stays on while charging) · screen (on|off) · volume (stream = music|ring|alarm|notification|system|call, value = level; " +
                "no value reads it) · animations (off makes screen_ui steps faster and steadier; on restores) · force_stop (package) · " +
                "foreground (which app is in front) · screen_info (size, density, brightness, rotation). " +
                "Turning Wi-Fi, mobile data or airplane mode on or off always asks the user, because it can cut Aurora off from the model.",
            schema(
                "action" to prop("string", "One of: " + DeviceControl.NAMES.joinToString(", ") + "."),
                "value" to prop("string", "on/off, a level, a mode or a number, depending on the action."),
                "stream" to prop("string", "Volume stream for the volume action (default music)."),
                "package" to prop("string", "Package name for force_stop, e.g. com.example.app."),
                required = listOf("action"),
            ),
        ),
        ToolSpec(
            "phone",
            "Phone functions through Termux:API. Actions: battery, wifi, volume, sensors (value = sensor name; none lists them), " +
                "notify (title, text), toast (text), vibrate (value = ms), speak (text), torch (value = on|off), brightness (value = 0-255 or auto), " +
                "volume_set (title = music|ring|alarm|notification|system|call, value = level), clipboard_get, clipboard_set (text), " +
                "photo (value = camera 0 back or 1 front, path = where to save), contacts, sms_list and call_log (value = how many), " +
                "sms_send (title = phone number, text), media_scan (path: makes a file show up in Gallery and music apps). " +
                "Reading personal data, taking photos and sending messages always ask the user. Needs the termux-api package " +
                "(ensure_tools installs it) and the Termux:API Android app.",
            schema(
                "action" to prop("string", "One of: " + PhoneActions.NAMES.joinToString(", ") + "."),
                "text" to prop("string", "Message, notification body or text to speak or copy."),
                "title" to prop("string", "Notification title, SMS number or volume stream, depending on the action."),
                "value" to prop("string", "A number or setting for the action (see the description)."),
                "path" to prop("string", "File path for photo and media_scan: absolute, or starting with ~/ (shared storage is ~/storage/shared)."),
                required = listOf("action"),
            ),
        ),
        ToolSpec(
            "ensure_tools",
            "Check which standard command-line tools are installed in Termux and, with install=true, install the missing ones with the right " +
                "package names. Tools: " + Toolbox.IDS.joinToString(", ") + ", or all. Use it when a command fails with \"not found\" " +
                "(node, ffmpeg, convert, tesseract, pdftotext, termux-battery-status …) instead of guessing package names. " +
                "Without install it only checks. Installing asks for approval and can take minutes: name a few tools at a time.",
            schema(
                "tools" to stringArray("Tool ids from the list above, or [\"all\"]. Default: all."),
                "install" to prop("boolean", "Install what is missing. Default false (check only)."),
                "timeout_seconds" to prop("integer", "Time limit for the whole call."),
                required = emptyList(),
            ),
        ),
    )

    // ---------------------------------------------------------------- permissions

    override fun gate(call: ModelEvent.ToolCall, mode: PermissionMode): GateDecision? {
        val a = args(call)
        return when (call.name) {
            // On a hidden screen Aurora opened, operating the app is part of a playtest: Auto-edit runs it like an ordinary command.
            "screen_ui" -> GateDecision(if (a.has("display") && !a.isNull("display") && mode == PermissionMode.AUTO_EDIT) Gate.ALLOW else gateFor(ToolKind.EXEC, mode))
            "background_display" -> GateDecision(backgroundGate(a, mode))
            "device_control" -> {
                val c = runCatching { DeviceControl.build(a.optString("action"), controlArgs(a)) }.getOrNull()
                    ?: return GateDecision(Gate.ALLOW) // refused with its own message when it executes
                when (c.risk) {
                    ControlRisk.READ -> GateDecision(Gate.ALLOW)
                    ControlRisk.EFFECT -> GateDecision(gateFor(ToolKind.EXEC, mode))
                    ControlRisk.NETWORK -> if (mode == PermissionMode.READ_ONLY) GateDecision(Gate.BLOCK, "Read-only mode doesn't allow this") else GateDecision(Gate.ASK)
                }
            }
            "ensure_tools" -> if (a.optBoolean("install", false)) GateDecision(gateFor(ToolKind.EXEC, mode)) else GateDecision(Gate.ALLOW)
            "phone" -> {
                val c = runCatching { PhoneActions.build(a.optString("action"), textArgs(a)) }.getOrNull()
                    ?: return GateDecision(Gate.ALLOW) // refused with its own message when it executes
                gateForRisk(c.risk, mode)
            }
            else -> null
        }
    }

    /**
     * Looking, checking and reading the log only observe a screen Aurora opened: never asked. Opening, closing, launching an
     * app and fuzzing it run freely in Auto-edit like ordinary commands. Installing an APK or wiping an app's data follows the
     * command rules (asks unless Full auto).
     */
    private fun backgroundGate(a: JSONObject, mode: PermissionMode): Gate = when (a.optString("action").trim().lowercase()) {
        "status", "list", "look", "check", "logcat" -> Gate.ALLOW
        "launch", "start" -> if (a.optString("apk").isNotBlank() || a.optBoolean("clear_data", false)) gateFor(ToolKind.EXEC, mode)
            else if (mode == PermissionMode.AUTO_EDIT) Gate.ALLOW else gateFor(ToolKind.EXEC, mode)
        else -> if (mode == PermissionMode.AUTO_EDIT) Gate.ALLOW else gateFor(ToolKind.EXEC, mode)
    }

    private fun gateForRisk(risk: PhoneRisk, mode: PermissionMode): GateDecision = when (risk) {
        PhoneRisk.READ -> GateDecision(Gate.ALLOW)
        PhoneRisk.EFFECT -> GateDecision(gateFor(ToolKind.WRITE, mode))
        PhoneRisk.PRIVATE -> GateDecision(Gate.ASK)
        PhoneRisk.PRIVATE_WRITE, PhoneRisk.SEND ->
            if (mode == PermissionMode.READ_ONLY) GateDecision(Gate.BLOCK, "Read-only mode doesn't allow this") else GateDecision(Gate.ASK)
    }

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val a = args(call)
        return when (call.name) {
            "screen_ui" -> {
                val steps = strings(a.optJSONArray("actions"))
                if (steps.isEmpty()) "Reading the screen" else "Screen: " + steps.first().take(50) + if (steps.size > 1) " (+${steps.size - 1} more)" else ""
            }
            "phone" -> "Phone: " + a.optString("action")
            "background_display" -> {
                val act = a.optString("action").ifBlank { "?" }
                val pkg = a.optString("package").takeIf { it.isNotBlank() }?.let { " $it" } ?: ""
                val n = if (a.has("display")) " ${a.optInt("display")}" else ""
                when (act) {
                    "launch" -> "Launching$pkg on screen$n"
                    "check" -> "Checking screen$n"
                    "fuzz" -> "Fuzzing screen$n (${a.optInt("count", FUZZ_DEFAULT)} events)"
                    else -> "Background screen$n: $act"
                }
            }
            "device_control" -> "Phone: " + (runCatching { DeviceControl.build(a.optString("action"), controlArgs(a)).describe }.getOrNull() ?: a.optString("action"))
            else -> if (a.optBoolean("install", false)) "Installing tools" else "Checking tools"
        }
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> {
        val a = args(call)
        return when (call.name) {
            "screen_ui" -> {
                val steps = strings(a.optJSONArray("actions"))
                if (steps.isEmpty()) listOf(DiffLine(DiffLine.Kind.GAP, "Reads the names, texts and positions of what is on the screen (Shizuku)"))
                else listOf(DiffLine(DiffLine.Kind.GAP, "Operates the screen through Shizuku, in this order:")) + steps.map { DiffLine(DiffLine.Kind.ADD, it) }
            }
            "background_display" -> {
                val pkg = a.optString("package")
                val apk = a.optString("apk")
                val lines = ArrayList<DiffLine>()
                when (a.optString("action").trim().lowercase()) {
                    "start" -> {
                        lines += DiffLine(DiffLine.Kind.GAP, "Opens an invisible second screen (Shizuku); apps can then run on it out of sight")
                        val (dw, dh, _) = backend.defaultScreen()
                        lines += DiffLine(DiffLine.Kind.ADD, "${a.optInt("width", dw)}x${a.optInt("height", dh)}")
                    }
                    "launch" -> lines += DiffLine(DiffLine.Kind.GAP, "Starts an app on a background screen")
                    "stop" -> lines += DiffLine(DiffLine.Kind.GAP, if (a.optBoolean("all", false)) "Closes every background screen and the apps on them" else "Closes the background screen and the apps on it")
                    "fuzz" -> lines += DiffLine(DiffLine.Kind.GAP, "Sends ${a.optInt("count", FUZZ_DEFAULT)} random taps and swipes to the app on a background screen, then checks it for crashes")
                    else -> lines += DiffLine(DiffLine.Kind.GAP, "Looks at a background screen")
                }
                if (pkg.isNotBlank()) lines += DiffLine(DiffLine.Kind.ADD, "App: $pkg")
                if (apk.isNotBlank()) lines += DiffLine(DiffLine.Kind.ADD, "Installs (pm install -r): $apk")
                if (a.optBoolean("clear_data", false)) lines += DiffLine(DiffLine.Kind.REMOVE, "Wipes the app's data first (pm clear)")
                lines
            }
            "device_control" -> {
                val c = runCatching { DeviceControl.build(a.optString("action"), controlArgs(a)) }
                c.getOrNull()?.let { listOf(DiffLine(DiffLine.Kind.GAP, "Phone setting (Shizuku)"), DiffLine(DiffLine.Kind.ADD, it.describe)) }
                    ?: listOf(DiffLine(DiffLine.Kind.GAP, c.exceptionOrNull()?.message ?: "Invalid call"))
            }
            "phone" -> {
                val c = runCatching { PhoneActions.build(a.optString("action"), textArgs(a)) }
                c.getOrNull()?.let { listOf(DiffLine(DiffLine.Kind.GAP, "Termux:API"), DiffLine(DiffLine.Kind.ADD, it.describe)) }
                    ?: listOf(DiffLine(DiffLine.Kind.GAP, c.exceptionOrNull()?.message ?: "Invalid call"))
            }
            else -> runCatching { Toolbox.select(strings(a.optJSONArray("tools"))) }.fold(
                { entries -> listOf(DiffLine(DiffLine.Kind.GAP, "Installs in Termux whatever of these is missing:")) + entries.map { DiffLine(DiffLine.Kind.ADD, it.install) } },
                { listOf(DiffLine(DiffLine.Kind.GAP, it.message ?: "Invalid call")) },
            )
        }
    }

    override suspend fun undo(undoId: String): String = "Nothing to undo."

    // ---------------------------------------------------------------- running

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult = try {
        when (call.name) {
            "screen_ui" -> screen(call)
            "device_control" -> control(call)
            "background_display" -> background(call)
            "phone" -> phone(call)
            "ensure_tools" -> ensure(call)
            else -> throw ToolError("Unknown tool \"${call.name}\".")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ToolError) {
        ToolResult(output = "Error: ${e.message}", isError = true, summary = e.message?.take(80) ?: "Failed")
    } catch (e: Exception) {
        ToolResult(output = "Error: ${e.message ?: e.javaClass.simpleName}", isError = true, summary = "Failed")
    }

    // ---- phone

    private suspend fun phone(call: ModelEvent.ToolCall): ToolResult {
        val a = args(call)
        val c = try { PhoneActions.build(a.optString("action"), textArgs(a)) } catch (e: IllegalArgumentException) { throw ToolError(e.message ?: "Invalid call") }
        val r = backend.termux(PhoneActions.wrap(c), c.timeoutSec + 15)
        r.error?.let { throw ToolError(it) }
        PhoneActions.missingApiHint(r.exitCode, r.stderr)?.let { if (!r.ok) return ToolResult(output = "Error: $it", isError = true, summary = "Termux:API unavailable") }
        val out = r.stdout.trim()
        val shown = if (out.length > OUTPUT_LIMIT) out.take(OUTPUT_LIMIT) + "\n… (${out.length - OUTPUT_LIMIT} more characters not shown)" else out
        if (!r.ok) {
            return ToolResult(
                output = "exit code: ${r.exitCode ?: "unknown"}\n" + shown + (if (r.stderr.isNotBlank()) "\n--- stderr ---\n" + r.stderr.trim() else ""),
                isError = true, summary = "Phone ${a.optString("action")} failed",
            )
        }
        return ToolResult(output = shown.ifEmpty { "Done: ${c.describe}." }, summary = c.describe.take(80))
    }

    // ---- background_display

    /** The open background screens, shared with every chat and with the live preview (one registry per backend). */
    private val screens: BackgroundScreens get() = BackgroundScreens.of(backend)

    private suspend fun background(call: ModelEvent.ToolCall): ToolResult {
        val a = args(call)
        val action = a.optString("action").trim().lowercase()
        if (action != "status" && action != "list") backend.systemProblem()?.let { throw ToolError(it) }
        return when (action) {
            "start" -> bgStart(a)
            "launch" -> bgLaunch(screenArg(a), a)
            "look" -> bgLook(screenArg(a), a)
            "check" -> bgCheck(screenArg(a), a)
            "logcat" -> bgLogcat(screenArg(a), a)
            "fuzz" -> bgFuzz(screenArg(a), a)
            "rotate" -> bgRotate(screenArg(a))
            "status", "list" -> bgList()
            "stop" -> bgStop(a)
            else -> throw ToolError("action must be start, launch, look, check, logcat, fuzz, rotate, list, status or stop.")
        }
    }

    /** The screen a call means: its display argument, or the only open screen. */
    private suspend fun screenArg(a: JSONObject): BgScreen {
        prune()
        val open = screens.open.value
        if (a.has("display") && !a.isNull("display")) {
            val n = a.optInt("display", -1)
            return open.firstOrNull { it.id == n }
                ?: throw ToolError("Background screen $n isn't open" + if (open.isEmpty()) ". Start one with action start." else ". Open: " + open.joinToString { "${it.id}" + (it.pkg?.let { p -> " ($p)" } ?: "") } + ".")
        }
        return when (open.size) {
            0 -> throw ToolError("No background screen is open. Start one with action start.")
            1 -> open.first()
            else -> throw ToolError("${open.size} background screens are open (" + open.joinToString { "${it.id}" + (it.pkg?.let { p -> " $p" } ?: "") } + "); say which with display.")
        }
    }

    /** Forgets screens the bridge no longer has (it closes them all when it restarts). */
    private suspend fun prune() {
        if (screens.open.value.isEmpty()) return
        backend.displayAlive()?.let { alive -> screens.retain(alive) }
    }

    private suspend fun bgStart(a: JSONObject): ToolResult {
        val (dw, dh, ddpi) = backend.defaultScreen()
        val w = a.optInt("width", dw)
        val h = a.optInt("height", dh)
        val dpi = a.optInt("dpi", ddpi)
        if (w !in 200..4000 || h !in 200..4000 || dpi !in 80..800) throw ToolError("Size must be 200 to 4000 pixels and 80 to 800 dpi.")
        prune()
        if (screens.open.value.size >= BackgroundScreens.MAX) {
            throw ToolError("${BackgroundScreens.MAX} background screens are already open (" + screens.open.value.joinToString { "${it.id}" } + "). Stop one first, or launch the next app on one of them.")
        }
        // Non-resizable apps stay on a second screen only with this developer setting; the old value is put back when the last screen closes.
        if (screens.savedResizable == null) {
            val old = backend.system("settings get global force_resizable_activities", 10)
            screens.savedResizable = old.stdout.trim().ifEmpty { "null" }
        }
        backend.system("settings put global force_resizable_activities 1", 10)
        val id = try { backend.displayStart(w, h, dpi) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            if (screens.open.value.isEmpty()) restoreResizable()
            throw ToolError("Couldn't open a background screen: ${e.message ?: e.javaClass.simpleName}. This needs Android's virtual displays through Shizuku and some phones don't allow it; the visible screen still works with screen_ui.")
        }
        val label = a.optString("label").trim().take(40).ifEmpty { a.optString("package").substringAfterLast('.').ifEmpty { "Screen $id" } }
        screens.add(BgScreen(id, w, h, dpi, label, backend.now()))
        val opened = "Background screen $id is open (${w}x$h). Run apps on it with screen_ui display=$id (for example actions [\"open_app com.android.settings\"]) or background_display launch; the user keeps seeing Aurora and a live thumbnail of it. " +
            "background_display look shows what is on it, check tests the app's health, stop closes it."
        val pkg = a.optString("package").trim()
        if (pkg.isEmpty()) return ToolResult(output = opened, summary = "Background screen $id open")
        val launched = bgLaunch(screens.get(id)!!, a)
        return launched.copy(output = opened + "\n\n" + launched.output, summary = "Screen $id: " + launched.summary)
    }

    private suspend fun bgLaunch(screen: BgScreen, a: JSONObject): ToolResult {
        val pkg = a.optString("package").trim().ifEmpty { screen.pkg.orEmpty() }
        if (pkg.isEmpty()) throw ToolError("launch needs package (the app's package name; device_apps lists them).")
        if (!PACKAGE.matches(pkg)) throw ToolError("\"$pkg\" isn't a package name.")
        val log = ArrayList<String>()
        val apk = a.optString("apk").trim()
        if (apk.isNotEmpty()) {
            val path = sharedPath(apk)
            val r = backend.system("pm install -r -t " + ScreenScript.quote(path), 180)
            val text = (r.stdout + "\n" + r.stderr).trim()
            if (!r.ok || !text.contains("Success")) throw ToolError("Installing $path failed: " + text.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty().take(300).ifEmpty { shellProblem(r) })
            log += "Installed $path."
        }
        if (a.optBoolean("clear_data", false)) {
            val r = backend.system("pm clear $pkg", 30)
            if (!r.ok || !r.stdout.contains("Success")) throw ToolError("Couldn't clear $pkg's data: " + (r.stdout + r.stderr).trim().take(200))
            log += "Cleared its data."
        }
        if (a.optBoolean("restart", true)) backend.system("am force-stop $pkg", 15)
        val component = component(pkg, a.optString("activity").trim())
        val since = backend.now()
        val start = if (component != null) "am start --display ${screen.id} -W -n $component" else ScreenScript.openAppOn(pkg, screen.id)
        val r = backend.system(start, 40)
        val text = (r.stdout + "\n" + r.stderr).trim()
        if (!r.ok || text.contains("Error:") || text.contains("Exception") || text.contains("No activities found")) {
            throw ToolError("Couldn't start $pkg on screen ${screen.id}: " + text.lineSequence().firstOrNull { it.contains("Error") || it.contains("Exception") }.orEmpty().ifEmpty { text.take(200) } +
                ". Check the package with device_apps; an app without a launcher screen needs activity.")
        }
        screens.update(screen.id) { it.copy(pkg = pkg, launchedAt = since, label = if (it.label.startsWith("Screen ")) pkg.substringAfterLast('.') else it.label) }
        log += "Started ${component ?: pkg} on screen ${screen.id}" + (Regex("TotalTime: (\\d+)").find(text)?.let { " (launch took ${it.groupValues[1]} ms)" } ?: "") + "."
        // Wait for its first frames (up to 6 s), so the picture shows the app rather than an empty screen.
        val first = backend.displayStats(screen.id)
        var drawn = false
        repeat(12) {
            if (drawn) return@repeat
            backend.pause(500)
            val st = backend.displayStats(screen.id) ?: return@repeat
            if (first == null || st.frames > first.frames + 1) drawn = true
        }
        turnIfLandscape(screens.get(screen.id) ?: screen)?.let { log += it }
        val alive = backend.system("pidof $pkg", 10).stdout.trim()
        log += if (alive.isEmpty()) "WARNING: its process isn't running any more; it may have crashed at start (action check shows why)." else "Running (pid ${alive.substringBefore(' ')})."
        log += "If the picture still shows the app as a strip with black around it, call background_display rotate."
        if (!drawn) log += "No new frames yet: the screen may still be loading, or the app doesn't draw on a second screen."
        val pic = runCatching { backend.displayShot(screen.id) }.getOrNull()
        return ToolResult(
            output = log.joinToString("\n") + "\nNext: screen_ui display=${screen.id} to play it, check for its health, look for pictures.",
            isError = alive.isEmpty(),
            summary = if (alive.isEmpty()) "$pkg stopped right after start" else "$pkg running on screen ${screen.id}",
            images = listOfNotNull(pic),
        )
    }

    /** The launcher activity of [pkg] (or [activity] made absolute), as pkg/class; null when it can't be resolved. */
    private suspend fun component(pkg: String, activity: String): String? {
        if (activity.isNotEmpty()) {
            if (!Regex("^[A-Za-z0-9_.$/]+$").matches(activity)) throw ToolError("\"$activity\" isn't an activity name.")
            return when {
                activity.contains('/') -> activity
                activity.startsWith(".") -> "$pkg/$activity"
                else -> "$pkg/$activity"
            }
        }
        val r = backend.system("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $pkg", 15)
        return r.stdout.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("$pkg/") }
    }

    /** A path the shell user can read: shared storage. Termux's private folder is not readable by Android's shell. */
    private fun sharedPath(p: String): String {
        val path = when {
            p.startsWith("~/storage/shared/") -> "/sdcard/" + p.removePrefix("~/storage/shared/")
            p.startsWith("~/") -> "/sdcard/" + p.removePrefix("~/")
            else -> p
        }
        if (path.startsWith("/data/data/com.termux") || path.startsWith("/data/user/0/com.termux")) {
            throw ToolError("Android's shell can't read Termux's private folder. Copy the APK to shared storage first (cp FILE ~/storage/downloads/) and pass that path.")
        }
        if (!path.startsWith("/")) throw ToolError("apk must be an absolute path in shared storage, like /sdcard/Download/app.apk.")
        if (!path.endsWith(".apk", ignoreCase = true)) throw ToolError("apk must be an .apk file.")
        return path
    }

    /**
     * A portrait screen showing the app letterboxed (full width, black above and below, in two measurements half a second apart)
     * is turned into a landscape one, so a landscape game fills the screen at a usable size. Returns the log line, or null.
     */
    private suspend fun turnIfLandscape(screen: BgScreen): String? {
        if (screen.width >= screen.height) return null
        backend.displayStats(screen.id)
        backend.pause(500)
        val first = backend.displayStats(screen.id) ?: return null
        if (!first.looksLetterboxedLandscape) return null
        backend.pause(500)
        val second = backend.displayStats(screen.id) ?: return null
        if (!second.looksLetterboxedLandscape) return null
        return try {
            rotate(screen)
            "The app runs in landscape, so screen ${screen.id} was turned to ${screen.height}x${screen.width}."
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            "The app runs in landscape, but the screen couldn't be turned (${e.message ?: e.javaClass.simpleName}); use background_display rotate or start a ${screen.height}x${screen.width} screen."
        }
    }

    private suspend fun rotate(screen: BgScreen) {
        backend.displayResize(screen.id, screen.height, screen.width, screen.dpi)
        screens.update(screen.id) { it.copy(width = screen.height, height = screen.width) }
        // Give the app a moment to lay itself out for the new size.
        backend.pause(800)
    }

    private suspend fun bgRotate(screen: BgScreen): ToolResult {
        try { rotate(screen) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw ToolError("Couldn't turn screen ${screen.id}: ${e.message ?: e.javaClass.simpleName}. Stop it and start one with width and height swapped.")
        }
        val pic = runCatching { backend.displayShot(screen.id) }.getOrNull()
        return ToolResult(
            output = "Screen ${screen.id} is now ${screen.height}x${screen.width}. Coordinates for screen_ui display=${screen.id} use the new size.",
            summary = "Screen ${screen.id} turned to ${screen.height}x${screen.width}",
            images = listOfNotNull(pic),
        )
    }

    private suspend fun bgLook(screen: BgScreen, a: JSONObject): ToolResult {
        val n = a.optInt("frames", 1).coerceIn(1, 6)
        val gap = a.optInt("interval_ms", 500).coerceIn(100, 5000).toLong()
        val pics = ArrayList<com.aurora.agent.model.Attachment>()
        val edge = if (n > 2) 960 else 1600
        for (i in 0 until n) {
            if (i > 0) backend.pause(gap)
            pics += try { backend.displayShot(screen.id, edge) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                throw ToolError("Couldn't capture background screen ${screen.id}: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        val st = backend.displayStats(screen.id)
        val what = screen.pkg?.let { " ($it)" } ?: ""
        val text = if (n == 1) "Background screen ${screen.id}$what right now." else "Background screen ${screen.id}$what: $n pictures ${gap} ms apart, oldest first."
        return ToolResult(
            output = text + " " + gridNote(screen) + (st?.let { " " + motion(it) } ?: ""),
            summary = if (n == 1) "Background screen picture" else "$n pictures of screen ${screen.id}",
            images = pics,
        )
    }

    /** How to read coordinates off a background screen's pictures. */
    private fun gridNote(s: BgScreen) = "The magenta grid on the pictures is labelled in the screen's real pixels (${s.width}x${s.height}): " +
        "read x along the top and y down the left, and use those numbers as they are in screen_ui display=${s.id}."

    /** "Drawing 58 frames/s, the picture changes." and the like. */
    private fun motion(s: DisplayStats): String = buildString {
        append("Drawing ").append(fmt1(s.fps)).append(" frames/s")
        if (s.changedPercent >= 0) append(if (s.changedPercent == 0) ", the picture didn't change" else ", ${s.changedPercent}% of the picture changed")
        append(" since the last measurement.")
        if (s.blank) append(" The screen is black.") else if (s.flat) append(" The screen is one flat colour.")
    }

    private fun fmt1(d: Double) = String.format(java.util.Locale.US, "%.1f", d)

    private suspend fun bgCheck(screen: BgScreen, a: JSONObject): ToolResult {
        val pkg = a.optString("package").trim().ifEmpty { screen.pkg.orEmpty() }
        if (pkg.isEmpty()) throw ToolError("No app is known on screen ${screen.id}. Pass package, or launch it with action launch.")
        if (!PACKAGE.matches(pkg)) throw ToolError("\"$pkg\" isn't a package name.")
        val since = (screen.launchedAt ?: screen.openedAt) - 2000
        val report = health(screen, pkg, since, a.optBoolean("perf", false))
        val pic = runCatching { backend.displayShot(screen.id) }.getOrNull()
        return ToolResult(output = report.text, isError = report.bad, summary = report.summary, images = listOfNotNull(pic))
    }

    private class Health(val text: String, val bad: Boolean, val summary: String)

    /** Everything a playtest wants to know in one shell call plus two frame measurements a second apart. */
    private suspend fun health(screen: BgScreen, pkg: String, since: Long, perf: Boolean): Health {
        val t = sinceArg(since)
        val script = buildString {
            append("echo @@PID; pidof $pkg\n")
            append("echo @@CRASH; logcat -d -b crash -v time -T $t 2>/dev/null | tail -n 600\n")
            append("echo @@EVENTS; logcat -d -b events -v time -T $t 2>/dev/null | grep -E 'am_anr|am_crash|am_proc_died|am_kill' | grep -F $pkg | tail -n 12\n")
            append("echo @@ERR; p=\$(pidof $pkg | cut -d' ' -f1); if [ -n \"\$p\" ]; then logcat -d -v time -T $t --pid=\$p '*:E' 2>/dev/null | tail -n 30; fi\n")
            if (perf) {
                append("echo @@GFX; dumpsys gfxinfo $pkg 2>/dev/null | grep -E 'Total frames rendered|Janky frames|50th percentile|90th percentile|99th percentile|Number Slow|Number Frozen|Number High input latency' | head -n 12\n")
                append("echo @@MEM; dumpsys meminfo $pkg 2>/dev/null | grep -E 'TOTAL PSS|TOTAL RSS|TOTAL:|Native Heap|Java Heap|Graphics' | head -n 8\n")
            }
            append("echo @@END")
        }
        val before = backend.displayStats(screen.id)
        val r = backend.system(script, 40)
        backend.pause(1000)
        val after = backend.displayStats(screen.id)
        val sec = sections(r.stdout)
        val pid = sec["PID"].orEmpty().trim()
        val crashLines = crashFor(sec["CRASH"].orEmpty(), pkg)
        val events = sec["EVENTS"].orEmpty().trim()
        val errors = sec["ERR"].orEmpty().trim()
        val anr = events.lines().any { it.contains("am_anr") }
        val crashed = crashLines.isNotEmpty() || events.lines().any { it.contains("am_crash") }
        val out = StringBuilder()
        out.append("Playtest check of $pkg on screen ${screen.id}, since ${if (screen.launchedAt != null) "launch" else "the screen opened"}:\n")
        out.append(if (pid.isNotEmpty()) "- Process: running (pid ${pid.substringBefore(' ')})\n" else "- Process: NOT RUNNING — the app has exited or crashed\n")
        out.append(if (crashed) "- Crash: YES\n" else "- Crash: none\n")
        out.append(if (anr) "- ANR (app not responding): YES\n" else "- ANR: none\n")
        if (after != null) {
            out.append("- Screen: ").append(fmt1(after.fps)).append(" frames/s over the last second")
            val change = after.changedPercent
            if (change >= 0) out.append(", ").append(if (change == 0) "no change in the picture" else "$change% of the picture changed")
            if (after.blank) out.append(", BLACK SCREEN") else if (after.flat) out.append(", one flat colour")
            if (after.lastFrameMsAgo >= 0) out.append(", last frame ${after.lastFrameMsAgo / 1000.0} s ago")
            out.append('\n')
            if (before != null && after.frames == before.frames && pid.isNotEmpty() && !after.blank) {
                out.append("  (Nothing was drawn while checking: fine for a still menu, a sign of a freeze if the app should be animating.)\n")
            }
        }
        if (crashLines.isNotEmpty()) out.append("\nCrash log:\n").append(crashLines.joinToString("\n")).append('\n')
        if (events.isNotEmpty()) out.append("\nSystem events:\n").append(events).append('\n')
        if (errors.isNotEmpty()) out.append("\nError log lines (newest last):\n").append(errors.take(6000)).append('\n')
        if (perf) {
            sec["GFX"]?.trim()?.takeIf { it.isNotEmpty() }?.let { out.append("\nFrame timing (gfxinfo; empty for games that draw with OpenGL/Vulkan directly):\n").append(it).append('\n') }
            sec["MEM"]?.trim()?.takeIf { it.isNotEmpty() }?.let { out.append("\nMemory:\n").append(it).append('\n') }
        }
        val bad = pid.isEmpty() || crashed || anr || (after?.blank == true)
        val summary = when {
            crashed -> "$pkg crashed"
            anr -> "$pkg stopped responding"
            pid.isEmpty() -> "$pkg isn't running"
            after?.blank == true -> "$pkg shows a black screen"
            else -> "$pkg OK" + (after?.let { " · ${fmt1(it.fps)} fps" } ?: "")
        }
        return Health(out.toString().trimEnd(), bad, summary)
    }

    /** logcat -T takes seconds since the epoch with a fraction. */
    private fun sinceArg(ms: Long) = String.format(java.util.Locale.US, "%d.%03d", ms / 1000, ms % 1000)

    /** Splits "@@NAME" sections of one script's output. */
    private fun sections(out: String): Map<String, String> {
        val m = LinkedHashMap<String, StringBuilder>()
        var cur: StringBuilder? = null
        for (line in out.lines()) {
            if (line.startsWith("@@")) { cur = StringBuilder(); m[line.removePrefix("@@").trim()] = cur; continue }
            cur?.append(line)?.append('\n')
        }
        return m.mapValues { it.value.toString() }
    }

    /** The crash buffer's lines that belong to [pkg]: the Java FATAL EXCEPTION block or the native crash header, at most 60 lines. */
    private fun crashFor(buffer: String, pkg: String): List<String> {
        val lines = buffer.lines()
        val at = lines.indexOfFirst { it.contains("Process: $pkg") || it.contains(">>> $pkg <<<") || (it.contains("FATAL EXCEPTION") && it.contains(pkg)) }
        if (at < 0) return emptyList()
        val from = (at - 2).coerceAtLeast(0)
        return lines.subList(from, minOf(lines.size, from + 60)).filter { it.isNotBlank() }
    }

    private suspend fun bgLogcat(screen: BgScreen, a: JSONObject): ToolResult {
        val pkg = a.optString("package").trim().ifEmpty { screen.pkg.orEmpty() }
        if (pkg.isEmpty()) throw ToolError("No app is known on screen ${screen.id}. Pass package.")
        if (!PACKAGE.matches(pkg)) throw ToolError("\"$pkg\" isn't a package name.")
        val lines = a.optInt("lines", 120).coerceIn(10, 1000)
        val level = a.optString("level", "I").trim().uppercase().take(1).ifEmpty { "I" }
        if (level !in setOf("V", "D", "I", "W", "E", "F")) throw ToolError("level must be V, D, I, W, E or F.")
        val grep = a.optString("grep").trim()
        val t = sinceArg((screen.launchedAt ?: screen.openedAt) - 2000)
        val filter = if (grep.isNotEmpty()) " | grep -i -F -- " + ScreenScript.quote(grep) else ""
        val script = "p=\$(pidof $pkg | cut -d' ' -f1)\n" +
            "if [ -n \"\$p\" ]; then logcat -d -v time -T $t --pid=\$p '*:$level' 2>/dev/null$filter | tail -n $lines\n" +
            "else echo '(the app is not running; lines that mention it instead)'; logcat -d -v time -T $t '*:$level' 2>/dev/null | grep -F $pkg$filter | tail -n $lines; fi"
        val r = backend.system(script, 30)
        val text = r.stdout.trim()
        val shown = if (text.length > OUTPUT_LIMIT) "…" + text.takeLast(OUTPUT_LIMIT) else text
        return ToolResult(
            output = if (shown.isEmpty()) "No log lines at level $level or above from $pkg since launch." else "Log of $pkg since launch (level $level+, newest last):\n$shown",
            summary = "${shown.lines().count { it.isNotBlank() }} log lines",
        )
    }

    private suspend fun bgFuzz(screen: BgScreen, a: JSONObject): ToolResult {
        val pkg = a.optString("package").trim().ifEmpty { screen.pkg.orEmpty() }
        if (pkg.isEmpty()) throw ToolError("Launch the app on screen ${screen.id} first (action launch), so the fuzz can tell whether it crashed.")
        if (!PACKAGE.matches(pkg)) throw ToolError("\"$pkg\" isn't a package name.")
        val count = a.optInt("count", FUZZ_DEFAULT).coerceIn(1, 2000)
        val throttle = a.optInt("throttle_ms", 150).coerceIn(30, 2000)
        val seed = if (a.has("seed") && !a.isNull("seed")) a.optLong("seed", 1L) else backend.now() % 1_000_000L
        val kinds = strings(a.optJSONArray("kinds")).map { it.trim().lowercase() }.ifEmpty { listOf("tap", "swipe") }
        kinds.firstOrNull { it !in setOf("tap", "swipe", "long", "back") }?.let { throw ToolError("unknown kind \"$it\": use tap, swipe, long, back.") }
        val events = Fuzz.events(seed, count, screen.width, screen.height, kinds)
        val chunk = 60
        var sent = 0
        var stoppedEarly: String? = null
        for (part in events.chunked(chunk)) {
            val lines = part.flatMap { listOf(ScreenScript.onDisplay(it, screen.id), sleepFor(throttle)) }
            val r = backend.system(lines.joinToString("\n"), 20 + part.size * (throttle + 400) / 1000)
            if (!r.ok) { stoppedEarly = "the shell stopped: " + shellProblem(r); break }
            sent += part.size
            if (backend.system("pidof $pkg", 10).stdout.isBlank()) { stoppedEarly = "the app's process was gone after $sent events"; break }
        }
        val since = (screen.launchedAt ?: screen.openedAt) - 2000
        val report = health(screen, pkg, since, perf = false)
        val pic = runCatching { backend.displayShot(screen.id) }.getOrNull()
        val head = "Fuzzed $pkg on screen ${screen.id}: $sent of $count random events (${kinds.joinToString("/")}, every $throttle ms, seed $seed; the same seed repeats the run exactly)." +
            (stoppedEarly?.let { " Stopped early: $it." } ?: "")
        return ToolResult(
            output = head + "\n\n" + report.text,
            isError = report.bad,
            summary = if (report.bad) "Fuzz: " + report.summary else "Fuzz: $sent events, no crash",
            images = listOfNotNull(pic),
        )
    }

    private suspend fun bgList(): ToolResult {
        prune()
        val open = screens.open.value
        if (open.isEmpty()) return ToolResult(output = "No background screen is open.", summary = "None open")
        val sb = StringBuilder("${open.size} background screen(s) open:\n")
        for (s in open) {
            val st = backend.displayStats(s.id)
            sb.append("- Screen ${s.id} \"${s.label}\" ${s.width}x${s.height}")
            sb.append(s.pkg?.let { ", app $it" } ?: ", no app launched by Aurora")
            st?.let { sb.append(", ").append(fmt1(it.fps)).append(" frames/s").append(if (it.blank) ", black" else "") }
            sb.append(", open ${(backend.now() - s.openedAt) / 1000} s\n")
        }
        return ToolResult(output = sb.toString().trimEnd(), summary = "${open.size} screen(s) open")
    }

    private suspend fun bgStop(a: JSONObject): ToolResult {
        prune()
        val open = screens.open.value
        if (open.isEmpty()) {
            restoreResizable()
            return ToolResult(output = "No background screen was open.", summary = "None open")
        }
        if (a.optBoolean("all", false) || (!a.has("display") && open.size == 1)) {
            runCatching { backend.displayStop(null) }
            screens.clear()
            restoreResizable()
            return ToolResult(
                output = if (open.size == 1) "Background screen closed; the apps on it were closed too." else "All ${open.size} background screens closed, with the apps on them.",
                summary = if (open.size == 1) "Background screen closed" else "${open.size} screens closed",
            )
        }
        val s = screenArg(a)
        runCatching { backend.displayStop(s.id) }
        screens.remove(s.id)
        if (screens.open.value.isEmpty()) restoreResizable()
        return ToolResult(output = "Background screen ${s.id} closed" + (s.pkg?.let { " with $it" } ?: "") + ". Still open: " + screens.open.value.joinToString { "${it.id}" }.ifEmpty { "none" } + ".", summary = "Screen ${s.id} closed")
    }

    private suspend fun restoreResizable() {
        val old = screens.savedResizable ?: return
        screens.savedResizable = null
        runCatching { backend.system(if (old == "null") "settings delete global force_resizable_activities" else "settings put global force_resizable_activities ${old.filter { it.isDigit() }.ifEmpty { "0" }}", 10) }
    }

    // ---- device_control

    private suspend fun control(call: ModelEvent.ToolCall): ToolResult {
        backend.systemProblem()?.let { throw ToolError(it) }
        val a = args(call)
        val c = try { DeviceControl.build(a.optString("action"), controlArgs(a)) } catch (e: IllegalArgumentException) { throw ToolError(e.message ?: "Invalid call") }
        if (c.action == "force_stop") {
            val own = backend.appPackage()
            val pkg = a.optString("package").trim()
            if (own != null && (pkg == own || pkg == own.removeSuffix(".debug") || pkg == "$own.debug")) throw ToolError("That is Aurora itself: stopping it would end this conversation.")
        }
        val r = backend.system(c.command, c.timeoutSec)
        if (!r.ok) throw ToolError("${c.describe} failed: " + shellProblem(r))
        val text = (r.stdout + "\n" + r.stderr).trim()
        // `svc`, `cmd` and `settings` report some refusals on stderr and still exit 0
        val refused = text.lineSequence().firstOrNull { it.contains("Exception") || it.startsWith("Error") || it.contains("not allowed", true) || it.contains("Unknown command", true) }
        if (refused != null && c.risk != ControlRisk.READ) throw ToolError("${c.describe} failed: ${refused.trim().take(200)}")
        val shown = if (text.length > OUTPUT_LIMIT) text.take(OUTPUT_LIMIT) + "\n… (${text.length - OUTPUT_LIMIT} more characters not shown)" else text
        return ToolResult(output = if (c.risk == ControlRisk.READ) shown.ifEmpty { "Nothing reported." } else "Done: ${c.describe}." + if (shown.isNotEmpty()) "\n$shown" else "", summary = c.describe.take(80))
    }

    // ---- ensure_tools

    private suspend fun ensure(call: ModelEvent.ToolCall): ToolResult {
        val a = args(call)
        val entries = try { Toolbox.select(strings(a.optJSONArray("tools"))) } catch (e: IllegalArgumentException) { throw ToolError(e.message ?: "Invalid call") }
        val install = a.optBoolean("install", false)
        val timeout = timeoutFor("ensure_tools", call.args, settings(), false)
        val r = backend.termux(Toolbox.script(entries, install), timeout)
        r.error?.let { throw ToolError(it) }
        val rep = Toolbox.parseReport(r.stdout)
        val sb = StringBuilder()
        if (rep.installed.isNotEmpty()) sb.append("Already installed: ").append(rep.installed.joinToString(", ")).append('\n')
        if (rep.installedNow.isNotEmpty()) sb.append("Installed now: ").append(rep.installedNow.joinToString(", ")).append('\n')
        if (rep.missing.isNotEmpty()) sb.append("Missing: ").append(rep.missing.joinToString(", ")).append(" (call again with install=true to install)\n")
        if (rep.failed.isNotEmpty()) {
            sb.append("Failed: ").append(rep.failed.joinToString(", ")).append('\n')
            r.stdout.lines().filter { it.startsWith("    ") || it.contains(": FAILED") }.take(30).forEach { sb.append(it).append('\n') }
            sb.append("Search for the right package name with: pkg search NAME\n")
        }
        val reported = rep.installed.size + rep.installedNow.size + rep.missing.size + rep.failed.size
        if (r.timedOut || reported < entries.size) {
            sb.append("Not finished: ${entries.size - reported} of ${entries.size} tools weren't reached")
            sb.append(if (r.timedOut) " (time limit ${timeout}s). Run it again with fewer tools; if apt says it is locked, run: dpkg --configure -a\n" else ". Output: ${(r.stderr.ifBlank { r.stdout }).trim().take(300)}\n")
        }
        val bad = rep.failed.isNotEmpty() || r.timedOut || reported < entries.size
        val summary = when {
            rep.failed.isNotEmpty() -> "${rep.failed.size} tools failed to install"
            rep.installedNow.isNotEmpty() -> "Installed ${rep.installedNow.joinToString(", ")}"
            rep.missing.isNotEmpty() -> "${rep.missing.size} tools missing"
            else -> "All ${rep.installed.size} tools installed"
        }
        return ToolResult(output = sb.toString().trimEnd().ifEmpty { "No result from Termux." }, isError = bad, summary = summary)
    }

    // ---- screen_ui

    private class Run(val deadline: Long, val display: Int? = null) {
        var size: Pair<Int, Int>? = null
        val log = ArrayList<String>()
        var failed = false
        var lastDump: Screen? = null
        val notes = ArrayList<String>()
    }

    private fun isBlind(s: Step) = s is Step.TapAt || s is Step.Swipe || s is Step.Scroll || s is Step.Type || s is Step.Key || s is Step.Wait ||
        s is Step.Drag || s is Step.Hold || s is Step.DoubleTap || s is Step.Touch || s is Step.Combo || s is Step.Clear

    private fun sleepFor(ms: Int) = "sleep " + String.format(java.util.Locale.US, "%.2f", ms / 1000.0)

    private suspend fun screen(call: ModelEvent.ToolCall): ToolResult {
        backend.systemProblem()?.let { throw ToolError(it) }
        val a = args(call)
        val steps = try { ScreenScript.parse(strings(a.optJSONArray("actions"))) } catch (e: IllegalArgumentException) { throw ToolError((e.message ?: "Invalid actions") + " Nothing was run.") }
        val look = a.optBoolean("look", true) || steps.isEmpty()
        val limit = a.optInt("limit", 250).coerceIn(20, 600)
        val total = timeoutFor("screen_ui", call.args, settings(), false)
        val display = if (a.has("display") && !a.isNull("display")) a.optInt("display", -1).also { if (it !in 1..9999) throw ToolError("display must be the number background_display start returned.") } else null
        val st = Run(System.nanoTime() + total * 1_000_000_000L, display)
        if (display != null) screens.get(display)?.let { st.size = it.width to it.height }

        var i = 0
        var lastWasDump = false
        while (i < steps.size && !st.failed) {
            if (System.nanoTime() > st.deadline) { st.failed = true; st.log.add("${i + 1}. stopped: the time limit of ${total}s ran out"); break }
            if (isBlind(steps[i])) {
                var j = i
                while (j < steps.size && isBlind(steps[j])) j++
                runBlind(steps, i, j, st)
                i = j
                lastWasDump = false
            } else {
                lastWasDump = runOne(steps[i], i + 1, st)
                i++
            }
        }

        val out = StringBuilder()
        if (steps.isNotEmpty()) out.append("Steps:\n").append(st.log.joinToString("\n")).append("\n\n")
        st.notes.forEach { out.append(it).append('\n') }
        if (look) {
            var screen = if (lastWasDump) st.lastDump else null
            if (screen == null) {
                if (steps.isNotEmpty()) delay(600)
                screen = dump(st)
            }
            if (screen != null) out.append(ScreenUi.render(screen, limit)) else out.append(st.notes.lastOrNull() ?: "Couldn't read the screen.")
        }
        var pictures = emptyList<com.aurora.agent.model.Attachment>()
        if (display != null && look) {
            // The text of a second screen can't always be read, so a picture comes with it.
            pictures = try { listOf(backend.displayShot(display)) } catch (e: CancellationException) { throw e } catch (e: Exception) { out.append("\n(no picture: ${e.message ?: e.javaClass.simpleName})"); emptyList() }
            if (pictures.isNotEmpty()) screens.get(display)?.let { out.append("\n").append(gridNote(it)) }
        }
        val summary = when {
            st.failed -> "Screen: a step failed"
            steps.isEmpty() -> "Read the screen"
            else -> "Screen: ${steps.size} step" + (if (steps.size == 1) "" else "s") + " done"
        }
        return ToolResult(output = out.toString().trimEnd(), isError = st.failed, summary = summary, images = pictures)
    }

    /** How long a direct tap holds the finger down: long enough for a game engine to see it in a frame of its own. */
    private val TAP_MS = 80

    /**
     * The direct route for a background screen: each tap, swipe, scroll and key is sent as real touch events through the bridge
     * and the next step waits for it to settle; the rest (typing, combos, raw touch, drag-and-drop) still goes through the shell,
     * in order. Returns false when a step failed (already logged).
     */
    private suspend fun runDirect(steps: List<Step>, from: Int, to: Int, st: Run, display: Int): Boolean {
        val shell = ArrayList<String>()
        var shellFrom = from
        suspend fun flush(upTo: Int): Boolean {
            if (shell.isEmpty()) return true
            val r = backend.system(shell.joinToString("\n") { ScreenScript.onDisplay(it, display) }, 30)
            shell.clear()
            if (!r.ok) { fail(st, shellFrom, steps[shellFrom].source, shellProblem(r)); return false }
            for (k in shellFrom until upTo) if (st.log.none { it.startsWith("${k + 1}. ") }) st.log.add("${k + 1}. ${steps[k].source} → done")
            return true
        }
        for (k in from until to) {
            val s = steps[k]
            try {
                if (!isDirect(s)) {
                    if (shell.isEmpty()) shellFrom = k
                    shell.addAll(blindLines(s, st))
                    continue
                }
                if (!flush(k)) return false
                sendDirect(s, st, display)
                st.log.add("${k + 1}. ${s.source} → done")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(st, k, s.source, e.message ?: e.javaClass.simpleName)
                return false
            }
        }
        return flush(to)
    }

    private fun isDirect(s: Step): Boolean = s is Step.TapAt || s is Step.Hold || s is Step.DoubleTap || s is Step.Swipe ||
        s is Step.Scroll || (s is Step.Key && s.name in ScreenScript.KEYS)

    /** One tap, hold, double tap, swipe, scroll or key as real events on [display], then the usual moment to settle. */
    private suspend fun sendDirect(s: Step, st: Run, display: Int) {
        when (s) {
            is Step.TapAt -> { val (x, y) = point(s.x, s.y, s.pct, st); backend.displayTouch(display, x, y, x, y, if (s.long) ScreenScript.LONG_PRESS_MS else TAP_MS) }
            is Step.Hold -> { val (x, y) = point(s.x, s.y, s.pct, st); backend.displayTouch(display, x, y, x, y, s.ms) }
            is Step.DoubleTap -> {
                val (x, y) = point(s.x, s.y, s.pct, st)
                backend.displayTouch(display, x, y, x, y, 50)
                backend.pause(90)
                backend.displayTouch(display, x, y, x, y, 50)
            }
            is Step.Swipe -> {
                val (x1, y1) = point(s.x1, s.y1, s.pct, st)
                val (x2, y2) = point(s.x2, s.y2, s.pct, st)
                backend.displayTouch(display, x1, y1, x2, y2, s.ms)
            }
            is Step.Scroll -> {
                val (w, h) = size(st)
                repeat(s.times) {
                    val (a, b) = ScreenScript.scrollPoints(s.dir, w, h)
                    backend.displayTouch(display, a.first, a.second, b.first, b.second, 350)
                    if (it < s.times - 1) backend.pause(ScreenScript.SETTLE_MS + 150L)
                }
            }
            is Step.Key -> backend.displayKey(display, ScreenScript.KEYS.getValue(s.name))
            else -> return
        }
        backend.pause(ScreenScript.SETTLE_MS.toLong())
    }

    /** The shell lines for one step that needs no look at the screen (see [runBlind]). */
    private suspend fun blindLines(s: Step, st: Run): List<String> {
        val lines = ArrayList<String>()
        when (s) {
            is Step.Drag -> {
                val (x1, y1) = point(s.x1, s.y1, s.pct, st)
                val (x2, y2) = point(s.x2, s.y2, s.pct, st)
                lines.add(ScreenScript.drag(x1, y1, x2, y2, s.ms)); lines.add(sleepFor(ScreenScript.SETTLE_MS))
            }
            is Step.Touch -> {
                val (x, y) = point(s.x, s.y, s.pct, st)
                lines.add(ScreenScript.touch(s.action, x, y))
                if (s.action == "UP" || s.action == "CANCEL") lines.add(sleepFor(ScreenScript.SETTLE_MS))
            }
            is Step.Combo -> { lines.add(ScreenScript.combo(s.codes)); lines.add(sleepFor(ScreenScript.SETTLE_MS)) }
            is Step.Clear -> { lines.add(ScreenScript.combo(ScreenScript.combo("ctrl+a"))); lines.add("input keyevent 67"); lines.add(sleepFor(ScreenScript.SETTLE_MS)) }
            is Step.Type -> lines.addAll(ScreenScript.type(s.text))
            is Step.Key -> { lines.add(ScreenScript.key(s.name)); lines.add(sleepFor(ScreenScript.SETTLE_MS)) }
            is Step.Wait -> lines.add(sleepFor(s.ms))
            else -> {}
        }
        return lines
    }

    /** Runs a stretch of steps that need no look at the screen as one shell script: one call, no waiting in between. */
    private suspend fun runBlind(steps: List<Step>, from: Int, to: Int, st: Run) {
        if (st.display != null && backend.hasDirectInput()) {
            runDirect(steps, from, to, st, st.display)
            return
        }
        val lines = ArrayList<String>()
        var sleepMs = 0
        try {
            for (k in from until to) {
                when (val s = steps[k]) {
                    is Step.TapAt -> {
                        val (x, y) = point(s.x, s.y, s.pct, st)
                        lines.add(if (s.long) ScreenScript.longPress(x, y) else ScreenScript.tap(x, y)); lines.add(sleepFor(ScreenScript.SETTLE_MS)); sleepMs += ScreenScript.SETTLE_MS
                    }
                    is Step.Swipe -> {
                        val (x1, y1) = point(s.x1, s.y1, s.pct, st)
                        val (x2, y2) = point(s.x2, s.y2, s.pct, st)
                        lines.add(ScreenScript.swipe(x1, y1, x2, y2, s.ms)); lines.add(sleepFor(ScreenScript.SETTLE_MS)); sleepMs += ScreenScript.SETTLE_MS + s.ms
                    }
                    is Step.Drag -> {
                        val (x1, y1) = point(s.x1, s.y1, s.pct, st)
                        val (x2, y2) = point(s.x2, s.y2, s.pct, st)
                        lines.add(ScreenScript.drag(x1, y1, x2, y2, s.ms)); lines.add(sleepFor(ScreenScript.SETTLE_MS)); sleepMs += ScreenScript.SETTLE_MS + s.ms
                    }
                    is Step.Hold -> {
                        val (x, y) = point(s.x, s.y, s.pct, st)
                        lines.add(ScreenScript.hold(x, y, s.ms)); lines.add(sleepFor(ScreenScript.SETTLE_MS)); sleepMs += ScreenScript.SETTLE_MS + s.ms
                    }
                    is Step.DoubleTap -> {
                        val (x, y) = point(s.x, s.y, s.pct, st)
                        lines.add(ScreenScript.tap(x, y)); lines.add(ScreenScript.tap(x, y)); lines.add(sleepFor(ScreenScript.SETTLE_MS)); sleepMs += ScreenScript.SETTLE_MS
                    }
                    is Step.Touch -> {
                        val (x, y) = point(s.x, s.y, s.pct, st)
                        lines.add(ScreenScript.touch(s.action, x, y))
                        if (s.action == "UP" || s.action == "CANCEL") { lines.add(sleepFor(ScreenScript.SETTLE_MS)); sleepMs += ScreenScript.SETTLE_MS }
                    }
                    is Step.Combo -> { lines.add(ScreenScript.combo(s.codes)); lines.add(sleepFor(ScreenScript.SETTLE_MS)); sleepMs += ScreenScript.SETTLE_MS }
                    is Step.Clear -> { lines.add(ScreenScript.combo(ScreenScript.combo("ctrl+a"))); lines.add("input keyevent 67"); lines.add(sleepFor(ScreenScript.SETTLE_MS)); sleepMs += ScreenScript.SETTLE_MS }
                    is Step.Scroll -> {
                        val (w, h) = size(st)
                        repeat(s.times) { lines.add(ScreenScript.scroll(s.dir, w, h)); lines.add(sleepFor(ScreenScript.SETTLE_MS + 150)); sleepMs += ScreenScript.SETTLE_MS + 150 }
                    }
                    is Step.Type -> lines.addAll(ScreenScript.type(s.text))
                    is Step.Key -> { lines.add(ScreenScript.key(s.name)); lines.add(sleepFor(ScreenScript.SETTLE_MS)); sleepMs += ScreenScript.SETTLE_MS }
                    is Step.Wait -> { lines.add(sleepFor(s.ms)); sleepMs += s.ms }
                    else -> {}
                }
            }
        } catch (e: IllegalArgumentException) {
            fail(st, from, steps[from].source, e.message ?: "invalid")
            return
        } catch (e: ToolError) {
            fail(st, from, steps[from].source, e.message ?: "invalid")
            return
        }
        val shell = if (st.display != null) lines.map { ScreenScript.onDisplay(it, st.display) } else lines
        val r = backend.system(shell.joinToString("\n"), 15 + sleepMs / 1000)
        if (!r.ok) {
            fail(st, from, steps[from].source, shellProblem(r) + if (to - from > 1) " (while running steps ${from + 1} to $to together; the earlier ones may have happened)" else "")
            return
        }
        for (k in from until to) st.log.add("${k + 1}. ${steps[k].source} → done")
    }

    /** Runs one step that needs a look at the screen or checks its own result. Returns true when it left a fresh dump in [Run.lastDump]. */
    private suspend fun runOne(step: Step, number: Int, st: Run): Boolean {
        when (step) {
            is Step.TapFind -> {
                val screen = dump(st)
                if (screen == null) {
                    fail(st, number - 1, step.source, st.notes.removeLastOrNull() ?: "couldn't read the screen")
                    return false
                }
                val matches = ScreenUi.find(screen, step.sel)
                if (matches.isEmpty()) {
                    val seen = ScreenUi.render(screen, 25).lines().drop(1).take(25).joinToString("\n")
                    fail(st, number - 1, step.source, "nothing on the screen matches ${step.sel}. What is on screen:\n$seen")
                    return true
                }
                val found = matches.getOrNull(step.sel.nth - 1)
                if (found == null) { fail(st, number - 1, step.source, "only ${matches.size} item(s) match ${step.sel}"); return true }
                val node = ScreenUi.tapTarget(screen, found)
                val tapLine = if (step.long) ScreenScript.longPress(node.cx, node.cy) else ScreenScript.tap(node.cx, node.cy)
                val r = backend.system((if (st.display != null) ScreenScript.onDisplay(tapLine, st.display) else tapLine) + "\n" + sleepFor(ScreenScript.SETTLE_MS), 20)
                if (!r.ok) { fail(st, number - 1, step.source, shellProblem(r)); return true }
                val more = if (matches.size > 1 && step.sel.nth == 1) " (${matches.size} matches; used the first, add #2 for the next)" else ""
                st.log.add("$number. ${step.source} → ${if (step.long) "long-pressed" else "tapped"} \"${found.label.take(40)}\" at (${node.cx},${node.cy})$more")
                return false
            }
            is Step.WaitFor -> {
                val until = minOf(st.deadline, System.nanoTime() + step.seconds * 1_000_000_000L)
                while (true) {
                    val screen = dump(st, quiet = true)
                    if (screen != null && ScreenUi.find(screen, step.sel).isNotEmpty()) { st.log.add("$number. ${step.source} → found"); return true }
                    if (System.nanoTime() >= until) break
                    delay(400)
                }
                fail(st, number - 1, step.source, "${step.sel} didn't appear within ${step.seconds}s")
                return st.lastDump != null
            }
            is Step.OpenApp -> {
                val r = backend.system((if (st.display != null) ScreenScript.openAppOn(step.pkg, st.display) else ScreenScript.openApp(step.pkg)) + "\n" + sleepFor(900), 20)
                val text = r.stdout + r.stderr
                if (!r.ok || text.contains("monkey aborted") || text.contains("No activities found") || (st.display != null && (text.contains("Error:") || text.contains("Exception")))) {
                    fail(st, number - 1, step.source, "couldn't open ${step.pkg}${if (st.display != null) " on display ${st.display}" else ""}: it isn't installed, has no launcher screen or can't run there (find packages with device_apps)${if (st.display != null) ". Detail: " + text.trim().lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(150) else ""}")
                    return false
                }
                st.log.add("$number. ${step.source} → opened")
                // Remember what runs there, so check, logcat and fuzz know the app.
                st.display?.let { d -> screens.update(d) { it.copy(pkg = step.pkg, launchedAt = backend.now(), label = if (it.label.startsWith("Screen ")) step.pkg.substringAfterLast('.') else it.label) } }
                return false
            }
            is Step.Aurora -> {
                if (st.display != null) { fail(st, number - 1, step.source, "the aurora step brings the visible screen back to Aurora; it doesn't apply to a background screen"); return false }
                val own = backend.appPackage()
                if (own == null) { fail(st, number - 1, step.source, "Aurora's own package name isn't known here"); return false }
                val r = backend.system(ScreenScript.openApp(own) + "\n" + sleepFor(700), 20)
                if (!r.ok) { fail(st, number - 1, step.source, shellProblem(r)); return false }
                st.log.add("$number. ${step.source} → Aurora is in front again")
                return false
            }
            is Step.OpenUrl -> {
                val r = backend.system(ScreenScript.openUrl(step.url, st.display) + "\n" + sleepFor(900), 20)
                val text = r.stdout + r.stderr
                if (!r.ok || text.contains("Error:") || text.contains("Exception")) {
                    fail(st, number - 1, step.source, "couldn't open the link: ${text.trim().lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(150)}")
                    return false
                }
                st.log.add("$number. ${step.source} → opened")
                return false
            }
            else -> return false
        }
    }

    /** A position in pixels: as given, or worked out from percentages of the screen size. */
    private suspend fun point(x: Int, y: Int, pct: Boolean, st: Run): Pair<Int, Int> {
        if (!pct) return x to y
        val (w, h) = size(st)
        return ScreenScript.px(x, w, true) to ScreenScript.px(y, h, true)
    }

    private fun fail(st: Run, index: Int, source: String, why: String) {
        st.failed = true
        st.log.add("${index + 1}. $source → FAILED: $why")
    }

    private fun shellProblem(r: ShellOut): String = when {
        r.error != null -> r.error
        r.timedOut -> "the phone's shell timed out"
        else -> "exit ${r.exitCode ?: "?"}: " + (r.stderr.ifBlank { r.stdout }).trim().take(200)
    }

    /** The screen size: known from an earlier dump, else from `wm size`. */
    private suspend fun size(st: Run): Pair<Int, Int> {
        st.size?.let { return it }
        st.lastDump?.takeIf { it.width > 0 && it.height > 0 }?.let { st.size = it.width to it.height; return st.size!! }
        val r = backend.system(if (st.display != null) "wm size -d ${st.display}" else "wm size", 10)
        val s = ScreenUi.parseWmSize(r.stdout) ?: throw ToolError("couldn't find out the screen size for scrolling (wm size: ${r.stdout.trim().take(80)}).")
        st.size = s
        return s
    }

    /** One look at the screen; on failure the reason is left in [Run.notes] and null returned. */
    private suspend fun dump(st: Run, quiet: Boolean = false): Screen? {
        val bg = st.display?.let { screens.get(it) }
        if (bg?.textUnavailable == true) {
            if (!quiet || st.notes.isEmpty()) st.notes.add(textUnavailableNote(bg))
            return null
        }
        var last = ""
        repeat(2) { attempt ->
            val r = backend.system(ScreenUi.dumpCommand(st.display), 25)
            if (r.error != null) { last = r.error; return@repeat }
            val screen = ScreenUi.parse(r.stdout)
            if (screen != null) {
                // Some phones ignore --display and dump the main screen: the user's own screen, with the wrong items and size.
                // Never pass that off as the background screen; remember it, so it isn't read again.
                if (st.display != null && wrongDisplay(screen, bg)) {
                    screens.update(st.display) { it.copy(textUnavailable = true) }
                    val now = screens.get(st.display)
                    st.notes.add(if (now != null) textUnavailableNote(now) else "Couldn't read the text of display ${st.display}: the phone answered with the main screen instead.")
                    return null
                }
                st.lastDump = screen
                if (screen.width > 0 && screen.height > 0) st.size = screen.width to screen.height
                return screen
            }
            last = r.stdout.trim().lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(200).ifEmpty { shellProblem(r) }
            if (attempt == 0) delay(400) // "null root node" while the screen is changing
        }
        if (st.display != null) {
            if (!quiet || st.notes.isEmpty()) st.notes.add("Couldn't read the text of display ${st.display}: $last. The picture shows it; tap by coordinates (real size ${st.size?.first ?: "?"}x${st.size?.second ?: "?"}).")
            return null
        }
        if (!quiet || st.notes.isEmpty()) st.notes.add("Couldn't read the screen: $last. A secure screen, a locked phone or another accessibility tool using UiAutomation can cause this; use system_screenshot to look.")
        return null
    }

    /** The dump is of another screen than [bg]: Aurora itself is in front, or the size isn't the background screen's. */
    private fun wrongDisplay(screen: Screen, bg: BgScreen?): Boolean {
        val own = backend.appPackage()
        if (own != null && (screen.foreground == own || screen.foreground == "$own.debug")) return true
        if (bg == null || screen.width <= 0 || screen.height <= 0) return false
        val same = (screen.width == bg.width && screen.height == bg.height) || (screen.width == bg.height && screen.height == bg.width)
        return !same
    }

    private fun textUnavailableNote(bg: BgScreen) =
        "This phone can't read the text of background screen ${bg.id}: asked for it, Android answers with the main screen, so " +
            "that answer is discarded and not asked for again. Work from the pictures: tap and swipe by coordinates of the " +
            "background screen (${bg.width}x${bg.height}, or percentages like tap 50% 80%)."

    // ---------------------------------------------------------------- helpers

    private fun args(call: ModelEvent.ToolCall): JSONObject = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrDefault(JSONObject())

    private fun strings(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        return (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    }

    private fun textArgs(a: JSONObject): Map<String, String> {
        val m = HashMap<String, String>()
        for (k in listOf("text", "title", "value", "path")) if (a.has(k) && !a.isNull(k)) m[k] = a.opt(k).toString()
        return m
    }

    private fun controlArgs(a: JSONObject): Map<String, String> {
        val m = HashMap<String, String>()
        for (k in listOf("value", "stream", "package")) if (a.has(k) && !a.isNull(k)) m[k] = a.opt(k).toString()
        return m
    }

    private companion object {
        val PACKAGE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        const val FUZZ_DEFAULT = 80
        const val OUTPUT_LIMIT = 20_000
        const val BG_WIDTH = 720
        const val BG_HEIGHT = 1280
        const val BG_DPI = 240
    }
}
