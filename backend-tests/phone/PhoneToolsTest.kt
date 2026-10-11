import com.aurora.agent.data.Settings
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.tools.ControlRisk
import com.aurora.agent.tools.DeviceControl
import com.aurora.agent.tools.Gate
import com.aurora.agent.tools.PhoneBackend
import com.aurora.agent.tools.PhoneTools
import com.aurora.agent.tools.BackgroundScreens
import com.aurora.agent.tools.BgScreen
import com.aurora.agent.tools.GridMath
import com.aurora.agent.tools.DisplayStats
import com.aurora.agent.tools.Fuzz
import com.aurora.agent.tools.ScreenUi
import com.aurora.agent.tools.ShellOut
import com.aurora.agent.tools.Toolbox
import com.aurora.agent.tools.ToolCatalog
import com.aurora.agent.tools.ToolKind
import com.aurora.agent.tools.gateFor
import com.aurora.agent.tools.timeoutFor
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/*
 * PhoneTools end to end against a scripted phone: which commands reach which shell and in what order, what the model gets back,
 * what asks for approval, and what happens when something is wrong. The XML comes from the same builders as ScreenUiTest.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: Any? = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private class FakePhone : PhoneBackend {
    val system = ArrayList<String>()
    val termux = ArrayList<String>()
    var problem: String? = null
    /** Each dump shows screens[min(index, last)]; a tap on the first row of the list moves on to the next screen. */
    var screens: List<String> = listOf(settingsScreen())
    var index = 0
    var dumps = 0
    var dumpFailure: String? = null
    var systemHandler: (String) -> ShellOut? = { null }
    var termuxHandler: (String) -> ShellOut = { ShellOut(0, "", "") }

    override fun systemProblem(): String? = problem

    var displayFails: String? = null
    var displayStarts = 0
    var displayStops = 0
    override suspend fun displayStart(width: Int, height: Int, dpi: Int): Int {
        displayFails?.let { throw IllegalStateException(it) }
        displayStarts++
        return 6 + displayStarts
    }
    override suspend fun displayStop(display: Int?) { displayStops++ }
    val shots = ArrayList<Int>()
    override suspend fun displayShot(display: Int, maxEdge: Int): com.aurora.agent.model.Attachment {
        shots += display
        return com.aurora.agent.model.Attachment("a1", "file:///x.jpg", "x.jpg", "image/jpeg", 10, com.aurora.agent.model.AttachmentKind.IMAGE)
    }
    var frames = 0L
    var stats: (Int) -> DisplayStats? = { frames += 30; DisplayStats(frames, 30.0, 1000, 10, 120, 40, 200) }
    override suspend fun displayStats(display: Int): DisplayStats? = stats(display)
    override suspend fun pause(ms: Long) {}
    var aliveList: List<Int>? = null
    override suspend fun displayAlive(): List<Int>? = aliveList

    override suspend fun system(command: String, timeoutSec: Int): ShellOut {
        system.add(command)
        if (command == ScreenUi.DUMP_COMMAND) {
            dumps++
            dumpFailure?.let { return ShellOut(0, it, "") }
            return ShellOut(0, screens[minOf(index, screens.size - 1)], "")
        }
        systemHandler(command)?.let { return it }
        if (command == "wm size") return ShellOut(0, "Physical size: 1080x2220\n", "")
        if (command.contains("input tap 540 410")) index++
        return ShellOut(0, "", "")
    }

    override suspend fun termux(command: String, timeoutSec: Int): ShellOut {
        termux.add(command)
        return termuxHandler(command)
    }

    fun inputs() = system.filter { it != ScreenUi.DUMP_COMMAND }
}

private fun call(name: String, vararg kv: Pair<String, Any?>): ModelEvent.ToolCall {
    val o = JSONObject()
    kv.forEach { (k, v) -> o.put(k, if (v is List<*>) JSONArray().also { a -> v.forEach { a.put(it) } } else v) }
    return ModelEvent.ToolCall("c1", name, o.toString())
}

private fun networkScreen(): String = hierarchy(
    node(cls = "android.widget.FrameLayout", b = "[0,0][1080,2220]", children =
        node(text = "Network & internet", cls = "android.widget.TextView", b = "[200,120][700,230]") +
        node(cls = "android.widget.LinearLayout", b = "[0,300][1080,520]", clickable = true, children =
            node(text = "Wi-Fi", cls = "android.widget.TextView", b = "[180,340][800,400]") +
            node(id = "android:id/switch_widget", cls = "android.widget.Switch", b = "[900,360][1040,460]", clickable = true, checkable = true, checked = true))),
)

private val settings = { Settings() }

fun main() {
    runBlocking { body() }
    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}

private suspend fun body() {
    // ---------------------------------------------------------------- the tools and their schemas
    val phone = FakePhone()
    val tools = PhoneTools(phone, settings)
    ok("five tools", tools.specs.map { it.name } == listOf("screen_ui", "background_display", "device_control", "phone", "ensure_tools"))
    val actionsProp = tools.specs[0].schema.optJSONObject("properties")!!.optJSONObject("actions")!!
    ok("actions is an array of strings", actionsProp.optString("type") == "array" && actionsProp.optJSONObject("items")!!.optString("type") == "string")
    ok("phone requires its action", tools.specs.first { it.name == "phone" }.schema.optJSONArray("required")!!.optString(0) == "action")
    ok("the descriptions are short enough to carry on every request", tools.specs.sumOf { it.description.length + it.schema.toString().length } < 10500, tools.specs.sumOf { it.description.length + it.schema.toString().length })
    ok("the app's tool catalog knows them", ToolCatalog.kind("screen_ui") == ToolKind.EXEC && ToolCatalog.kind("device_control") == ToolKind.EXEC && ToolCatalog.kind("ensure_tools") == ToolKind.EXEC)
    ok("installing gets a long time limit", timeoutFor("ensure_tools", "{}", Settings(), false) >= 600)
    ok("screen_ui gets at least a minute", timeoutFor("screen_ui", "{}", Settings(toolTimeoutSec = 30), false) >= 60)

    // ---------------------------------------------------------------- permissions
    fun gate(c: ModelEvent.ToolCall, m: PermissionMode) = tools.gate(c, m)?.gate
    val modes = PermissionMode.values()
    ok("screen_ui follows the command rules in every mode", modes.all { gate(call("screen_ui"), it) == gateFor(ToolKind.EXEC, it) })
    ok("screen_ui with steps follows them too", modes.all { gate(call("screen_ui", "actions" to listOf("tap 1 2")), it) == gateFor(ToolKind.EXEC, it) })
    ok("battery never asks", modes.all { gate(call("phone", "action" to "battery"), it) == Gate.ALLOW })
    ok("a notification follows the file-edit rules", modes.all { gate(call("phone", "action" to "notify", "text" to "x"), it) == gateFor(ToolKind.WRITE, it) })
    ok("the clipboard always asks", modes.all { gate(call("phone", "action" to "clipboard_get"), it) == Gate.ASK })
    ok("contacts and messages always ask", modes.all { m -> listOf("contacts", "sms_list", "call_log").all { gate(call("phone", "action" to it), m) == Gate.ASK } })
    ok("a photo asks, and is blocked in read-only", gate(call("phone", "action" to "photo", "path" to "~/a.jpg"), PermissionMode.FULL_AUTO) == Gate.ASK && gate(call("phone", "action" to "photo", "path" to "~/a.jpg"), PermissionMode.READ_ONLY) == Gate.BLOCK)
    ok("sending a message asks even in full auto", gate(call("phone", "action" to "sms_send", "title" to "+491701234567", "text" to "hi"), PermissionMode.FULL_AUTO) == Gate.ASK)
    ok("and is blocked in read-only", gate(call("phone", "action" to "sms_send", "title" to "+491701234567", "text" to "hi"), PermissionMode.READ_ONLY) == Gate.BLOCK)
    ok("a malformed phone call is not a way around asking: it simply fails when run", gate(call("phone", "action" to "sms_send"), PermissionMode.FULL_AUTO) == Gate.ALLOW && tools.execute(call("phone", "action" to "sms_send")).isError)
    ok("checking tools needs no approval", modes.all { gate(call("ensure_tools"), it) == Gate.ALLOW })
    ok("installing follows the command rules", modes.all { gate(call("ensure_tools", "install" to true), it) == gateFor(ToolKind.EXEC, it) })

    // ---------------------------------------------------------------- screen_ui: looking
    var r = tools.execute(call("screen_ui"))
    ok("no actions: one look, nothing pressed", phone.inputs().isEmpty() && phone.dumps == 1 && !r.isError, phone.system.toString())
    ok("the screen is in the result", r.output.startsWith("Screen 1080x2220") && r.output.contains("\"Airplane mode\""), r.output.take(200))
    ok("there is no Steps section without steps", !r.output.contains("Steps:"))
    ok("the summary says what happened", r.summary == "Read the screen")

    phone.problem = "Shizuku is not running. Connect it in Settings → Device access."
    r = tools.execute(call("screen_ui", "actions" to listOf("tap 1 2")))
    ok("without Shizuku nothing is run and the way out is named", r.isError && r.output.contains("Settings → Device access") && phone.system.size == 1, r.output)
    phone.problem = null

    // ---------------------------------------------------------------- screen_ui: steps
    val p2 = FakePhone(); val t2 = PhoneTools(p2, settings)
    r = t2.execute(call("screen_ui", "actions" to listOf("tap 100 200", "type hello world", "key enter"), "look" to false))
    ok("blind steps run as ONE shell call", p2.system.size == 1, p2.system.toString())
    ok("with the settle pauses in between", p2.system[0] == "input tap 100 200\nsleep 0.35\ninput text 'hello%sworld'\ninput keyevent 66\nsleep 0.35", p2.system[0])
    ok("and no look was asked for", p2.dumps == 0 && !r.output.contains("Screen 1080"))
    ok("each step is reported", r.output.contains("1. tap 100 200 → done") && r.output.contains("3. key enter → done"), r.output)
    ok("success is not an error", !r.isError && r.summary == "Screen: 3 steps done")

    val p4 = FakePhone().also { it.screens = listOf(settingsScreen(), networkScreen()) }; val t4 = PhoneTools(p4, settings)
    r = t4.execute(call("screen_ui", "actions" to listOf("open_app com.android.settings", "wait 1", "tap Network & internet", "wait_for Wi-Fi @2")))
    ok("open, wait, tap by text, wait for the next screen", !r.isError, r.output)
    ok("the app is opened with monkey", p4.system[0].startsWith("monkey -p com.android.settings -c android.intent.category.LAUNCHER 1"), p4.system[0])
    ok("the tap lands on the centre of the matched row", p4.inputs().any { it.startsWith("input tap 540 410") }, p4.inputs().toString())
    ok("the new screen is what comes back", r.output.contains("Screen 1080x2220") && r.output.contains("\"Wi-Fi\"") && !r.output.contains("Airplane mode"), r.output)
    ok("the tap is reported with what was hit", r.output.contains("tapped \"Network & internet / Wi-Fi, mobile network, hotspot\" at (540,410)") || r.output.contains("tapped \"Network & internet\" at"), r.output)
    ok("the finished wait does not cause one more dump than needed", p4.dumps <= 4, p4.dumps)

    // a step that can't be done stops everything after it and shows what is there
    val p5 = FakePhone(); val t5 = PhoneTools(p5, settings)
    r = t5.execute(call("screen_ui", "actions" to listOf("tap Nonexistent", "tap 1 2")))
    ok("a missing target fails the call", r.isError && r.summary == "Screen: a step failed", r.output)
    ok("and says what is on the screen instead", r.output.contains("FAILED: nothing on the screen matches \"Nonexistent\"") && r.output.contains("Airplane mode"), r.output)
    ok("the step after it did not run", p5.inputs().isEmpty(), p5.inputs().toString())

    // the second of several matches
    val p6 = FakePhone(); val t6 = PhoneTools(p6, settings)
    r = t6.execute(call("screen_ui", "actions" to listOf("tap Reset #2"), "look" to false))
    ok("#2 taps the second match", p6.inputs().single().startsWith("input tap 750 1450"), p6.inputs().toString())
    r = t6.execute(call("screen_ui", "actions" to listOf("tap Reset"), "look" to false))
    ok("without #n the first one is used and the others are mentioned", r.output.contains("2 matches; used the first") && p6.inputs().last().startsWith("input tap 300 1450"), r.output)
    r = t6.execute(call("screen_ui", "actions" to listOf("tap Reset #5"), "look" to false))
    ok("a match number that is too high is explained", r.isError && r.output.contains("only 2 item(s) match"), r.output)

    // scrolling needs the screen size once
    val p7 = FakePhone(); val t7 = PhoneTools(p7, settings)
    r = t7.execute(call("screen_ui", "actions" to listOf("scroll down 2", "scroll up"), "look" to false))
    ok("scroll asks wm size once and builds its gestures from it", p7.system.count { it == "wm size" } == 1 && p7.system.last().contains("input swipe 540 1598 540 621 350") && p7.system.last().contains("input swipe 540 621 540 1598 350"), p7.system.toString())
    ok("a double scroll is two gestures", p7.system.last().lines().count { it.startsWith("input swipe") } == 3)

    // text that can't be typed fails before anything in its group runs
    val p8 = FakePhone(); val t8 = PhoneTools(p8, settings)
    r = t8.execute(call("screen_ui", "actions" to listOf("tap 5 5", "type Grüße"), "look" to false))
    ok("untypable text stops the group before the first tap", r.isError && p8.system.isEmpty() && r.output.contains("clipboard_set"), r.output + p8.system)

    // a bad step in the list stops everything before anything runs
    val p9 = FakePhone(); val t9 = PhoneTools(p9, settings)
    r = t9.execute(call("screen_ui", "actions" to listOf("tap 5 5", "dance")))
    ok("a bad step means nothing is run", r.isError && p9.system.isEmpty() && r.output.contains("Nothing was run"), r.output)

    // wait_for that never succeeds
    val p10 = FakePhone(); val t10 = PhoneTools(p10, settings)
    val t0 = System.nanoTime()
    r = t10.execute(call("screen_ui", "actions" to listOf("wait_for Never appears @1"), "look" to false))
    ok("wait_for gives up after its time", r.isError && r.output.contains("didn't appear within 1s") && (System.nanoTime() - t0) / 1_000_000 in 800..20_000, (System.nanoTime() - t0) / 1_000_000)

    // the screen can't be read
    val p11 = FakePhone().also { it.dumpFailure = "ERROR: null root node returned by UiTestAutomationBridge." }; val t11 = PhoneTools(p11, settings)
    r = t11.execute(call("screen_ui"))
    ok("an unreadable screen is tried twice, then explained", p11.dumps == 2 && r.output.contains("Couldn't read the screen") && r.output.contains("system_screenshot"), "${p11.dumps} $r")

    // opening an app that isn't there
    val p12 = FakePhone().also { it.systemHandler = { c -> if (c.startsWith("monkey")) ShellOut(0, "** No activities found to run, monkey aborted.\n", "") else null } }; val t12 = PhoneTools(p12, settings)
    r = t12.execute(call("screen_ui", "actions" to listOf("open_app com.nope.app", "tap 1 2"), "look" to false))
    ok("a missing app is explained and nothing follows", r.isError && r.output.contains("couldn't open com.nope.app") && p12.inputs().size == 1, r.output)

    // input failing in the shell
    val p13 = FakePhone().also { it.systemHandler = { c -> if (c.startsWith("input tap")) ShellOut(1, "", "Error: Injecting input events requires permission") else null } }; val t13 = PhoneTools(p13, settings)
    r = t13.execute(call("screen_ui", "actions" to listOf("tap 1 2"), "look" to false))
    ok("a shell failure is shown with its reason", r.isError && r.output.contains("FAILED: exit 1: Error: Injecting input events requires permission"), r.output)

    // url
    val p14 = FakePhone(); val t14 = PhoneTools(p14, settings)
    r = t14.execute(call("screen_ui", "actions" to listOf("url https://example.com/?a=1&b=2"), "look" to false))
    ok("a link is opened through am with quotes", p14.system[0].startsWith("am start -a android.intent.action.VIEW -d 'https://example.com/?a=1&b=2'"), p14.system[0])

    // previews and one-line summaries
    var pv = tools.preview(call("screen_ui", "actions" to listOf("open_app com.android.settings", "tap Wi-Fi")))
    ok("the approval card lists the steps in order", pv.map { it.text } == listOf("Operates the screen through Shizuku, in this order:", "open_app com.android.settings", "tap Wi-Fi"), pv.map { it.text })
    pv = tools.preview(call("screen_ui"))
    ok("and says that a bare call reads the screen", pv.single().text.startsWith("Reads the names"))
    ok("running summaries", tools.runningSummary(call("screen_ui")) == "Reading the screen" && tools.runningSummary(call("screen_ui", "actions" to listOf("tap Wi-Fi", "wait 1"))) == "Screen: tap Wi-Fi (+1 more)" && tools.runningSummary(call("phone", "action" to "torch")) == "Phone: torch")

    // ---------------------------------------------------------------- phone
    val pp = FakePhone(); val tp = PhoneTools(pp, settings)
    pp.termuxHandler = { c -> if (c.contains("termux-battery-status")) ShellOut(0, "{\n  \"percentage\": 81,\n  \"status\": \"CHARGING\"\n}\n", "") else ShellOut(0, "", "") }
    r = tp.execute(call("phone", "action" to "battery"))
    ok("battery is read through Termux with a time limit", pp.termux == listOf("timeout 25 termux-battery-status") && r.output.contains("\"percentage\": 81") && !r.isError, pp.termux.toString() + r.output)
    r = tp.execute(call("phone", "action" to "toast", "text" to "Hello"))
    ok("an action with no output says what it did", r.output == "Done: Show a toast: Hello." && pp.termux.last() == "timeout 25 termux-toast 'Hello'", r.output)
    pp.termuxHandler = { ShellOut(127, "", "bash: termux-battery-status: command not found") }
    r = tp.execute(call("phone", "action" to "battery"))
    ok("a missing termux-api is explained with the fix", r.isError && r.output.contains("ensure_tools") && r.summary == "Termux:API unavailable", r.output)
    pp.termuxHandler = { ShellOut(124, "", "", timedOut = true) }
    r = tp.execute(call("phone", "action" to "battery"))
    ok("a silent Termux:API is explained", r.isError && r.output.contains("Termux:API Android app"), r.output)
    pp.termuxHandler = { ShellOut(null, "", "", error = "The Aurora bridge in Termux isn't running.") }
    r = tp.execute(call("phone", "action" to "battery"))
    ok("a stopped bridge is reported as it is", r.isError && r.output.contains("bridge in Termux isn't running"), r.output)
    pp.termuxHandler = { ShellOut(0, "x".repeat(50_000), "") }
    r = tp.execute(call("phone", "action" to "contacts"))
    ok("very long output is cut and says so", r.output.length < 21_000 && r.output.contains("more characters not shown"))
    r = tp.execute(call("phone", "action" to "explode"))
    ok("an unknown action lists the known ones", r.isError && r.output.contains("battery"), r.output)
    pv = tp.preview(call("phone", "action" to "sms_send", "title" to "+491701234567", "text" to "see you at 8"))
    ok("the approval card for a message shows who and what", pv.map { it.text } == listOf("Termux:API", "Send a text message to +491701234567: see you at 8"), pv.map { it.text })

    // ---------------------------------------------------------------- ensure_tools
    val pe = FakePhone(); val te = PhoneTools(pe, settings)
    pe.termuxHandler = { "node: missing\nffmpeg: installed\n".let { out -> ShellOut(0, out, "") } }
    r = te.execute(call("ensure_tools", "tools" to listOf("node", "ffmpeg")))
    ok("check only: reports and says how to install", r.output.contains("Already installed: ffmpeg") && r.output.contains("Missing: node (call again with install=true") && !r.isError && r.summary == "1 tools missing", r.output)
    ok("the script it sent only checks", pe.termux.single().contains("INSTALL=0") && pe.termux.single().contains("c0() {") && pe.termux.single().contains("run_one 0 node") && !pe.termux.single().contains("run_one 2"), pe.termux.single().take(300))
    pe.termuxHandler = { ShellOut(0, "node: installed now\nffmpeg: FAILED (exit 100)\n    E: Unable to locate package ffmpeg\n", "") }
    r = te.execute(call("ensure_tools", "tools" to listOf("node", "ffmpeg"), "install" to true))
    ok("install: reports what happened", r.output.contains("Installed now: node") && r.output.contains("Failed: ffmpeg") && r.output.contains("Unable to locate package ffmpeg") && r.output.contains("pkg search"), r.output)
    ok("a failure makes the result an error", r.isError && r.summary == "1 tools failed to install")
    pe.termuxHandler = { ShellOut(0, "node: installed now\n", "") }
    r = te.execute(call("ensure_tools", "tools" to listOf("node"), "install" to true))
    ok("a clean install is not an error and names what came in", !r.isError && r.summary == "Installed node", r.output)
    pe.termuxHandler = { ShellOut(124, "node: installed now\n", "", timedOut = true) }
    r = te.execute(call("ensure_tools", "tools" to listOf("node", "ffmpeg"), "install" to true))
    ok("running out of time says what wasn't reached and how to recover", r.isError && r.output.contains("1 of 2 tools weren't reached") && r.output.contains("dpkg --configure -a"), r.output)
    r = te.execute(call("ensure_tools", "tools" to listOf("node", "rm -rf ~")))
    ok("an unknown tool never reaches a shell", r.isError && r.output.contains("Unknown tool") && pe.termux.size == 4, r.output)
    pe.termuxHandler = { ShellOut(0, Toolbox.IDS.joinToString("\n") { "$it: installed" } + "\n", "") }
    r = te.execute(call("ensure_tools"))
    ok("no tools means all, and all present is a clean answer", !r.isError && r.summary == "All ${Toolbox.IDS.size} tools installed", r.summary)
    pv = te.preview(call("ensure_tools", "tools" to listOf("node"), "install" to true))
    ok("the approval card shows the install command", pv.map { it.text } == listOf("Installs in Termux whatever of these is missing:", "pkg install -y nodejs-lts"), pv.map { it.text })
    ok("undo has nothing to do", te.undo("x") == "Nothing to undo.")

    // ---------------------------------------------------------------- touch input through the tool
    val pt = FakePhone(); val tt = PhoneTools(pt, settings)
    r = tt.execute(call("screen_ui", "actions" to listOf("tap 50% 50%", "hold 100 200 1000", "double_tap 10% 10%", "drag 100 900 100 300", "touch down 5 6", "touch move 5 60", "touch up 5 60", "combo ctrl+a", "clear"), "look" to false))
    ok("touch steps run as one shell call", !r.isError && pt.system.size == 2 && pt.system[0] == "wm size", pt.system.toString())
    val script = pt.system.last()
    ok("percent taps become pixels of the real screen", script.contains("input tap 539 1109"), script)
    ok("hold stays on the spot for its time", script.contains("input swipe 100 200 100 200 1000"))
    ok("a double tap is two taps", script.contains("input tap 107 221\ninput tap 107 221"), script)
    ok("drag uses drag and drop", script.contains("input draganddrop 100 900 100 300 800"))
    ok("raw touch events go in order", script.indexOf("input motionevent DOWN 5 6") in 0 until script.indexOf("input motionevent MOVE 5 60") && script.indexOf("input motionevent MOVE 5 60") < script.indexOf("input motionevent UP 5 60"), script)
    ok("combo presses the keys together", script.contains("input keycombination 113 29"))
    ok("clear selects all and deletes", script.contains("input keycombination 113 29\ninput keyevent 67"), script)
    ok("every touch step is reported", r.output.contains("2. hold 100 200 1000 → done") && r.output.contains("9. clear → done"), r.output)

    val pa = FakePhone(); val ta = PhoneTools(pa, settings)
    r = ta.execute(call("screen_ui", "actions" to listOf("open_app com.android.settings", "aurora"), "look" to false))
    ok("aurora can't come back when its name is unknown", r.isError && r.output.contains("package name isn't known"), r.output)
    class OwnPhone : PhoneBackend by pa { override fun appPackage(): String = "com.aurora.agent" }
    val po = OwnPhone(); val to = PhoneTools(po, settings)
    r = to.execute(call("screen_ui", "actions" to listOf("aurora"), "look" to false))
    ok("aurora brings the app back with its launcher", !r.isError && pa.system.last().startsWith("monkey -p com.aurora.agent -c android.intent.category.LAUNCHER 1"), pa.system.toString())
    ok("and says so", r.output.contains("Aurora is in front again"), r.output)

    // ---------------------------------------------------------------- device_control
    val pd = FakePhone(); val td = PhoneTools(pd, settings)
    ok("reading never asks", modes.all { gate(call("device_control", "action" to "foreground"), it) == Gate.ALLOW && gate(call("device_control", "action" to "screen_info"), it) == Gate.ALLOW })
    ok("a read-out of the volume never asks", modes.all { gate(call("device_control", "action" to "volume"), it) == Gate.ALLOW })
    ok("brightness follows the command rules", modes.all { gate(call("device_control", "action" to "brightness", "value" to "100"), it) == gateFor(ToolKind.EXEC, it) })
    ok("Wi-Fi always asks and is blocked in read-only", gate(call("device_control", "action" to "wifi", "value" to "off"), PermissionMode.FULL_AUTO) == Gate.ASK && gate(call("device_control", "action" to "wifi", "value" to "off"), PermissionMode.READ_ONLY) == Gate.BLOCK)
    ok("mobile data and airplane mode always ask too", listOf("mobile_data", "airplane").all { gate(call("device_control", "action" to it, "value" to "off"), PermissionMode.FULL_AUTO) == Gate.ASK })
    ok("a malformed call simply fails when run", gate(call("device_control", "action" to "wifi"), PermissionMode.FULL_AUTO) == Gate.ALLOW && td.execute(call("device_control", "action" to "wifi")).isError)
    r = td.execute(call("device_control", "action" to "brightness", "value" to "128"))
    ok("brightness runs two settings", !r.isError && pd.system.last() == "settings put system screen_brightness_mode 0\nsettings put system screen_brightness 128" && r.output == "Done: Brightness 128 of 255.", pd.system.toString() + r.output)
    r = td.execute(call("device_control", "action" to "force_stop", "package" to "com.example.app; reboot"))
    ok("a package with shell syntax never reaches the shell", r.isError && pd.system.none { it.contains("reboot") }, r.output)
    pd.systemHandler = { c -> if (c.startsWith("dumpsys activity")) ShellOut(0, "  mResumedActivity: ActivityRecord{1 u0 com.android.settings/.Settings t5}\n", "") else null }
    r = td.execute(call("device_control", "action" to "foreground"))
    ok("foreground returns what the phone said", !r.isError && r.output.contains("com.android.settings"), r.output)
    pd.systemHandler = { c -> if (c.startsWith("svc wifi")) ShellOut(0, "", "Exception occurred while executing 'wifi': SecurityException") else null }
    r = td.execute(call("device_control", "action" to "wifi", "value" to "on"))
    ok("a refusal printed on stderr is not reported as success", r.isError && r.output.contains("SecurityException"), r.output)
    pd.systemHandler = { null }
    pd.problem = "Shizuku is not running. Connect it in Settings → Device access."
    r = td.execute(call("device_control", "action" to "screen", "value" to "off"))
    ok("without Shizuku nothing is run", r.isError && r.output.contains("Settings → Device access"), r.output)
    pd.problem = null
    val pg = FakePhone(); val tg = PhoneTools(object : PhoneBackend by pg { override fun appPackage(): String = "com.aurora.agent" }, settings)
    r = tg.execute(call("device_control", "action" to "force_stop", "package" to "com.aurora.agent"))
    ok("Aurora can't stop itself", r.isError && r.output.contains("Aurora itself") && pg.system.isEmpty(), r.output)
    r = tg.execute(call("device_control", "action" to "force_stop", "package" to "com.aurora.agent.debug"))
    ok("nor its debug build", r.isError && pg.system.isEmpty(), r.output)
    var pv2 = td.preview(call("device_control", "action" to "wifi", "value" to "off"))
    ok("the approval card names the change", pv2.map { it.text } == listOf("Phone setting (Shizuku)", "Wi-Fi off"), pv2.map { it.text })
    ok("the running line says what is happening", td.runningSummary(call("device_control", "action" to "rotation", "value" to "landscape")) == "Phone: Rotation locked to landscape")

    // the builder on its own
    fun built(a: String, vararg kv: Pair<String, String>) = DeviceControl.build(a, kv.toMap())
    fun badDc(a: String, vararg kv: Pair<String, String>) = try { DeviceControl.build(a, kv.toMap()); null } catch (e: IllegalArgumentException) { e.message }
    ok("wifi on", built("wifi", "value" to "on").command == "svc wifi enable")
    ok("words for on and off are understood", listOf("ON", "true", "enable", "1").all { DeviceControl.onOff(it) == true } && listOf("Off", "false", "disable", "0").all { DeviceControl.onOff(it) == false } && DeviceControl.onOff("maybe") == null)
    ok("airplane mode", built("airplane", "value" to "off").command == "cmd connectivity airplane-mode disable")
    ok("dnd total is none", built("dnd", "value" to "total").command == "cmd notification set_dnd none")
    ok("an unknown dnd mode lists the choices", badDc("dnd", "value" to "loud")?.contains("off, priority, alarms or total") == true)
    ok("brightness auto", built("brightness", "value" to "auto").command == "settings put system screen_brightness_mode 1")
    ok("brightness out of range is refused", badDc("brightness", "value" to "300") != null && badDc("brightness", "value" to "-1") != null && badDc("brightness", "value" to "; reboot") != null)
    ok("rotation lock", built("rotation", "value" to "reverse_landscape").command.endsWith("user_rotation 3") && built("rotation", "value" to "auto").command == "settings put system accelerometer_rotation 1")
    ok("volume defaults to music", built("volume", "value" to "7").command == "cmd media_session volume --stream 3 --set 7")
    ok("volume names a stream", built("volume", "value" to "3", "stream" to "alarm").command.contains("--stream 4"))
    ok("volume without a value reads", built("volume").let { it.risk == ControlRisk.READ && it.command.endsWith("--get") })
    ok("a bad volume stream or level is refused", badDc("volume", "stream" to "x") != null && badDc("volume", "value" to "99") != null)
    ok("animations off sets three scales to 0", built("animations", "value" to "off").command.lines().let { l -> l.size == 3 && l.all { it.endsWith(" 0") && it.startsWith("settings put global ") } })
    ok("screen off is the sleep key", built("screen", "value" to "off").command == "input keyevent 223" && built("screen", "value" to "on").command == "input keyevent 224")
    ok("stay awake", built("stay_awake", "value" to "on").command == "svc power stayon true")
    ok("force_stop with a good package", built("force_stop", "package" to "com.example.app").command == "am force-stop com.example.app")
    ok("package names with shell syntax are refused", listOf("a b.c", "a.b;ls", "a.b\$(id)", "x", "a.b&&c.d", "").all { badDc("force_stop", "package" to it) != null })
    ok("risks: only network changes are the strictest", built("wifi", "value" to "on").risk == ControlRisk.NETWORK && built("bluetooth", "value" to "on").risk == ControlRisk.EFFECT && built("foreground").risk == ControlRisk.READ)
    ok("no action lists them all", badDc("")?.contains("wifi") == true && badDc("fly")?.contains("Unknown action") == true)
    ok("every listed action builds with sensible input", DeviceControl.NAMES.all { n -> runCatching { DeviceControl.build(n, mapOf("value" to (if (n in setOf("brightness")) "10" else if (n == "dnd") "off" else if (n == "rotation") "auto" else if (n == "volume") "5" else "on"), "package" to "com.example.app")) }.isSuccess })

    // ---------------------------------------------------------------- the background screen
    val pb = FakePhone(); val tb = PhoneTools(pb, settings)
    ok("looking, checking and the log never ask; start follows the command rules except in Auto-edit", modes.all { m -> listOf("status", "list", "look", "check", "logcat").all { gate(call("background_display", "action" to it), m) == Gate.ALLOW } && gate(call("background_display", "action" to "start"), m) == (if (m == PermissionMode.AUTO_EDIT) Gate.ALLOW else gateFor(ToolKind.EXEC, m)) })
    ok("installing an APK or wiping data always follows the command rules", modes.all { m -> gate(call("background_display", "action" to "launch", "package" to "a.b", "apk" to "/sdcard/a.apk"), m) == gateFor(ToolKind.EXEC, m) && gate(call("background_display", "action" to "launch", "package" to "a.b", "clear_data" to true), m) == gateFor(ToolKind.EXEC, m) })
    ok("screen_ui on a background screen runs freely in Auto-edit, the visible screen still asks", gate(call("screen_ui", "display" to 7), PermissionMode.AUTO_EDIT) == Gate.ALLOW && gate(call("screen_ui"), PermissionMode.AUTO_EDIT) == gateFor(ToolKind.EXEC, PermissionMode.AUTO_EDIT))
    ok("the catalog knows it", ToolCatalog.kind("background_display") == ToolKind.EXEC)
    r = tb.execute(call("background_display", "action" to "look"))
    ok("looking before starting is explained", r.isError && r.output.contains("No background screen is open"), r.output)
    r = tb.execute(call("background_display", "action" to "start"))
    ok("start returns the display number and how to use it", !r.isError && r.output.contains("Background screen 7 is open (720x1280)") && r.output.contains("display=7"), r.output)
    ok("start sets the resizable setting first and remembers the old one", pb.system.first() == "settings get global force_resizable_activities" && pb.system.contains("settings put global force_resizable_activities 1") && pb.displayStarts == 1, pb.system.toString())
    r = tb.execute(call("background_display", "action" to "status"))
    ok("status lists it", r.output.contains("Screen 7") && r.output.contains("720x1280"), r.output)
    r = tb.execute(call("background_display", "action" to "look"))
    ok("look returns a picture", !r.isError && r.images.size == 1, r.output)

    pb.system.clear()
    r = tb.execute(call("screen_ui", "display" to 7, "actions" to listOf("open_app com.android.settings", "tap 50% 50%", "key back", "type hi"), "look" to false))
    ok("open_app on a display uses am start --display", pb.system.first().startsWith("am start --display 7 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p com.android.settings"), pb.system.toString())
    val blind = pb.system.last()
    ok("input commands go to that display", blind.contains("input -d 7 tap 359 639") && blind.contains("input -d 7 keyevent 4") && blind.contains("input -d 7 text 'hi'"), blind)
    ok("no input command is left on the main screen", blind.lines().none { it.startsWith("input ") && !it.startsWith("input -d 7 ") }, blind)
    ok("the size comes from the open display, not wm size", pb.system.none { it == "wm size" || it.startsWith("wm size") }, pb.system.toString())
    ok("steps on the display succeed", !r.isError, r.output)

    pb.system.clear(); pb.dumpFailure = "ERROR: null root node returned by UiTestAutomationBridge."
    r = tb.execute(call("screen_ui", "display" to 7, "actions" to listOf("key home")))
    ok("when its text can't be read the note says so and a picture comes along", r.images.size == 1 && r.output.contains("Couldn't read the text of display 7") && !r.isError, r.output)
    ok("the dump asked for that display", pb.system.any { it.contains("uiautomator dump --display 7 --compressed") }, pb.system.toString())
    pb.dumpFailure = null
    r = tb.execute(call("screen_ui", "display" to 7, "actions" to listOf("aurora"), "look" to false))
    ok("the aurora step does not apply to a background screen", r.isError && r.output.contains("doesn't apply to a background screen"), r.output)
    r = tb.execute(call("screen_ui", "display" to 0, "actions" to listOf("key home")))
    ok("a bad display number is refused", r.isError && r.output.contains("display must be"), r.output)
    pb.system.clear()
    r = tb.execute(call("screen_ui", "actions" to listOf("tap 5 6"), "look" to false))
    ok("without display everything is as before", pb.system.single() == "input tap 5 6\nsleep 0.35", pb.system.toString())

    r = tb.execute(call("background_display", "action" to "stop"))
    ok("stop closes it and puts the setting back", !r.isError && pb.displayStops >= 1 && pb.system.last().startsWith("settings "), pb.system.toString())
    r = tb.execute(call("background_display", "action" to "status"))
    ok("and status agrees", r.output == "No background screen is open.")

    val pf = FakePhone().also { it.displayFails = "Android refused the background screen (SecurityException)" }; val tf = PhoneTools(pf, settings)
    r = tf.execute(call("background_display", "action" to "start"))
    ok("a phone that refuses gets a plain explanation and the setting is restored", r.isError && r.output.contains("Android refused the background screen") && r.output.contains("visible screen still works") && pf.system.last().startsWith("settings "), r.output)
    r = tf.execute(call("background_display", "action" to "start", "width" to 50))
    ok("a silly size is refused", r.isError && r.output.contains("200 to 4000"), r.output)
    r = tf.execute(call("background_display", "action" to "dance"))
    ok("an unknown action is explained", r.isError && r.output.contains("start, launch, look, check"), r.output)
    val bare = object : PhoneBackend {
        override fun systemProblem(): String? = null
        override suspend fun system(command: String, timeoutSec: Int) = ShellOut(0, "", "")
        override suspend fun termux(command: String, timeoutSec: Int) = ShellOut(0, "", "")
    }
    val pn = FakePhone(); val tn = PhoneTools(bare, settings)
    r = tn.execute(call("background_display", "action" to "start"))
    ok("a backend without the feature says so", r.isError && r.output.contains("can't create a background screen"), r.output)
    pn.problem = "Shizuku is not running."
    ok("without Shizuku nothing starts", PhoneTools(pn, settings).execute(call("background_display", "action" to "start")).isError)

    playtest()

}

private suspend fun playtest() {
    var r: com.aurora.agent.model.ToolResult
    // ---------------------------------------------------------------- playtesting on background screens
    val pq = FakePhone()
    var alive = true
    var crashBuffer = ""
    pq.systemHandler = { c ->
        when {
            c.startsWith("pidof com.example.game") -> ShellOut(0, if (alive) "4242\n" else "", "")
            c.startsWith("cmd package resolve-activity") -> ShellOut(0, "priority=0 preferredOrder=0\ncom.example.game/.MainActivity\n", "")
            c.startsWith("am start --display") -> ShellOut(0, "Starting: Intent\nStatus: ok\nTotalTime: 812\nComplete\n", "")
            c.startsWith("pm install") -> ShellOut(0, "Success\n", "")
            c.startsWith("pm clear") -> ShellOut(0, "Success\n", "")
            c.startsWith("echo @@PID") -> ShellOut(0, "@@PID\n" + (if (alive) "4242\n" else "") + "@@CRASH\n" + crashBuffer + "@@EVENTS\n@@ERR\n" + (if (alive) "10-11 10:00:00.000 E/Game( 4242): texture missing\n" else "") + "@@END\n", "")
            else -> null
        }
    }
    val tq = PhoneTools(pq, settings)
    r = tq.execute(call("background_display", "action" to "start", "package" to "com.example.game", "label" to "Game"))
    ok("start with a package opens the screen and launches the app", !r.isError && r.output.contains("Background screen 7 is open") && r.output.contains("Started com.example.game/.MainActivity on screen 7") && r.output.contains("launch took 812 ms") && r.images.size == 1, r.output)
    ok("the launch force-stops first and uses the resolved launcher activity with -W", pq.system.contains("am force-stop com.example.game") && pq.system.any { it == "am start --display 7 -W -n com.example.game/.MainActivity" }, pq.system.toString())
    ok("the screen remembers its app for later checks", BackgroundScreens.of(pq).get(7)?.pkg == "com.example.game")
    r = tq.execute(call("background_display", "action" to "start", "label" to "Second"))
    ok("a second screen opens next to the first", !r.isError && r.output.contains("Background screen 8 is open") && BackgroundScreens.of(pq).open.value.size == 2, r.output)
    ok("the resizable setting is saved only once", pq.system.count { it == "settings get global force_resizable_activities" } == 1)
    r = tq.execute(call("background_display", "action" to "look"))
    ok("with two screens open, which one must be said", r.isError && r.output.contains("say which with display"), r.output)
    r = tq.execute(call("background_display", "action" to "look", "display" to 7, "frames" to 3, "interval_ms" to 200))
    ok("a burst of pictures for motion", !r.isError && r.images.size == 3 && r.output.contains("3 pictures 200 ms apart") && r.output.contains("frames/s"), r.output)
    r = tq.execute(call("background_display", "action" to "check", "display" to 7))
    ok("check: a healthy app", !r.isError && r.output.contains("Process: running (pid 4242)") && r.output.contains("Crash: none") && r.output.contains("texture missing") && r.summary.startsWith("com.example.game OK"), r.output)
    val checkScript = pq.system.last { it.startsWith("echo @@PID") }
    ok("check reads the logs from the launch on, as epoch seconds", Regex("logcat -d -b crash -v time -T \\d+\\.\\d{3}").containsMatchIn(checkScript), checkScript)
    alive = false
    crashBuffer = "10-11 10:00:01.000 E/AndroidRuntime( 4242): FATAL EXCEPTION: main\n10-11 10:00:01.000 E/AndroidRuntime( 4242): Process: com.example.game, PID: 4242\n10-11 10:00:01.000 E/AndroidRuntime( 4242): java.lang.NullPointerException: boom\n"
    r = tq.execute(call("background_display", "action" to "check", "display" to 7))
    ok("check: a crash is reported with its stack", r.isError && r.output.contains("NOT RUNNING") && r.output.contains("Crash: YES") && r.output.contains("NullPointerException: boom") && r.summary == "com.example.game crashed", r.output)
    alive = true; crashBuffer = ""
    pq.stats = { DisplayStats(100, 0.0, 1000, 5000, 2, 0, 3) }
    r = tq.execute(call("background_display", "action" to "check", "display" to 7))
    ok("check: a black screen is called out", r.isError && r.output.contains("BLACK SCREEN"), r.output)
    pq.stats = { pq.frames += 30; DisplayStats(pq.frames, 30.0, 1000, 10, 120, 40, 200) }

    pq.system.clear()
    r = tq.execute(call("background_display", "action" to "fuzz", "display" to 7, "count" to 130, "seed" to 42, "throttle_ms" to 50))
    val sent = pq.system.filter { it.contains("input -d 7 ") }
    ok("fuzz sends its events to that screen in chunks and checks the app between them", !r.isError && sent.size == 3 && sent.all { c -> c.lines().filter { it.startsWith("input") }.all { it.startsWith("input -d 7 ") } } && pq.system.count { it.startsWith("pidof com.example.game") } >= 3, pq.system.toString())
    ok("fuzz reports the seed and the health", r.output.contains("130 of 130 random events") && r.output.contains("seed 42") && r.output.contains("Crash: none"), r.output)
    ok("the same seed gives the same events", Fuzz.events(42, 50, 720, 1280, listOf("tap", "swipe")) == Fuzz.events(42, 50, 720, 1280, listOf("tap", "swipe")))
    ok("events stay inside the screen", Fuzz.events(7, 500, 720, 1280, listOf("tap", "swipe", "long")).all { e -> e.split(' ').drop(2).take(4).mapNotNull { it.toIntOrNull() }.chunked(2).all { (x, y) -> x in 0 until 720 && y in 0 until 1280 } })
    ok("back is opt-in", Fuzz.events(1, 300, 720, 1280, listOf("tap", "swipe")).none { it.contains("keyevent 4") } && Fuzz.events(1, 300, 720, 1280, listOf("tap", "back")).any { it.contains("keyevent 4") })
    r = tq.execute(call("background_display", "action" to "fuzz", "display" to 7, "kinds" to listOf("explode")))
    ok("an unknown fuzz kind is refused", r.isError && r.output.contains("unknown kind"), r.output)

    r = tq.execute(call("background_display", "action" to "logcat", "display" to 7, "level" to "W", "grep" to "texture"))
    val logScript = pq.system.last()
    ok("logcat filters by the app's pid, level and text", logScript.contains("--pid=") && logScript.contains("'*:W'") && logScript.contains("grep -i -F -- 'texture'"), logScript)
    r = tq.execute(call("background_display", "action" to "logcat", "display" to 7, "level" to "Q"))
    ok("a bad level is refused", r.isError)

    r = tq.execute(call("background_display", "action" to "launch", "display" to 8, "package" to "com.example.game", "apk" to "~/Download/game.apk", "clear_data" to true))
    ok("launch with apk installs from shared storage and clears data first", !r.isError && pq.system.any { it == "pm install -r -t '/sdcard/Download/game.apk'" } && pq.system.any { it == "pm clear com.example.game" } && r.output.contains("Installed /sdcard/Download/game.apk"), r.output + pq.system)
    r = tq.execute(call("background_display", "action" to "launch", "display" to 8, "package" to "com.example.game", "apk" to "/data/data/com.termux/files/home/app.apk"))
    ok("an APK in Termux's private folder is refused with how to fix it", r.isError && r.output.contains("Copy the APK to shared storage"), r.output)
    r = tq.execute(call("background_display", "action" to "launch", "display" to 8, "package" to "com.example.game; reboot"))
    ok("a package with shell syntax never reaches the shell", r.isError && pq.system.none { it.contains("reboot") }, r.output)

    r = tq.execute(call("background_display", "action" to "list"))
    ok("list shows both screens with their apps and frame rate", r.output.contains("2 background screen(s) open") && r.output.contains("Screen 7 \"Game\"") && r.output.contains("app com.example.game") && r.output.contains("frames/s"), r.output)
    // A phone whose uiautomator ignores --display answers with the main screen (1080x2220 here, not 720x1280).
    val handler = pq.systemHandler
    var displayDumps = 0
    pq.systemHandler = { c -> if (c.contains("uiautomator dump --display 7")) { displayDumps++; ShellOut(0, settingsScreen(), "") } else handler(c) }
    r = tq.execute(call("screen_ui", "display" to 7, "actions" to listOf("tap 10 10")))
    ok("the main screen's text is never passed off as the background screen's", !r.output.contains("Network & internet") && r.output.contains("can't read the text of background screen 7") && r.images.size == 1, r.output)
    ok("and the screen remembers it", BackgroundScreens.of(pq).get(7)?.textUnavailable == true)
    r = tq.execute(call("screen_ui", "display" to 7, "actions" to listOf("tap 50% 50%"), "look" to true))
    ok("it isn't asked again, and percentages use the background screen's real size", displayDumps == 1 && pq.system.any { it.contains("input -d 7 tap 359 639") }, pq.system.takeLast(3))
    pq.systemHandler = handler
    val tq2 = PhoneTools(pq, settings)
    r = tq2.execute(call("background_display", "action" to "look", "display" to 8))
    ok("a new tool object (the next turn) still knows the open screens", !r.isError && r.images.size == 1, r.output)
    pq.system.clear()
    r = tq.execute(call("background_display", "action" to "stop", "display" to 7))
    ok("stopping one screen leaves the other and the setting alone", !r.isError && r.output.contains("Still open: 8") && pq.system.none { it.startsWith("settings ") }, r.output + pq.system)
    r = tq.execute(call("background_display", "action" to "stop", "all" to true))
    ok("stopping the last puts the setting back", !r.isError && pq.system.any { it.startsWith("settings ") } && BackgroundScreens.of(pq).open.value.isEmpty(), pq.system.toString())
    val gone = FakePhone(); val tgone = PhoneTools(gone, settings)
    tgone.execute(call("background_display", "action" to "start"))
    gone.aliveList = emptyList()
    r = tgone.execute(call("background_display", "action" to "list"))
    ok("a screen the bridge forgot (bridge restart) is pruned", r.output == "No background screen is open." && BackgroundScreens.of(gone).open.value.isEmpty(), r.output)

    landscape()
}

/** A landscape app on a portrait screen: detected after launch and the screen turned; rotate by hand; input fallbacks. */
private suspend fun landscape() {
    var r: com.aurora.agent.model.ToolResult
    val resizes = ArrayList<String>()
    var letterboxed = true
    val base = FakePhone()
    base.systemHandler = { c ->
        when {
            c.startsWith("pidof ") -> ShellOut(0, "4242\n", "")
            c.startsWith("cmd package resolve-activity") -> ShellOut(0, "com.example.game/.MainActivity\n", "")
            c.startsWith("am start --display") -> ShellOut(0, "Status: ok\nComplete\n", "")
            else -> null
        }
    }
    var f = 0L
    base.stats = { f += 30; DisplayStats(f, 30.0, 1000, 10, 120, 40, 200, contentWidthPercent = 100, contentHeightPercent = if (letterboxed) 31 else 100) }
    val pl = object : PhoneBackend by base {
        override fun defaultScreen() = Triple(1080, 2220, 420)
        override suspend fun displayResize(display: Int, width: Int, height: Int, dpi: Int) { resizes += "$display:${width}x$height@$dpi" }
    }
    val tl = PhoneTools(pl, settings)
    r = tl.execute(call("background_display", "action" to "start", "package" to "com.example.game"))
    ok("a new screen gets the phone's own size", BackgroundScreens.of(pl).open.value.isNotEmpty() && r.output.contains("is open (1080x2220)"), r.output)
    ok("a letterboxed landscape app turns the screen to landscape", resizes == listOf("7:2220x1080@420") && r.output.contains("turned to 2220x1080"), resizes.toString() + " " + r.output)
    ok("the registry knows the new size (the live view turns with it)", BackgroundScreens.of(pl).get(7)?.let { it.width == 2220 && it.height == 1080 } == true)
    r = tl.execute(call("background_display", "action" to "rotate", "display" to 7))
    ok("rotate swaps width and height again", !r.isError && resizes.last() == "7:1080x2220@420" && BackgroundScreens.of(pl).get(7)?.width == 1080, r.output)
    letterboxed = false
    r = tl.execute(call("background_display", "action" to "launch", "display" to 7, "package" to "com.example.game"))
    ok("an app that fills the screen leaves it as it is", resizes.size == 2 && !r.output.contains("turned to"), resizes.toString())
    ok("a dark scene seen only once is not taken for landscape", DisplayStats(1, 1.0, 1, 1, 5, 0, 3, 100, 40).looksLetterboxedLandscape && !DisplayStats(1, 1.0, 1, 1, 5, 0, 3, 60, 40).looksLetterboxedLandscape && !DisplayStats(1, 1.0, 1, 1, 5, 0, 3).looksLetterboxedLandscape)
    BackgroundScreens.of(pl).clear()

    // Input from the live view: without the direct route the `input` command is used, and its failure is reported.
    val pi = FakePhone()
    pi.displayTouch(7, 10, 20, 10, 20, 40)
    pi.displayTouch(7, 10, 20, 300, 400, 250)
    pi.displayKey(7, 4)
    ok("a tap, a swipe and back go to that screen through input -d", pi.system == listOf("input -d 7 tap 10 20", "input -d 7 swipe 10 20 300 400 250", "input -d 7 keyevent 4"), pi.system.toString())
    pi.systemHandler = { ShellOut(1, "", "Error: display 7 not found") }
    val why = runCatching { pi.displayTouch(7, 1, 1, 1, 1, 40) }.exceptionOrNull()?.message
    ok("a failed input is reported, not swallowed", why == "Error: display 7 not found", why)
    ok("tests and backends without screen info keep the fixed 720x1280 default", FakePhone().defaultScreen() == Triple(720, 1280, 240))

    // screen_ui on a background screen with the direct route: real touches for taps, swipes, scrolls and keys, the shell for the rest.
    val touches = ArrayList<String>()
    val dbase = FakePhone()
    val pd = object : PhoneBackend by dbase {
        override fun hasDirectInput() = true
        override suspend fun displayTouch(display: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) { touches += "$display:$x1,$y1>$x2,$y2/$durationMs" }
        override suspend fun displayKey(display: Int, keyCode: Int) { touches += "$display:key$keyCode" }
    }
    BackgroundScreens.of(pd).add(BgScreen(9, 1080, 2220, 420, "Game", 0L))
    r = PhoneTools(pd, settings).execute(call("screen_ui", "display" to 9, "look" to false, "actions" to listOf("tap 540 1200", "long 10 20", "swipe 100 2000 100 400 300", "scroll down", "type hi", "key back", "tap 50% 50%")))
    ok("taps hold 80 ms, long presses 800, swipes and scrolls move, back is a key, all on that screen", !r.isError && touches == listOf("9:540,1200>540,1200/80", "9:10,20>10,20/800", "9:100,2000>100,400/300", "9:540,1598>540,621/350", "9:key4", "9:539,1109>539,1109/80"), touches.toString() + " " + r.output)
    ok("typing still goes through the shell, on that screen, in order", dbase.system.any { it.contains("input -d 9 text 'hi'") } && r.output.contains("5. type hi → done") && r.output.contains("7. tap 50% 50% → done"), dbase.system.toString() + r.output)
    val failing = object : PhoneBackend by FakePhone() {
        override fun hasDirectInput() = true
        override suspend fun displayTouch(display: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) { throw IllegalStateException("display 9 is gone") }
    }
    BackgroundScreens.of(failing).add(BgScreen(9, 1080, 2220, 420, "Game", 0L))
    r = PhoneTools(failing, settings).execute(call("screen_ui", "display" to 9, "look" to false, "actions" to listOf("tap 1 1", "key back")))
    ok("a touch that can't be sent stops the steps and says why", r.isError && r.output.contains("1. tap 1 1 → FAILED: display 9 is gone") && !r.output.contains("2. key back → done"), r.output)

    // The grid on the model's pictures
    ok("grid step: about ten lines across a phone screen", GridMath.step(1080, 2220) == 100 && GridMath.step(720, 1280) == 100 && GridMath.step(1440, 2960) == 200 && GridMath.step(400, 800) == 50)
    ok("grid lines stop before the edge", GridMath.lines(1080, 100) == (100..1000 step 100).toList() && GridMath.lines(100, 100).isEmpty())
}
