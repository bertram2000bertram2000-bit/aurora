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

    /** Creates the invisible second screen; returns its display number. Throws with a sentence when the phone refuses. */
    suspend fun displayStart(width: Int, height: Int, dpi: Int): Int = throw UnsupportedOperationException("This build can't create a background screen.")

    /** The newest picture of the background screen. */
    suspend fun displayShot(): com.aurora.agent.model.Attachment = throw UnsupportedOperationException("This build can't create a background screen.")

    suspend fun displayStop() {}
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
                "No pinch or two-finger gestures: the phone's shell can't make them. With display=N every step runs on the background screen (see background_display) instead of the visible one, so apps work out of sight while Aurora stays in front. It stops at the first step that fails and then returns the " +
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
            "An invisible second screen for apps, so they run and can be operated while the user keeps looking at Aurora. " +
                "Actions: start (optional width, height, dpi; default 720x1280 at 240 dpi; returns the display number) · " +
                "look (a picture of what is on it) · status · stop (closes it and everything on it). " +
                "Then use screen_ui with display=N: open_app PACKAGE, tap, type, scroll … all run on that screen. " +
                "Reading its text may not work on every phone; look always gives a picture. Some apps refuse to run on a second screen. " +
                "It is closed when Aurora closes. Needs Shizuku.",
            schema(
                "action" to prop("string", "start, look, status or stop."),
                "width" to prop("integer", "Pixels (200-4000). Default 720."),
                "height" to prop("integer", "Pixels (200-4000). Default 1280."),
                "dpi" to prop("integer", "Density (80-800). Default 240."),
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
            "screen_ui" -> GateDecision(gateFor(ToolKind.EXEC, mode))
            "background_display" -> GateDecision(if (a.optString("action").trim().lowercase() == "status") Gate.ALLOW else gateFor(ToolKind.EXEC, mode))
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
            "background_display" -> "Background screen: " + a.optString("action").ifBlank { "?" }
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
            "background_display" -> when (a.optString("action").trim().lowercase()) {
                "start" -> listOf(DiffLine(DiffLine.Kind.GAP, "Opens an invisible second screen (Shizuku); apps can then run on it out of sight"), DiffLine(DiffLine.Kind.ADD, "${a.optInt("width", BG_WIDTH)}x${a.optInt("height", BG_HEIGHT)}"))
                "stop" -> listOf(DiffLine(DiffLine.Kind.GAP, "Closes the background screen and the apps on it"))
                else -> listOf(DiffLine(DiffLine.Kind.GAP, "Takes a picture of the background screen"))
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

    /** The background screen this tool opened: its number and size. Null when none is open. */
    @Volatile private var bgDisplay: Int? = null
    @Volatile private var bgSize: Pair<Int, Int>? = null
    @Volatile private var savedResizable: String? = null

    private suspend fun background(call: ModelEvent.ToolCall): ToolResult {
        val a = args(call)
        val action = a.optString("action").trim().lowercase()
        if (action != "status") backend.systemProblem()?.let { throw ToolError(it) }
        when (action) {
            "start" -> {
                val w = a.optInt("width", BG_WIDTH)
                val h = a.optInt("height", BG_HEIGHT)
                val dpi = a.optInt("dpi", BG_DPI)
                if (w !in 200..4000 || h !in 200..4000 || dpi !in 80..800) throw ToolError("Size must be 200 to 4000 pixels and 80 to 800 dpi.")
                if (bgDisplay != null) closeDisplay()
                // Non-resizable apps stay on a second screen only with this developer setting; the old value is put back on stop.
                val old = backend.system("settings get global force_resizable_activities", 10)
                if (savedResizable == null) savedResizable = old.stdout.trim().ifEmpty { "null" }
                backend.system("settings put global force_resizable_activities 1", 10)
                val id = try { backend.displayStart(w, h, dpi) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    restoreResizable()
                    throw ToolError("Couldn't open a background screen: ${e.message ?: e.javaClass.simpleName}. This needs Android's virtual displays through Shizuku and some phones don't allow it; the visible screen still works with screen_ui.")
                }
                bgDisplay = id
                bgSize = w to h
                return ToolResult(
                    output = "Background screen $id is open (${w}x$h). Run apps on it with screen_ui display=$id (for example actions [\"open_app com.android.settings\"]); the user keeps seeing Aurora. " +
                        "background_display look shows what is on it; stop closes it.",
                    summary = "Background screen $id open",
                )
            }
            "look" -> {
                val id = bgDisplay ?: throw ToolError("No background screen is open. Start one with action start.")
                val shot = try { backend.displayShot() } catch (e: CancellationException) { throw e } catch (e: Exception) { throw ToolError("Couldn't capture the background screen: ${e.message ?: e.javaClass.simpleName}") }
                return ToolResult(output = "Background screen $id right now. The picture may be scaled down; screen_ui display=$id uses the real size ${bgSize?.first}x${bgSize?.second}.", summary = "Background screen picture", images = listOf(shot))
            }
            "status" -> {
                val id = bgDisplay
                return ToolResult(output = if (id == null) "No background screen is open." else "Background screen $id is open (${bgSize?.first}x${bgSize?.second}).", summary = if (id == null) "None open" else "Screen $id open")
            }
            "stop" -> {
                if (bgDisplay == null) return ToolResult(output = "No background screen was open.", summary = "None open")
                closeDisplay()
                return ToolResult(output = "Background screen closed; the apps on it were closed too.", summary = "Background screen closed")
            }
            else -> throw ToolError("action must be start, look, status or stop.")
        }
    }

    private suspend fun closeDisplay() {
        runCatching { backend.displayStop() }
        bgDisplay = null
        bgSize = null
        restoreResizable()
    }

    private suspend fun restoreResizable() {
        val old = savedResizable ?: return
        savedResizable = null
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
        if (display != null && display == bgDisplay) st.size = bgSize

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
            pictures = try { listOf(backend.displayShot()) } catch (e: CancellationException) { throw e } catch (e: Exception) { out.append("\n(no picture: ${e.message ?: e.javaClass.simpleName})"); emptyList() }
        }
        val summary = when {
            st.failed -> "Screen: a step failed"
            steps.isEmpty() -> "Read the screen"
            else -> "Screen: ${steps.size} step" + (if (steps.size == 1) "" else "s") + " done"
        }
        return ToolResult(output = out.toString().trimEnd(), isError = st.failed, summary = summary, images = pictures)
    }

    /** Runs a stretch of steps that need no look at the screen as one shell script: one call, no waiting in between. */
    private suspend fun runBlind(steps: List<Step>, from: Int, to: Int, st: Run) {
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
        var last = ""
        repeat(2) { attempt ->
            val r = backend.system(ScreenUi.dumpCommand(st.display), 25)
            if (r.error != null) { last = r.error; return@repeat }
            val screen = ScreenUi.parse(r.stdout)
            if (screen != null) {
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
        const val OUTPUT_LIMIT = 20_000
        const val BG_WIDTH = 720
        const val BG_HEIGHT = 1280
        const val BG_DPI = 240
    }
}
