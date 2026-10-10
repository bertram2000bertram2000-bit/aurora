import com.aurora.agent.tools.PhoneActions
import com.aurora.agent.tools.PhoneRisk
import com.aurora.agent.tools.ScreenScript
import com.aurora.agent.tools.ScreenUi
import com.aurora.agent.tools.Selector
import com.aurora.agent.tools.Step
import com.aurora.agent.tools.Toolbox
import java.io.File

/*
 * Reading the screen (uiautomator XML → lines), finding things on it, the step language of screen_ui, the shell commands it
 * builds, the Termux:API commands of the phone tool and the ensure_tools script. Real processes where shell text matters.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: Any? = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

/** One `<node>` the way uiautomator writes it, all attributes, children inside. */
internal fun node(
    text: String = "", id: String = "", cls: String = "android.view.View", b: String = "[0,0][10,10]", desc: String = "",
    clickable: Boolean = false, longClickable: Boolean = false, scrollable: Boolean = false, checkable: Boolean = false, checked: Boolean = false,
    enabled: Boolean = true, focused: Boolean = false, password: Boolean = false, selected: Boolean = false,
    pkg: String = "com.android.settings", children: String = "",
): String =
    "<node index=\"0\" text=\"${esc(text)}\" resource-id=\"$id\" class=\"$cls\" package=\"$pkg\" content-desc=\"${esc(desc)}\" " +
        "checkable=\"$checkable\" checked=\"$checked\" clickable=\"$clickable\" enabled=\"$enabled\" focusable=\"$clickable\" focused=\"$focused\" " +
        "scrollable=\"$scrollable\" long-clickable=\"$longClickable\" password=\"$password\" selected=\"$selected\" bounds=\"$b\">$children</node>"

internal fun hierarchy(vararg top: String): String =
    "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation=\"0\">" + top.joinToString("") + "</hierarchy>UI hierchary dumped to: /dev/stdout"

/** A Settings-like screen with the cases that matter: containers whose text sits in children, a switch, a field, a password, entities. */
internal fun settingsScreen(): String = hierarchy(
    node(cls = "android.widget.FrameLayout", b = "[0,0][1080,2220]", children =
        node(text = "12:30", pkg = "com.android.systemui", cls = "android.widget.TextView", b = "[20,0][200,80]") +
        node(desc = "Navigate up", cls = "android.widget.ImageButton", b = "[0,100][150,250]", clickable = true) +
        node(text = "Settings", id = "com.android.settings:id/title", cls = "android.widget.TextView", b = "[200,120][500,230]") +
        node(desc = "Search settings", id = "com.android.settings:id/search", cls = "android.widget.ImageButton", b = "[900,100][1050,250]", clickable = true) +
        node(id = "com.android.settings:id/list", cls = "androidx.recyclerview.widget.RecyclerView", b = "[0,300][1080,2100]", scrollable = true, children =
            node(cls = "android.widget.LinearLayout", b = "[0,300][1080,520]", clickable = true, children =
                node(cls = "android.widget.ImageView", b = "[30,350][130,450]") +
                node(text = "Network & internet", cls = "android.widget.TextView", b = "[180,340][800,400]") +
                node(text = "Wi-Fi, mobile network, hotspot", cls = "android.widget.TextView", b = "[180,400][900,460]")) +
            node(cls = "android.widget.LinearLayout", b = "[0,520][1080,740]", clickable = true, children =
                node(text = "Connected devices", cls = "android.widget.TextView", b = "[180,560][800,620]") +
                node(text = "Bluetooth, pairing", cls = "android.widget.TextView", b = "[180,620][800,680]")) +
            node(cls = "android.widget.LinearLayout", b = "[0,740][1080,960]", clickable = true, children =
                node(text = "Airplane mode", cls = "android.widget.TextView", b = "[180,780][700,840]") +
                node(id = "android:id/switch_widget", cls = "android.widget.Switch", b = "[900,800][1040,900]", clickable = true, checkable = true, checked = false)) +
            node(text = "Tom & Jerry's \"Zoo\" <beta>", cls = "android.widget.TextView", b = "[180,1000][900,1060]") +
            node(text = "Search apps", id = "com.android.settings:id/query", cls = "android.widget.EditText", b = "[100,1100][980,1200]", clickable = true, focused = true) +
            node(text = "hunter2hunter2", id = "com.android.settings:id/pw", cls = "android.widget.EditText", b = "[100,1220][980,1320]", clickable = true, password = true) +
            node(text = "Reset", cls = "android.widget.Button", b = "[100,1400][500,1500]", clickable = true, enabled = false) +
            node(text = "Reset", cls = "android.widget.Button", b = "[550,1400][950,1500]", clickable = true) +
            node(text = "Off-screen row", cls = "android.widget.TextView", b = "[0,2300][1080,2400]") +
            node(text = "Collapsed", cls = "android.widget.TextView", b = "[0,0][0,0]"))),
)


fun main() {
    // ---------------------------------------------------------------- parsing
    val raw = settingsScreen()
    val screen = ScreenUi.parse(raw)!!
    ok("the screen parses", screen.nodes.size == 23, screen.nodes.size.toString())
    ok("its size comes from the root", screen.width == 1080 && screen.height == 2220, "${screen.width}x${screen.height}")
    ok("it is not cut", !screen.cut)
    ok("the app in front is not the system bar", screen.foreground == "com.android.settings", screen.foreground)
    val entity = screen.nodes.first { it.text.startsWith("Tom") }
    ok("XML entities are decoded", entity.text == "Tom & Jerry's \"Zoo\" <beta>", entity.text)
    ok("numeric entities are decoded too", ScreenUi.parse(hierarchy(node(text = "a").replace("text=\"a\"", "text=\"x&#65;&#x42;y\"")))!!.nodes[0].text == "xABy")
    ok("a password field's text is dropped at once", screen.nodes.first { it.id.endsWith("pw") }.text == "" && screen.nodes.first { it.id.endsWith("pw") }.password)
    ok("children know their parent", screen.nodes.first { it.text == "Airplane mode" }.parent == screen.nodes.indexOfFirst { it.cls.endsWith("LinearLayout") && it.top == 740 })
    ok("an error message is not a screen", ScreenUi.parse("ERROR: null root node returned by UiTestAutomationBridge.") == null)
    ok("empty output is not a screen", ScreenUi.parse("") == null)
    val cut = ScreenUi.parse(raw.substring(0, raw.indexOf("Connected devices") + 30))
    ok("a dump cut off in the middle of a tag still gives what came before", cut != null && cut.cut && cut.nodes.size > 6, cut?.nodes?.size.toString())
    val noClose = ScreenUi.parse(raw.substringBefore("</hierarchy>"))
    ok("a dump without its closing tag is marked as cut", noClose != null && noClose.cut)

    // ---------------------------------------------------------------- showing it
    val text = ScreenUi.render(screen)
    println(text.prependIndent("     | "))
    ok("the header names size, app and count", text.startsWith("Screen 1080x2220 · com.android.settings ·"), text.lines().first())
    ok("a container's label is made from what is inside it", text.contains("\"Network & internet / Wi-Fi, mobile network, hotspot\"  view  tap  (540,410)"), text)
    ok("the words inside it are not listed a second time", !text.contains("\"Network & internet\"  (") && !text.contains("\"Wi-Fi, mobile network, hotspot\"  ("))
    ok("an icon button is named by its description", text.contains("\"Navigate up\"  button") || text.contains("\"Navigate up\"  image"), text)
    ok("the switch shows its state, and its id when it has no label", text.contains("(no label)  toggle  off  (970,850)  id=switch_widget"), text)
    ok("the row around the switch is named by its text", text.contains("\"Airplane mode\"  view  tap  (540,850)"), text)
    ok("a plain text is listed with its position", text.contains("\"Settings\"  (350,175)"), text)
    ok("an input shows that it is one and that it has focus", text.contains("\"Search apps\"  input  focused  (540,1150)"), text)
    ok("a password field is marked and its text is not there", text.contains("(no label)  input  password  (540,1270)  id=pw") && !text.contains("hunter2"), text)
    ok("a disabled button is marked", text.contains("\"Reset\"  button  disabled  (300,1450)"), text)
    ok("a list says that it scrolls and does not borrow its rows' words", text.contains("(no label)  list  scrolls  (540,1200)  id=list"), text)
    ok("things off the screen are left out", !text.contains("Off-screen row"))
    ok("things without any area are left out", !text.contains("Collapsed"))
    ok("the status bar clock is still readable", text.contains("\"12:30\""))
    val short = ScreenUi.render(screen, 5)
    ok("the line limit is respected and said", short.lines().size == 7 && short.contains("more items not shown"), short)
    ok("a cut dump is said to be cut", ScreenUi.render(cut!!).contains("cut short"))
    ok("an empty screen says so", ScreenUi.render(ScreenUi.parse(hierarchy(node(b = "[0,0][1080,2220]")))!!).contains("nothing readable"))

    // ---------------------------------------------------------------- the on-device filter keeps what matters (run for real)
    val tmp = File.createTempFile("aurora-ui", ".xml").also { it.writeText(raw) }
    val filter = ScreenUi.DUMP_COMMAND.replace("uiautomator dump --compressed /dev/stdout", "cat '${tmp.path}'")
    val filtered = ProcessBuilder("sh", "-c", filter).redirectErrorStream(true).start().let { p -> p.inputStream.readBytes().toString(Charsets.UTF_8).also { p.waitFor() } }
    tmp.delete()
    ok("the filter makes the dump much smaller", filtered.length < raw.length * 0.6, "${filtered.length} of ${raw.length}")
    val screen2 = ScreenUi.parse(filtered)
    ok("and the filtered dump reads the same", screen2 != null && ScreenUi.render(screen2) == text, if (screen2 == null) "unparsable" else ScreenUi.render(screen2).take(300))
    ok("including disabled", screen2!!.nodes.count { !it.enabled } == 1)
    ok("and checkable/checked", screen2.nodes.first { it.checkable }.let { !it.checked })

    // ---------------------------------------------------------------- finding things
    val reset = ScreenUi.find(screen, Selector(Selector.Kind.TEXT, "reset"))
    ok("text matches ignore case and give every match in screen order", reset.size == 2 && reset[0].left == 100 && reset[1].left == 550)
    ok("exact matches come before partial ones", ScreenUi.find(screen, Selector(Selector.Kind.TEXT, "Settings")).first().text == "Settings")
    ok("a partial match works", ScreenUi.find(screen, Selector(Selector.Kind.TEXT, "airplane")).size == 1)
    ok("a description is found as text too", ScreenUi.find(screen, Selector(Selector.Kind.TEXT, "navigate up")).size == 1)
    ok("desc: looks at descriptions only", ScreenUi.find(screen, Selector(Selector.Kind.DESC, "Search settings")).size == 1 && ScreenUi.find(screen, Selector(Selector.Kind.DESC, "Airplane")).isEmpty())
    ok("id: matches the short name", ScreenUi.find(screen, Selector(Selector.Kind.ID, "switch_widget")).size == 1)
    ok("id: matches the full name", ScreenUi.find(screen, Selector(Selector.Kind.ID, "com.android.settings:id/search")).size == 1)
    ok("nothing matches nothing", ScreenUi.find(screen, Selector(Selector.Kind.TEXT, "no such thing")).isEmpty())
    ok("hidden (zero-size) things are not found", ScreenUi.find(screen, Selector(Selector.Kind.TEXT, "Collapsed")).isEmpty())
    ok("a password field can't be found by what was typed", ScreenUi.find(screen, Selector(Selector.Kind.TEXT, "hunter2")).isEmpty())

    val textInRow = screen.nodes.first { it.text == "Airplane mode" }
    val rowTarget = ScreenUi.tapTarget(screen, textInRow)
    ok("a text inside a row is tapped through the row", rowTarget.cx == 540 && rowTarget.cy == 850 && rowTarget.clickable, "${rowTarget.cx},${rowTarget.cy}")
    val btn = screen.nodes.first { it.text == "Reset" && it.enabled }
    ok("a tappable item is tapped itself", ScreenUi.tapTarget(screen, btn) === btn)
    val title = screen.nodes.first { it.text == "Settings" }
    ok("a text with nothing tappable around it is tapped itself", ScreenUi.tapTarget(screen, title) === title)
    val whole = ScreenUi.parse(hierarchy(node(b = "[0,0][1080,2220]", clickable = true, children = node(text = "Hi", b = "[10,10][200,100]"))))!!
    ok("a clickable that fills the screen is not used as the target", ScreenUi.tapTarget(whole, whole.nodes[1]) === whole.nodes[1])

    // ---------------------------------------------------------------- the step language
    fun steps(vararg s: String) = ScreenScript.parse(s.toList())
    fun refused(vararg s: String): String? = try { ScreenScript.parse(s.toList()); null } catch (e: IllegalArgumentException) { e.message }

    val t1 = steps("tap 540 1200")[0] as Step.TapAt
    ok("tap X Y is a point", t1.x == 540 && t1.y == 1200 && !t1.long)
    val t2 = steps("tap Wi-Fi settings")[0] as Step.TapFind
    ok("tap words looks for text", t2.sel.kind == Selector.Kind.TEXT && t2.sel.value == "Wi-Fi settings" && t2.sel.nth == 1)
    val t3 = steps("tap id:switch_widget #2")[0] as Step.TapFind
    ok("tap id: with #2 picks the second", t3.sel.kind == Selector.Kind.ID && t3.sel.value == "switch_widget" && t3.sel.nth == 2)
    val t4 = steps("tap \"Save\"")[0] as Step.TapFind
    ok("quotes are removed", t4.sel.value == "Save")
    val t5 = steps("tap 7")[0]
    ok("a single number is a calculator key, not a point", t5 is Step.TapFind && t5.sel.value == "7")
    val t6 = steps("long desc:Back")[0] as Step.TapFind
    ok("long and desc: combine", t6.long && t6.sel.kind == Selector.Kind.DESC && t6.sel.value == "Back")
    ok("long X Y is a long press at a point", (steps("longpress 10 20")[0] as Step.TapAt).long)
    val sw = steps("swipe 100 900 100 300")[0] as Step.Swipe
    ok("swipe has a default time", sw.ms == 300 && sw.y1 == 900)
    ok("swipe time is limited", (steps("swipe 1 2 3 4 99999")[0] as Step.Swipe).ms == 5000)
    ok("scroll has a direction and a count", (steps("scroll down 3")[0] as Step.Scroll).let { it.dir == "down" && it.times == 3 })
    ok("scroll count is limited", (steps("scroll up 99")[0] as Step.Scroll).times == 10)
    ok("type keeps the rest of the line as it is", (steps("type  hello   world ")[0] as Step.Type).text.let { it == "hello   world" || it == " hello   world" }, (steps("type  hello   world ")[0] as Step.Type).text)
    ok("key names and numbers work", (steps("key back")[0] as Step.Key).name == "back" && (steps("key 66")[0] as Step.Key).name == "66")
    ok("open_app takes a package", (steps("open_app com.android.settings")[0] as Step.OpenApp).pkg == "com.android.settings")
    ok("wait takes seconds", (steps("wait 1.5")[0] as Step.Wait).ms == 1500)
    ok("wait is limited to ten seconds", (steps("wait 60")[0] as Step.Wait).ms == 10_000)
    val wf = steps("wait_for Done @20")[0] as Step.WaitFor
    ok("wait_for has text and a time", wf.sel.value == "Done" && wf.seconds == 20)
    ok("wait_for defaults to ten seconds", (steps("wait_for Done")[0] as Step.WaitFor).seconds == 10)
    ok("a url keeps its text", (steps("url https://example.com/a?b=1&c=2")[0] as Step.OpenUrl).url == "https://example.com/a?b=1&c=2")

    ok("an unknown verb is explained", refused("fly away")?.contains("unknown action \"fly\"") == true, refused("fly away"))
    ok("the message names the step", refused("tap 1 2", "bogus")?.startsWith("Step 2 (\"bogus\")") == true, refused("tap 1 2", "bogus"))
    ok("a bad key is explained", refused("key banana")?.contains("unknown key") == true)
    ok("a bad package is explained", refused("open_app settings")?.contains("package name") == true)
    ok("a javascript url is refused", refused("url javascript:alert(1)") != null)
    ok("a file url is refused", refused("url file:///sdcard/a") != null)
    ok("a url with a space is refused", refused("url https://a b") != null)
    ok("negative coordinates are refused", refused("swipe -1 2 3 4") != null)
    ok("too many steps are refused", refused(*Array(41) { "wait 1" }) != null)
    ok("an empty tap is refused", refused("tap") != null)
    ok("nothing is run when one step is bad", refused("tap 1 2", "tap 3 4", "scroll sideways") != null)

    // ---------------------------------------------------------------- the shell text
    ok("tap", ScreenScript.tap(10, 20) == "input tap 10 20")
    ok("long press is a swipe on the spot", ScreenScript.longPress(10, 20) == "input swipe 10 20 10 20 800")
    ok("scroll down moves the finger up", ScreenScript.scroll("down", 1000, 2000) == "input swipe 500 1440 500 560 350", ScreenScript.scroll("down", 1000, 2000))
    ok("scroll up moves the finger down", ScreenScript.scroll("up", 1000, 2000) == "input swipe 500 560 500 1440 350")
    ok("scroll right moves the finger left", ScreenScript.scroll("right", 1000, 2000) == "input swipe 800 1000 200 1000 350")
    ok("keys", ScreenScript.key("back") == "input keyevent 4" && ScreenScript.key("66") == "input keyevent 66" && ScreenScript.key("notifications") == "cmd statusbar expand-notifications")
    ok("open app", ScreenScript.openApp("com.x.y") == "monkey -p com.x.y -c android.intent.category.LAUNCHER 1")
    ok("open url is quoted", ScreenScript.openUrl("https://a.b/c?d=e&f='g'") == "am start -a android.intent.action.VIEW -d 'https://a.b/c?d=e&f='\\''g'\\'''", ScreenScript.openUrl("https://a.b/c?d=e&f='g'"))
    ok("typing writes spaces as %s and quotes the rest", ScreenScript.type("it's a \$HOME & more") == listOf("input text 'it'\\''s%sa%s\$HOME%s&%smore'"), ScreenScript.type("it's a \$HOME & more").toString())
    ok("a newline becomes the Enter key", ScreenScript.type("a\nb") == listOf("input text 'a'", "input keyevent 66", "input text 'b'"))
    ok("a trailing newline presses Enter", ScreenScript.type("go\n") == listOf("input text 'go'", "input keyevent 66"))
    ok("non-ASCII can't be typed and says what to do", runCatching { ScreenScript.type("Grüße") }.exceptionOrNull()?.message?.contains("clipboard_set") == true)
    ok("%s can't be typed and says so", runCatching { ScreenScript.type("100%shot") }.exceptionOrNull()?.message?.contains("%s") == true)
    ok("wm size is read", ScreenUi.parseWmSize("Physical size: 1080x2220\n") == (1080 to 2220))
    ok("an override size wins", ScreenUi.parseWmSize("Physical size: 1080x2220\nOverride size: 720x1480\n") == (720 to 1480))
    ok("no size gives null", ScreenUi.parseWmSize("error") == null)

    // The text a model types reaches the shell as one argument, whatever it holds: run it for real.
    val nasty = "a b'c\"d\$(echo pwned);`id` & |x* ~"
    val cmd = ScreenScript.type(nasty).single().replace("input text", "printf %s")
    val shown = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start().let { p -> p.inputStream.readBytes().toString(Charsets.UTF_8).also { p.waitFor() } }
    ok("a hostile text arrives as plain characters", shown == nasty.replace(" ", "%s"), shown)
    val urlCmd = ScreenScript.openUrl("https://x.y/?a=1&b=\$(echo pwned)'").replace("am start -a android.intent.action.VIEW -d", "printf %s")
    val urlShown = ProcessBuilder("sh", "-c", urlCmd).redirectErrorStream(true).start().let { p -> p.inputStream.readBytes().toString(Charsets.UTF_8).also { p.waitFor() } }
    ok("a hostile url arrives as plain characters", urlShown == "https://x.y/?a=1&b=\$(echo pwned)'", urlShown)

    // ---------------------------------------------------------------- phone actions
    fun build(action: String, vararg kv: Pair<String, String>) = PhoneActions.build(action, mapOf(*kv))
    fun bad(action: String, vararg kv: Pair<String, String>): String? = try { PhoneActions.build(action, mapOf(*kv)); null } catch (e: IllegalArgumentException) { e.message }

    ok("battery", build("battery").command == "termux-battery-status" && build("battery").risk == PhoneRisk.READ)
    ok("notify quotes its texts", build("notify", "title" to "Hi 'you'", "text" to "It's \$5").command == "termux-notification --title 'Hi '\\''you'\\''' --content 'It'\\''s \$5'")
    ok("notify has a default title", build("notify", "text" to "x").command.contains("--title 'Aurora'"))
    ok("notify needs text", bad("notify")?.contains("text is required") == true)
    ok("vibrate defaults and limits", build("vibrate").command == "termux-vibrate -d 300 -f" && bad("vibrate", "value" to "999999") != null)
    ok("torch needs on or off", build("torch", "value" to "ON").command == "termux-torch on" && bad("torch", "value" to "maybe") != null)
    ok("brightness takes auto or 0-255", build("brightness", "value" to "auto").command == "termux-brightness auto" && build("brightness", "value" to "128").command == "termux-brightness 128" && bad("brightness", "value" to "300") != null)
    ok("volume_set names the stream", build("volume_set", "title" to "music", "value" to "7").command == "termux-volume music 7" && bad("volume_set", "title" to "x;rm", "value" to "1") != null)
    ok("sensors without a name lists them", build("sensors").command == "termux-sensor -l" && build("sensors", "value" to "light").command == "termux-sensor -s 'light' -n 1")
    ok("clipboard_get is personal", build("clipboard_get").risk == PhoneRisk.PRIVATE)
    ok("clipboard_set is an effect", build("clipboard_set", "text" to "x").risk == PhoneRisk.EFFECT)
    ok("contacts, sms and call log are personal", listOf("contacts", "sms_list", "call_log").all { build(it).risk == PhoneRisk.PRIVATE })
    ok("sms_list limits the count", build("sms_list", "value" to "5").command == "termux-sms-list -l 5" && bad("sms_list", "value" to "5000") != null)
    ok("sending a message is its own risk", build("sms_send", "title" to "+49 170 1234567", "text" to "hi").risk == PhoneRisk.SEND)
    ok("sms_send checks the number", bad("sms_send", "title" to "5; rm -rf /", "text" to "x") != null)
    ok("sms_send needs a text", bad("sms_send", "title" to "+491701234567") != null)
    ok("a photo is personal and writes a file", build("photo", "path" to "~/storage/shared/a.jpg").risk == PhoneRisk.PRIVATE_WRITE)
    ok("a ~ path becomes \$HOME", build("photo", "path" to "~/storage/shared/a b.jpg").command == "termux-camera-photo -c 0 \"\$HOME\"'/storage/shared/a b.jpg'", build("photo", "path" to "~/storage/shared/a b.jpg").command)
    ok("a path with .. is refused", bad("media_scan", "path" to "/sdcard/../data/x") != null)
    ok("a relative path is refused", bad("media_scan", "path" to "x.jpg") != null)
    ok("an unknown action lists the known ones", bad("explode")?.contains("battery") == true)
    ok("every action name builds or explains itself", PhoneActions.NAMES.all { n -> runCatching { PhoneActions.build(n, emptyMap()) }.let { it.isSuccess || it.exceptionOrNull() is IllegalArgumentException } })
    ok("the command is wrapped in a time limit", PhoneActions.wrap(build("battery")) == "timeout 25 termux-battery-status")
    ok("a missing command is explained", PhoneActions.missingApiHint(127, "")?.contains("ensure_tools") == true)
    ok("a silent timeout is explained", PhoneActions.missingApiHint(124, "")?.contains("Android app") == true)
    ok("a normal failure has no hint", PhoneActions.missingApiHint(1, "boom") == null)
    // The quoted texts reach the command as one argument each: run them for real.
    val q = build("toast", "text" to nasty).command.replace("termux-toast", "printf %s")
    val qShown = ProcessBuilder("sh", "-c", q).redirectErrorStream(true).start().let { p -> p.inputStream.readBytes().toString(Charsets.UTF_8).also { p.waitFor() } }
    ok("a hostile toast text arrives as plain characters", qShown == nasty, qShown)

    // ---------------------------------------------------------------- the toolbox script
    ok("the catalog has node first", Toolbox.IDS.first() == "node" && Toolbox.ENTRIES.first().install == "pkg install -y nodejs-lts")
    ok("ids are unique", Toolbox.IDS.toSet().size == Toolbox.IDS.size)
    ok("every id fits the report format", Toolbox.IDS.all { it.matches(Regex("[a-z0-9-]+")) })
    ok("no ids means all", Toolbox.select(emptyList()).size == Toolbox.ENTRIES.size && Toolbox.select(listOf("all")).size == Toolbox.ENTRIES.size)
    ok("ids pick in catalog order", Toolbox.select(listOf("ffmpeg", "node")).map { it.id } == listOf("node", "ffmpeg"))
    ok("an unknown id is refused with the list", runCatching { Toolbox.select(listOf("node", "evil; rm -rf ~")) }.exceptionOrNull()?.message?.contains("Known:") == true)
    val script = Toolbox.script(Toolbox.select(listOf("node", "ffmpeg")), install = false)
    ok("the script has no unexpanded markers", !script.contains('§'))
    ok("the script parses in bash", ProcessBuilder("bash", "-n", "-c", script).start().waitFor() == 0, script)
    ok("the whole catalog script parses in bash", ProcessBuilder("bash", "-n", "-c", Toolbox.script(Toolbox.ENTRIES, true)).start().waitFor() == 0)

    // Run it for real with fake pkg/apt-get/pip in a private PATH: node is found only after "installing" it.
    val root = java.nio.file.Files.createTempDirectory("aurora-toolbox").toFile()
    val bin = File(root, "bin").also { it.mkdirs() }
    val tmpDir = File(root, "tmp").also { it.mkdirs() }
    fun exe(name: String, body: String) = File(bin, name).also { it.writeText("#!/bin/sh\n$body\n"); it.setExecutable(true) }
    exe("pkg", "echo \"pkg \$*\" >> '${root.path}/calls'; case \"\$*\" in *nodejs-lts*) printf '#!/bin/sh\\n' > '${bin.path}/node'; printf '#!/bin/sh\\n' > '${bin.path}/npm'; chmod +x '${bin.path}/node' '${bin.path}/npm';; *ffmpeg*) echo 'E: Unable to locate package ffmpeg'; exit 100;; esac")
    for (tool in listOf("tail", "sed", "chmod")) java.nio.file.Files.createSymbolicLink(File(bin, tool).toPath(), File(listOf("/usr/bin/$tool", "/bin/$tool").first { File(it).exists() }).toPath())
    exe("apt-get", "echo \"apt-get \$*\" >> '${root.path}/calls'")
    fun runScript(sc: String): String {
        val pb = ProcessBuilder("bash", "-c", sc)
        pb.environment()["PATH"] = bin.path
        pb.environment()["TMPDIR"] = tmpDir.path
        pb.redirectErrorStream(true)
        val p = pb.start(); val out = p.inputStream.readBytes().toString(Charsets.UTF_8); p.waitFor(); return out
    }
    val sel = Toolbox.select(listOf("node", "ffmpeg"))
    val check = runScript(Toolbox.script(sel, install = false))
    ok("check only reports node and ffmpeg missing", check.lines().contains("node: missing") && check.lines().contains("ffmpeg: missing"), check)
    ok("and runs no installer", !File(root, "calls").exists())
    val inst = runScript(Toolbox.script(sel, install = true))
    ok("install puts node in", inst.lines().contains("node: installed now"), inst)
    ok("a failed package is reported with the reason", inst.contains("ffmpeg: FAILED (exit 100)") && inst.contains("Unable to locate package ffmpeg"), inst)
    val calls = File(root, "calls").readText()
    ok("the package lists are refreshed once", calls.lines().count { it.startsWith("apt-get update") } == 1, calls)
    ok("node is installed with the LTS package", calls.contains("pkg install -y nodejs-lts"))
    val again = runScript(Toolbox.script(sel, install = true))
    ok("a second run finds node installed and leaves it alone", again.lines().contains("node: installed") && File(root, "calls").readText().lines().count { it.contains("nodejs-lts") } == 1, again)
    val rep = Toolbox.parseReport(inst)
    ok("the report is read back", rep.installedNow == listOf("node") && rep.failed == listOf("ffmpeg"), "${rep.installedNow} ${rep.failed}")
    root.deleteRecursively()

    // ---------------------------------------------------------------- touch input: hold, double tap, drag, raw touch, percentages, combos
    val pc = steps("tap 50% 90%")[0] as Step.TapAt
    ok("a percentage tap is marked as percent", pc.pct && pc.x == 50 && pc.y == 90)
    ok("pixels stay pixels", !(steps("tap 50 90")[0] as Step.TapAt).pct)
    ok("tap with one percent is looked for as text", steps("tap 50%")[0] is Step.TapFind)
    ok("pixels and percentages can't be mixed", refused("tap 50% 90")?.contains("either pixels or percentages") == true, refused("tap 50% 90"))
    ok("over 100% is refused", refused("tap 120% 10%")?.contains("0% to 100%") == true)
    val sp = steps("swipe 10% 80% 10% 20% 500")[0] as Step.Swipe
    ok("a percentage swipe keeps its time", sp.pct && sp.x1 == 10 && sp.y2 == 20 && sp.ms == 500)
    ok("percent positions use the whole screen", ScreenScript.px(0, 1080, true) == 0 && ScreenScript.px(100, 1080, true) == 1079 && ScreenScript.px(50, 1081, true) == 540)
    ok("pixel positions pass through", ScreenScript.px(333, 1080, false) == 333)

    val h = steps("hold 300 400")[0] as Step.Hold
    ok("hold has a default time", h.ms == ScreenScript.HOLD_MS && h.x == 300)
    ok("hold takes a time and it is limited", (steps("hold 1 2 3000")[0] as Step.Hold).ms == 3000 && (steps("hold 1 2 999999")[0] as Step.Hold).ms == 10_000 && (steps("hold 1 2 5")[0] as Step.Hold).ms == 200)
    ok("hold works with percentages and a time", (steps("hold 50% 50% 2000")[0] as Step.Hold).let { it.pct && it.ms == 2000 })
    ok("hold without a point is explained", refused("hold")?.contains("hold needs x y") == true)
    ok("hold command keeps the finger on the spot", ScreenScript.hold(10, 20, 1500) == "input swipe 10 20 10 20 1500")

    val dt = steps("double_tap 200 300")[0] as Step.DoubleTap
    ok("double_tap has a point", dt.x == 200 && dt.y == 300 && !dt.pct)
    ok("double_tap needs two numbers", refused("double_tap 200")?.contains("double_tap needs x y") == true)

    val dr = steps("drag 100 900 100 300")[0] as Step.Drag
    ok("drag has a default time", dr.ms == ScreenScript.DRAG_MS && dr.y1 == 900)
    ok("drag time is limited", (steps("drag 1 2 3 4 10")[0] as Step.Drag).ms == 200 && (steps("drag 1 2 3 4 99999")[0] as Step.Drag).ms == 8000)
    ok("drag command is a drag and drop", ScreenScript.drag(1, 2, 3, 4, 800) == "input draganddrop 1 2 3 4 800")
    ok("drag needs four numbers", refused("drag 1 2 3")?.contains("drag needs") == true)

    val tc = steps("touch down 500 900", "touch MOVE 500 700", "touch up 500 700")
    ok("touch events are DOWN, MOVE, UP", tc.map { (it as Step.Touch).action } == listOf("DOWN", "MOVE", "UP"))
    ok("touch command is a motion event", ScreenScript.touch("DOWN", 5, 6) == "input motionevent DOWN 5 6")
    ok("a touch action must be known", refused("touch press 1 2")?.contains("touch needs down, move, up or cancel") == true)
    ok("a touch needs a position", refused("touch down")?.contains("needs x y") == true)
    ok("a percentage touch works", (steps("touch move 50% 25%")[0] as Step.Touch).pct)

    ok("ctrl+a is the modifier then the key", ScreenScript.combo("ctrl+a") == listOf(113, 29))
    ok("modifiers come first whatever the order", ScreenScript.combo("a+shift+ctrl") == listOf(59, 113, 29))
    ok("digits and named keys work", ScreenScript.combo("alt+tab") == listOf(57, 61) && ScreenScript.combo("ctrl+1") == listOf(113, 8))
    ok("combo command", ScreenScript.combo(listOf(113, 29)) == "input keycombination 113 29")
    ok("a combo needs two keys", refused("combo a")?.contains("2 to 4 keys") == true)
    ok("a combo of only modifiers is refused", refused("combo ctrl+shift")?.contains("besides the modifiers") == true)
    ok("an unknown key in a combo is named", refused("combo ctrl+banana")?.contains("\"banana\"") == true)
    ok("clear and aurora parse", steps("clear")[0] is Step.Clear && steps("aurora")[0] is Step.Aurora)
    ok("the unknown-verb message lists the new steps", refused("fly")?.contains("double_tap") == true && refused("fly")?.contains("aurora") == true)

    // ---------------------------------------------------------------- another display
    ok("dump command for the main screen is unchanged", ScreenUi.dumpCommand(null) == ScreenUi.DUMP_COMMAND)
    ok("dump command for a display names it", ScreenUi.dumpCommand(7).startsWith("uiautomator dump --display 7 --compressed /dev/stdout"), ScreenUi.dumpCommand(7))
    ok("input lines are redirected", ScreenScript.onDisplay("input tap 1 2", 7) == "input -d 7 tap 1 2" && ScreenScript.onDisplay("input keycombination 113 29", 3) == "input -d 3 keycombination 113 29")
    ok("other lines are left alone", ScreenScript.onDisplay("sleep 0.35", 7) == "sleep 0.35" && ScreenScript.onDisplay("cmd statusbar collapse", 7) == "cmd statusbar collapse")
    ok("an app is opened on a display with am start", ScreenScript.openAppOn("com.a.b", 7) == "am start --display 7 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p com.a.b")
    ok("a link can be opened on a display", ScreenScript.openUrl("https://x.y", 7) == "am start --display 7 -a android.intent.action.VIEW -d 'https://x.y'" && ScreenScript.openUrl("https://x.y") == "am start -a android.intent.action.VIEW -d 'https://x.y'")

    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
