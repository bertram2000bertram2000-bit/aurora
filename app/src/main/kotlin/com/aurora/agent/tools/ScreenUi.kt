package com.aurora.agent.tools

/*
 * Reading and operating the phone's screen as text. Pure Kotlin (no Android classes), so the parsing and the command building
 * are tested on a computer. PhoneTools runs what this builds through Shizuku's shell.
 */

/** One element of the screen as `uiautomator dump` reports it. */
class UiNode(
    val text: String,
    val desc: String,
    val id: String,
    val cls: String,
    val pkg: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val longClickable: Boolean,
    val scrollable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val enabled: Boolean,
    val focused: Boolean,
    val password: Boolean,
    val selected: Boolean,
    val depth: Int,
    val parent: Int,
) {
    val children = ArrayList<Int>()
    val cx: Int get() = (left + right) / 2
    val cy: Int get() = (top + bottom) / 2
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val label: String get() = text.ifBlank { desc }.trim()
    val shortId: String get() = id.substringAfter(":id/", id.substringAfterLast('/'))
    val editable: Boolean get() = cls.endsWith("EditText") || cls.endsWith("AutoCompleteTextView") || cls.endsWith("MultiAutoCompleteTextView")
    val interactive: Boolean get() = clickable || longClickable || scrollable || checkable || editable
    val hasArea: Boolean get() = width > 0 && height > 0
}

/** A parsed screen: [cut] is true when the dump ended early (the shell cuts long output). */
class Screen(val nodes: List<UiNode>, val width: Int, val height: Int, val cut: Boolean) {
    /** The app in front: the package of the first element that isn't the system bar, else the first element. */
    val foreground: String
        get() = nodes.firstOrNull { it.pkg.isNotEmpty() && it.pkg != "com.android.systemui" }?.pkg
            ?: nodes.firstOrNull { it.pkg.isNotEmpty() }?.pkg.orEmpty()
}

/** What to look for on the screen: the visible text or description, or the resource id; [nth] picks among several (1 = first). */
class Selector(val kind: Kind, val value: String, val nth: Int = 1) {
    enum class Kind { TEXT, ID, DESC }

    override fun toString(): String = (if (kind == Kind.TEXT) "" else kind.name.lowercase() + ":") + "\"" + value + "\"" + (if (nth > 1) " #$nth" else "")
}

object ScreenUi {
    const val DUMP_COMMAND = "uiautomator dump --compressed /dev/stdout 2>&1 | sed -e 's/ index=\"[0-9]*\"//g' -e 's/ enabled=\"false\"/ dis=\"1\"/g' " +
        "-e 's/ [a-z-]*=\"false\"//g' -e 's/ enabled=\"true\"//g' -e 's/ focusable=\"true\"//g' -e 's/ [a-z-]*=\"\"//g'"

    /** The dump command for another screen (the background screen) when [display] is set. */
    fun dumpCommand(display: Int?): String =
        if (display == null) DUMP_COMMAND else DUMP_COMMAND.replaceFirst("uiautomator dump ", "uiautomator dump --display $display ")

    // ------------------------------------------------------------ parsing

    /** Null when [raw] has no screen in it (an error message, or nothing). */
    fun parse(raw: String): Screen? {
        val start = raw.indexOf("<hierarchy")
        if (start < 0) return null
        val nodes = ArrayList<UiNode>()
        val stack = ArrayList<Int>()
        var i = start
        var cut = false
        var closed = false
        while (i < raw.length) {
            val lt = raw.indexOf('<', i)
            if (lt < 0) break
            if (raw.startsWith("</hierarchy", lt)) { closed = true; break }
            if (raw.startsWith("</node", lt)) {
                if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                val gt = raw.indexOf('>', lt)
                if (gt < 0) { cut = true; break }
                i = gt + 1
                continue
            }
            if (raw.startsWith("<node", lt) && lt + 5 < raw.length && (raw[lt + 5] == ' ' || raw[lt + 5] == '/' || raw[lt + 5] == '>')) {
                val attrs = HashMap<String, String>()
                var p = lt + 5
                var selfClosing = false
                var ended = false
                while (p < raw.length) {
                    while (p < raw.length && raw[p].isWhitespace()) p++
                    if (p >= raw.length) break
                    if (raw[p] == '/') { selfClosing = true; p++; continue }
                    if (raw[p] == '>') { p++; ended = true; break }
                    val eq = raw.indexOf('=', p)
                    if (eq < 0 || eq + 1 >= raw.length) break
                    val name = raw.substring(p, eq).trim()
                    val quote = raw[eq + 1]
                    if (quote != '"' && quote != '\'') break
                    val endQuote = raw.indexOf(quote, eq + 2)
                    if (endQuote < 0) break
                    attrs[name] = decode(raw.substring(eq + 2, endQuote))
                    p = endQuote + 1
                }
                if (!ended) { cut = true; break }
                val b = bounds(attrs["bounds"])
                val parent = stack.lastOrNull() ?: -1
                val secret = attrs["password"] == "true" // what is typed into a password field never leaves this function
                val node = UiNode(
                    text = if (secret) "" else attrs["text"].orEmpty(), desc = if (secret) "" else attrs["content-desc"].orEmpty(), id = attrs["resource-id"].orEmpty(),
                    cls = attrs["class"].orEmpty(), pkg = attrs["package"].orEmpty(),
                    left = b[0], top = b[1], right = b[2], bottom = b[3],
                    clickable = attrs["clickable"] == "true", longClickable = attrs["long-clickable"] == "true",
                    scrollable = attrs["scrollable"] == "true", checkable = attrs["checkable"] == "true",
                    checked = attrs["checked"] == "true",
                    enabled = attrs["enabled"] != "false" && attrs["dis"] != "1",
                    focused = attrs["focused"] == "true", password = attrs["password"] == "true", selected = attrs["selected"] == "true",
                    depth = stack.size, parent = parent,
                )
                nodes.add(node)
                val index = nodes.size - 1
                if (parent >= 0) nodes[parent].children.add(index)
                if (!selfClosing) stack.add(index)
                i = p
                continue
            }
            i = lt + 1
        }
        if (!closed) cut = true
        if (nodes.isEmpty()) return null
        val roots = nodes.filter { it.depth == 0 }
        val w = roots.maxOfOrNull { it.right } ?: nodes.maxOf { it.right }
        val h = roots.maxOfOrNull { it.bottom } ?: nodes.maxOf { it.bottom }
        return Screen(nodes, w, h, cut)
    }

    private fun bounds(s: String?): IntArray {
        val out = IntArray(4)
        if (s == null) return out
        val n = Regex("-?\\d+").findAll(s).map { it.value.toInt() }.toList()
        if (n.size >= 4) for (k in 0..3) out[k] = n[k]
        return out
    }

    private fun decode(s: String): String {
        if (s.indexOf('&') < 0) return s
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '&') {
                val semi = s.indexOf(';', i)
                if (semi in (i + 2)..(i + 9)) {
                    val e = s.substring(i + 1, semi)
                    val r: String? = when {
                        e == "amp" -> "&"
                        e == "lt" -> "<"
                        e == "gt" -> ">"
                        e == "quot" -> "\""
                        e == "apos" -> "'"
                        e.startsWith("#x") || e.startsWith("#X") -> e.substring(2).toIntOrNull(16)?.let { String(Character.toChars(it)) }
                        e.startsWith("#") -> e.substring(1).toIntOrNull()?.let { String(Character.toChars(it)) }
                        else -> null
                    }
                    if (r != null) { sb.append(r); i = semi + 1; continue }
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    /** "Physical size: 1080x2220" (and an "Override size:" line, which wins) from `wm size`. */
    fun parseWmSize(out: String): Pair<Int, Int>? {
        val m = Regex("(\\d+)\\s*x\\s*(\\d+)")
        val line = out.lines().lastOrNull { it.contains("Override size", true) && m.containsMatchIn(it) }
            ?: out.lines().firstOrNull { m.containsMatchIn(it) } ?: return null
        val g = m.find(line)!!.groupValues
        return g[1].toInt() to g[2].toInt()
    }

    // ------------------------------------------------------------ showing it to the model

    private fun kind(n: UiNode): String = when {
        n.editable -> "input"
        n.cls.endsWith("Switch") || n.cls.endsWith("CheckBox") || n.cls.endsWith("ToggleButton") || n.cls.endsWith("RadioButton") ||
            n.cls.endsWith("CompoundButton") || n.cls.endsWith("SwitchCompat") -> "toggle"
        n.cls.endsWith("Button") -> "button"
        n.cls.endsWith("ImageView") -> "image"
        n.cls.endsWith("TextView") -> "text"
        n.cls.endsWith("RecyclerView") || n.cls.endsWith("ListView") || n.cls.endsWith("ScrollView") || n.cls.endsWith("ViewPager") ||
            n.cls.endsWith("GridView") -> "list"
        n.checkable -> "toggle"
        else -> "view"
    }

    private fun clip(s: String, n: Int): String {
        val one = s.replace('\n', ' ').replace('\r', ' ').trim()
        return if (one.length <= n) one else one.take(n - 1) + "…"
    }

    /** What an unlabeled clickable container holds: the first few labels of what is inside it. */
    private fun derivedLabel(screen: Screen, start: Int, covered: BooleanArray): String {
        val parts = ArrayList<String>()
        val used = ArrayList<Int>()
        fun walk(i: Int) {
            for (c in screen.nodes[i].children) {
                val child = screen.nodes[c]
                if (child.interactive && child.label.isNotEmpty()) continue
                if (child.interactive) { walk(c); continue }
                if (child.label.isNotEmpty() && parts.size < 3 && child.hasArea) { parts.add(clip(child.label, 40)); used.add(c) }
                walk(c)
            }
        }
        walk(start)
        used.forEach { covered[it] = true }
        return parts.joinToString(" / ")
    }

    /** The screen as lines the model can act on: the label, what kind of control it is, its state and its centre. */
    fun render(screen: Screen, maxLines: Int = 250): String {
        val covered = BooleanArray(screen.nodes.size)
        val lines = ArrayList<String>()
        fun onScreen(n: UiNode) = n.hasArea && n.right > 0 && n.bottom > 0 && (screen.width <= 0 || n.left < screen.width) && (screen.height <= 0 || n.top < screen.height)
        for ((idx, n) in screen.nodes.withIndex()) {
            if (!onScreen(n)) continue
            if (n.interactive) {
                var label = n.label
                // A button or row with no text of its own is named by what is inside it; a scrolling list is not (it holds many things).
                if (label.isEmpty() && !n.scrollable && (n.clickable || n.longClickable || n.checkable)) label = derivedLabel(screen, idx, covered)
                else {
                    // the same words inside the container are not listed a second time
                    fun mark(i: Int) { for (c in screen.nodes[i].children) { if (!screen.nodes[c].interactive && screen.nodes[c].label == n.label) covered[c] = true; mark(c) } }
                    mark(idx)
                }
                val flags = ArrayList<String>()
                if (n.checkable) flags.add(if (n.checked) "on" else "off")
                if (n.clickable && kind(n) !in setOf("button", "toggle", "input")) flags.add("tap")
                if (n.longClickable) flags.add("long-press")
                if (n.scrollable) flags.add("scrolls")
                if (n.focused) flags.add("focused")
                if (n.selected) flags.add("selected")
                if (n.password) flags.add("password")
                if (!n.enabled) flags.add("disabled")
                val idPart = if (label.isEmpty() && n.shortId.isNotEmpty()) "  id=" + n.shortId else ""
                lines.add((if (label.isEmpty()) "(no label)" else "\"" + clip(label, 100) + "\"") + "  " + kind(n) + (if (flags.isEmpty()) "" else "  " + flags.joinToString(" ")) + "  (${n.cx},${n.cy})" + idPart)
            } else if (n.label.isNotEmpty() && !covered[idx]) {
                lines.add("\"" + clip(n.label, 100) + "\"  (${n.cx},${n.cy})")
            }
        }
        val shown = lines.take(maxLines)
        return buildString {
            append("Screen ${screen.width}x${screen.height} · ${screen.foreground.ifEmpty { "?" }} · ${shown.size} of ${lines.size} items")
            if (screen.cut) append(" · the dump was cut short (a very busy screen): scroll or open a smaller view")
            append('\n')
            shown.forEach { append(it).append('\n') }
            if (lines.size > shown.size) append("… ${lines.size - shown.size} more items not shown (raise limit, or scroll)\n")
            if (lines.isEmpty()) append("(nothing readable on the screen: it may be a game, a video, a secure screen, or still loading)\n")
        }.trimEnd()
    }

    // ------------------------------------------------------------ finding things

    /**
     * Where to tap for a found item: itself when it can be tapped, else the nearest tappable thing around it (a text inside a row
     * is tapped through the row), unless that is most of the screen.
     */
    fun tapTarget(screen: Screen, node: UiNode): UiNode {
        if (node.clickable || node.longClickable || node.checkable || node.editable) return node
        var p = node.parent
        while (p >= 0) {
            val a = screen.nodes[p]
            if (a.clickable && a.hasArea && (screen.width <= 0 || screen.height <= 0 || a.width.toLong() * a.height < screen.width.toLong() * screen.height * 6 / 10)) return a
            p = a.parent
        }
        return node
    }

    /** Everything that matches, best first: exact matches before partial ones, each in screen order. */
    fun find(screen: Screen, sel: Selector): List<UiNode> {
        val v = sel.value.trim()
        val visible = screen.nodes.filter { it.hasArea && it.right > 0 && it.bottom > 0 }
        return when (sel.kind) {
            Selector.Kind.ID -> visible.filter { it.id == v || it.shortId == v || it.id.endsWith("/$v") }
            Selector.Kind.DESC -> visible.filter { it.desc.equals(v, true) } + visible.filter { it.desc.contains(v, true) && !it.desc.equals(v, true) }
            Selector.Kind.TEXT -> {
                val exact = visible.filter { it.text.trim().equals(v, true) || it.desc.trim().equals(v, true) }
                exact + visible.filter { n -> n !in exact && (n.text.contains(v, true) || n.desc.contains(v, true)) }
            }
        }
    }
}

/** One step of a screen script. */
sealed interface Step {
    val source: String

    /** [pct]: x and y are percentages of the screen (0..100) instead of pixels. */
    class TapAt(override val source: String, val x: Int, val y: Int, val long: Boolean, val pct: Boolean = false) : Step
    class TapFind(override val source: String, val sel: Selector, val long: Boolean) : Step
    class Swipe(override val source: String, val x1: Int, val y1: Int, val x2: Int, val y2: Int, val ms: Int, val pct: Boolean = false) : Step
    /** Press, hold, then move: reorders a list, moves an icon. */
    class Drag(override val source: String, val x1: Int, val y1: Int, val x2: Int, val y2: Int, val ms: Int, val pct: Boolean) : Step
    /** Press and keep the finger down for [ms] without moving. */
    class Hold(override val source: String, val x: Int, val y: Int, val ms: Int, val pct: Boolean) : Step
    class DoubleTap(override val source: String, val x: Int, val y: Int, val pct: Boolean) : Step
    /** One raw touch event (DOWN, MOVE, UP or CANCEL): chain them for any gesture the other steps can't draw. */
    class Touch(override val source: String, val action: String, val x: Int, val y: Int, val pct: Boolean) : Step
    /** Keys pressed together, as key codes (modifiers first), e.g. ctrl+a. */
    class Combo(override val source: String, val codes: List<Int>) : Step
    /** Empties the focused text field. */
    class Clear(override val source: String) : Step
    /** Brings Aurora back to the front. */
    class Aurora(override val source: String) : Step
    class Scroll(override val source: String, val dir: String, val times: Int) : Step
    class Type(override val source: String, val text: String) : Step
    class Key(override val source: String, val name: String) : Step
    class OpenApp(override val source: String, val pkg: String) : Step
    class OpenUrl(override val source: String, val url: String) : Step
    class Wait(override val source: String, val ms: Int) : Step
    class WaitFor(override val source: String, val sel: Selector, val seconds: Int) : Step
}

/** The little language of screen_ui's `actions` list, and the shell commands behind each step. */
object ScreenScript {
    const val MAX_STEPS = 40
    const val MAX_TEXT = 500
    const val LONG_PRESS_MS = 800
    const val SETTLE_MS = 350

    val KEYS: Map<String, Int> = mapOf(
        "back" to 4, "home" to 3, "recents" to 187, "enter" to 66, "delete" to 67, "backspace" to 67, "forward_delete" to 112,
        "tab" to 61, "escape" to 111, "space" to 62, "power" to 26, "wake" to 224, "sleep" to 223, "volume_up" to 24, "volume_down" to 25,
        "mute" to 164, "menu" to 82, "search" to 84, "up" to 19, "down" to 20, "left" to 21, "right" to 22, "center" to 23,
        "copy" to 278, "cut" to 277, "paste" to 279, "play_pause" to 85, "next" to 87, "previous" to 88, "camera" to 27,
        "page_up" to 92, "page_down" to 93, "move_home" to 122, "move_end" to 123,
    )

    /** Keys that are not key events but status-bar commands. */
    private val BAR = mapOf(
        "notifications" to "cmd statusbar expand-notifications",
        "quick_settings" to "cmd statusbar expand-settings",
        "collapse" to "cmd statusbar collapse",
    )

    /** Keys that hold while another is pressed. */
    val MODIFIERS: Map<String, Int> = mapOf("ctrl" to 113, "control" to 113, "shift" to 59, "alt" to 57, "meta" to 117, "super" to 117)
    const val HOLD_MS = 1500
    const val DRAG_MS = 800

    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    private val URL_SCHEMES = setOf("http", "https", "geo", "tel", "mailto", "sms", "market")

    fun parse(lines: List<String>): List<Step> {
        if (lines.size > MAX_STEPS) throw IllegalArgumentException("At most $MAX_STEPS steps per call (got ${lines.size}). Split the work into several calls.")
        return lines.mapIndexed { i, raw ->
            try { step(raw.trim()) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("Step ${i + 1} (\"${raw.trim().take(60)}\"): ${e.message}") }
        }
    }

    /** [n] coordinates, all pixels or all percentages ("50% 80%"), then optionally a plain number of milliseconds. */
    private class Coords(val v: List<Int>, val pct: Boolean, val ms: Int?)

    private fun coords(rest: String, n: Int, allowMs: Boolean): Coords? {
        val parts = rest.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.size != n && !(allowMs && parts.size == n + 1)) return null
        val head = parts.take(n)
        val pct = head.all { it.endsWith("%") }
        if (!pct && head.any { it.endsWith("%") }) throw IllegalArgumentException("use either pixels or percentages for all coordinates, not both.")
        val v = head.map { (if (pct) it.dropLast(1) else it).toIntOrNull() ?: return null }
        val ms = if (parts.size > n) (parts[n].toIntOrNull() ?: return null) else null
        if (v.any { it < 0 }) throw IllegalArgumentException("coordinates can't be negative.")
        if (pct && v.any { it > 100 }) throw IllegalArgumentException("percentages go from 0% to 100%.")
        return Coords(v, pct, ms)
    }

    /** A pixel (or percent of [total]) position, never outside the screen. */
    fun px(v: Int, total: Int, pct: Boolean): Int = if (pct) ((total - 1).coerceAtLeast(0).toLong() * v / 100).toInt() else v

    private fun selector(rest: String): Selector {
        var s = rest.trim()
        if (s.isEmpty()) throw IllegalArgumentException("what should it look for? Give the visible text, desc:TEXT or id:NAME.")
        var nth = 1
        Regex("\\s#(\\d{1,2})$").find(s)?.let { nth = it.groupValues[1].toInt().coerceAtLeast(1); s = s.substring(0, it.range.first).trim() }
        val kind = when {
            s.startsWith("id:") -> { s = s.substring(3); Selector.Kind.ID }
            s.startsWith("desc:") -> { s = s.substring(5); Selector.Kind.DESC }
            s.startsWith("text:") -> { s = s.substring(5); Selector.Kind.TEXT }
            else -> Selector.Kind.TEXT
        }
        s = s.trim()
        if (s.length >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) s = s.substring(1, s.length - 1)
        if (s.isEmpty()) throw IllegalArgumentException("the text to look for is empty.")
        return Selector(kind, s, nth)
    }

    private fun step(src: String): Step {
        if (src.isEmpty()) throw IllegalArgumentException("empty step.")
        val verb = src.substringBefore(' ').lowercase()
        val rest = if (src.contains(' ')) src.substring(src.indexOf(' ') + 1) else ""
        return when (verb) {
            "tap", "click", "long", "longpress", "long_press" -> {
                val long = verb.startsWith("long")
                val xy = coords(rest, 2, false)
                // Two numbers are a point (50% 80% too); anything else (a single number such as a calculator key, or words) is looked for on the screen.
                if (xy != null) Step.TapAt(src, xy.v[0], xy.v[1], long, xy.pct) else Step.TapFind(src, selector(rest), long)
            }
            "swipe" -> {
                val c = coords(rest, 4, true) ?: throw IllegalArgumentException("swipe needs x1 y1 x2 y2 and optionally the time in milliseconds.")
                Step.Swipe(src, c.v[0], c.v[1], c.v[2], c.v[3], (c.ms ?: 300).coerceIn(50, 5000), c.pct)
            }
            "drag" -> {
                val c = coords(rest, 4, true) ?: throw IllegalArgumentException("drag needs x1 y1 x2 y2 and optionally the time in milliseconds.")
                Step.Drag(src, c.v[0], c.v[1], c.v[2], c.v[3], (c.ms ?: DRAG_MS).coerceIn(200, 8000), c.pct)
            }
            "hold" -> {
                val c = coords(rest, 2, true) ?: throw IllegalArgumentException("hold needs x y and optionally the time in milliseconds (default $HOLD_MS).")
                Step.Hold(src, c.v[0], c.v[1], (c.ms ?: HOLD_MS).coerceIn(200, 10_000), c.pct)
            }
            "double_tap", "doubletap", "double" -> {
                val c = coords(rest, 2, false) ?: throw IllegalArgumentException("double_tap needs x y (pixels, or percentages like 50% 40%).")
                Step.DoubleTap(src, c.v[0], c.v[1], c.pct)
            }
            "touch" -> {
                val action = rest.trim().substringBefore(' ').uppercase()
                if (action !in setOf("DOWN", "MOVE", "UP", "CANCEL")) throw IllegalArgumentException("touch needs down, move, up or cancel, then x y: touch down 500 900.")
                val c = coords(rest.trim().substringAfter(' ', ""), 2, false) ?: throw IllegalArgumentException("touch $action needs x y.")
                Step.Touch(src, action, c.v[0], c.v[1], c.pct)
            }
            "combo", "chord" -> Step.Combo(src, combo(rest))
            "clear", "clear_field" -> Step.Clear(src)
            "aurora", "back_to_aurora" -> Step.Aurora(src)
            "scroll" -> {
                val parts = rest.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                val dir = parts.firstOrNull()?.lowercase() ?: throw IllegalArgumentException("scroll needs a direction: up, down, left or right.")
                if (dir !in setOf("up", "down", "left", "right")) throw IllegalArgumentException("direction must be up, down, left or right.")
                val times = if (parts.size > 1) (parts[1].toIntOrNull() ?: throw IllegalArgumentException("the number of scrolls must be a number.")) else 1
                Step.Scroll(src, dir, times.coerceIn(1, 10))
            }
            "type", "text", "input" -> {
                if (rest.isEmpty()) throw IllegalArgumentException("type needs the text to enter.")
                if (rest.length > MAX_TEXT) throw IllegalArgumentException("at most $MAX_TEXT characters per type step.")
                Step.Type(src, rest)
            }
            "key", "press" -> {
                val k = rest.trim().lowercase()
                if (k.isEmpty()) throw IllegalArgumentException("key needs a name (${KEYS.keys.take(12).joinToString(", ")}, …) or a number.")
                if (k !in KEYS && k !in BAR && (k.toIntOrNull() ?: -1) !in 0..400) throw IllegalArgumentException("unknown key \"$k\". Known: ${(KEYS.keys + BAR.keys).joinToString(", ")}, or a key code number.")
                Step.Key(src, k)
            }
            "open_app", "open", "launch" -> {
                val p = rest.trim()
                if (!PACKAGE.matches(p)) throw IllegalArgumentException("open_app needs a package name like com.android.settings (find it with device_apps).")
                Step.OpenApp(src, p)
            }
            "url", "open_url" -> {
                val u = rest.trim()
                val scheme = u.substringBefore(':', "").lowercase()
                if (scheme !in URL_SCHEMES || u.any { it.isWhitespace() || it.code < 32 }) throw IllegalArgumentException("url needs a link starting with ${URL_SCHEMES.joinToString(", ")} and no spaces.")
                Step.OpenUrl(src, u)
            }
            "wait", "sleep" -> {
                val s = rest.trim().toDoubleOrNull() ?: throw IllegalArgumentException("wait needs seconds, e.g. wait 1.5.")
                Step.Wait(src, (s * 1000).toInt().coerceIn(50, 10_000))
            }
            "wait_for", "waitfor" -> {
                var r = rest.trim()
                var seconds = 10
                Regex("\\s@(\\d{1,2})$").find(r)?.let { seconds = it.groupValues[1].toInt().coerceIn(1, 30); r = r.substring(0, it.range.first) }
                Step.WaitFor(src, selector(r), seconds)
            }
            else -> throw IllegalArgumentException("unknown action \"$verb\". Use tap, long, hold, double_tap, swipe, drag, touch, scroll, type, key, combo, clear, open_app, url, aurora, wait or wait_for.")
        }
    }

    // ------------------------------------------------------------ shell commands

    fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    fun tap(x: Int, y: Int) = "input tap $x $y"
    fun longPress(x: Int, y: Int) = "input swipe $x $y $x $y $LONG_PRESS_MS"
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int) = "input swipe $x1 $y1 $x2 $y2 $ms"

    /** The gesture for "scroll down" and so on: down = see what is further down, so the finger moves up. */
    fun scroll(dir: String, w: Int, h: Int): String {
        val (a, b) = scrollPoints(dir, w, h)
        return swipe(a.first, a.second, b.first, b.second, 350)
    }

    /** Start and end of the finger for a scroll in [dir] on a [w]x[h] screen. */
    fun scrollPoints(dir: String, w: Int, h: Int): Pair<Pair<Int, Int>, Pair<Int, Int>> {
        val cx = w / 2
        val cy = h / 2
        return when (dir) {
            "down" -> (cx to (h * 0.72).toInt()) to (cx to (h * 0.28).toInt())
            "up" -> (cx to (h * 0.28).toInt()) to (cx to (h * 0.72).toInt())
            "right" -> ((w * 0.8).toInt() to cy) to ((w * 0.2).toInt() to cy)
            else -> ((w * 0.2).toInt() to cy) to ((w * 0.8).toInt() to cy)
        }
    }

    /** "ctrl+shift+z" as key codes, modifiers first. */
    fun combo(spec: String): List<Int> {
        val names = spec.trim().lowercase().split('+').map { it.trim() }.filter { it.isNotEmpty() }
        if (names.size < 2 || names.size > 4) throw IllegalArgumentException("combo needs 2 to 4 keys joined with +, e.g. ctrl+a or alt+tab.")
        val mods = ArrayList<Int>()
        val keys = ArrayList<Int>()
        for (n in names) {
            val m = MODIFIERS[n]
            if (m != null) { mods.add(m); continue }
            val code = when {
                n.length == 1 && n[0] in 'a'..'z' -> 29 + (n[0] - 'a')
                n.length == 1 && n[0] in '0'..'9' -> 7 + (n[0] - '0')
                else -> KEYS[n] ?: n.toIntOrNull()?.takeIf { it in 0..400 } ?: throw IllegalArgumentException("unknown key \"$n\" in the combo.")
            }
            keys.add(code)
        }
        if (keys.isEmpty()) throw IllegalArgumentException("a combo needs a key besides the modifiers, e.g. ctrl+a.")
        return mods + keys
    }

    fun combo(codes: List<Int>) = "input keycombination " + codes.joinToString(" ")

    fun drag(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int) = "input draganddrop $x1 $y1 $x2 $y2 $ms"
    fun hold(x: Int, y: Int, ms: Int) = "input swipe $x $y $x $y $ms"
    fun touch(action: String, x: Int, y: Int) = "input motionevent $action $x $y"

    /** `input text` types ASCII only, writes a space as %s, and can't type the two characters "%s". */
    fun type(input: String): List<String> {
        val text = input.replace("\r", "")
        if (text.contains("%s")) throw IllegalArgumentException("the text contains \"%s\", which the phone's input command can't type literally.")
        val bad = text.firstOrNull { it != '\n' && (it.code < 32 || it.code > 126) }
        if (bad != null) throw IllegalArgumentException("\"$bad\" can't be typed with the phone's input command (ASCII only). Put the text on the clipboard with the phone tool (clipboard_set), focus the field, then use key paste.")
        val out = ArrayList<String>()
        val lines = text.split('\n')
        lines.forEachIndexed { i, line ->
            if (line.isNotEmpty()) out.add("input text " + quote(line.replace(" ", "%s")))
            if (i < lines.size - 1) out.add("input keyevent 66")
        }
        return out
    }

    fun key(name: String): String = BAR[name] ?: "input keyevent " + (KEYS[name] ?: name.toInt())

    fun openApp(pkg: String) = "monkey -p $pkg -c android.intent.category.LAUNCHER 1"

    fun openUrl(url: String, display: Int? = null) = "am start " + (if (display != null) "--display $display " else "") + "-a android.intent.action.VIEW -d " + quote(url)

    /** Opens an app's launcher screen on another display (monkey can't pick a display). */
    fun openAppOn(pkg: String, display: Int) = "am start --display $display -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $pkg"

    /** Sends an `input` command to another display: `input tap 1 2` becomes `input -d 5 tap 1 2`. Other lines are left alone. */
    fun onDisplay(line: String, display: Int): String = if (line.startsWith("input ")) "input -d $display " + line.removePrefix("input ") else line
}
