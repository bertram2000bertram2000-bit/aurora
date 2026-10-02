package com.aurora.agent.tools

/*
 * The `phone` tool's actions (Termux:API commands) and the `ensure_tools` catalog. Pure Kotlin: it builds the shell text and
 * reads the report, PhoneTools runs it. Every model-supplied value is single-quoted, and only catalog ids reach a script.
 */

/** How much an action can hurt, which decides whether it asks: see [PhoneActions.gate]. */
enum class PhoneRisk {
    /** Harmless facts about the phone (battery, Wi-Fi name, volume levels). */
    READ,
    /** Visible, undoable by nature (a notification, a sound, the torch). */
    EFFECT,
    /** Personal data (clipboard, contacts, messages, call log). Always asks. */
    PRIVATE,
    /** Takes a picture or writes a file with personal content. Always asks. */
    PRIVATE_WRITE,
    /** Sends something to another person. Always asks, whatever the mode. */
    SEND,
}

class PhoneCommand(val command: String, val risk: PhoneRisk, val describe: String, val timeoutSec: Int = 25)

object PhoneActions {
    val NAMES = listOf(
        "battery", "wifi", "volume", "sensors", "notify", "toast", "vibrate", "speak", "torch", "brightness", "volume_set",
        "clipboard_get", "clipboard_set", "photo", "contacts", "sms_list", "call_log", "sms_send", "media_scan",
    )

    private fun q(s: String) = ScreenScript.quote(s)

    /** A path as a shell word: ~ and ~/ become $HOME, everything else is quoted. */
    fun shellPath(p: String): String = when {
        p == "~" -> "\"\$HOME\""
        p.startsWith("~/") -> "\"\$HOME\"" + q(p.substring(1))
        else -> q(p)
    }

    private fun need(a: Map<String, String>, key: String, what: String): String {
        val v = a[key]?.trim().orEmpty()
        if (v.isEmpty()) throw IllegalArgumentException("$key is required: $what.")
        if (v.contains('\u0000')) throw IllegalArgumentException("$key contains a NUL character.")
        return v
    }

    private fun number(a: Map<String, String>, key: String, default: Int, range: IntRange): Int {
        val raw = a[key]?.trim().orEmpty()
        if (raw.isEmpty()) return default
        val n = raw.toIntOrNull() ?: throw IllegalArgumentException("$key must be a number.")
        if (n !in range) throw IllegalArgumentException("$key must be between ${range.first} and ${range.last}.")
        return n
    }

    private fun clip(s: String, n: Int = 60) = if (s.length <= n) s else s.take(n - 1) + "…"

    private fun path(a: Map<String, String>): String {
        val p = need(a, "path", "an absolute path or one starting with ~/")
        if (!(p.startsWith("/") || p.startsWith("~/"))) throw IllegalArgumentException("path must be absolute or start with ~/ (shared storage is ~/storage/shared).")
        if (p.split('/').any { it == ".." }) throw IllegalArgumentException("path can't contain \"..\".")
        return p
    }

    fun build(action: String, a: Map<String, String>): PhoneCommand = when (action) {
        "battery" -> PhoneCommand("termux-battery-status", PhoneRisk.READ, "Read the battery state")
        "wifi" -> PhoneCommand("termux-wifi-connectioninfo", PhoneRisk.READ, "Read the Wi-Fi connection")
        "volume" -> PhoneCommand("termux-volume", PhoneRisk.READ, "Read the volume levels")
        "sensors" -> {
            val name = a["value"]?.trim().orEmpty()
            if (name.isEmpty()) PhoneCommand("termux-sensor -l", PhoneRisk.READ, "List the phone's sensors")
            else PhoneCommand("termux-sensor -s ${q(name)} -n 1", PhoneRisk.READ, "Read the sensor ${clip(name)} once", 20)
        }
        "notify" -> {
            val text = need(a, "text", "the notification text")
            val title = a["title"]?.trim().orEmpty().ifEmpty { "Aurora" }
            PhoneCommand("termux-notification --title ${q(title)} --content ${q(text)}", PhoneRisk.EFFECT, "Show a notification: ${clip(title)} — ${clip(text)}")
        }
        "toast" -> PhoneCommand("termux-toast ${q(need(a, "text", "the message"))}", PhoneRisk.EFFECT, "Show a toast: ${clip(a["text"].orEmpty())}")
        "vibrate" -> {
            val ms = number(a, "value", 300, 20..5000)
            PhoneCommand("termux-vibrate -d $ms -f", PhoneRisk.EFFECT, "Vibrate for $ms ms")
        }
        "speak" -> {
            val text = need(a, "text", "what to say")
            if (text.length > 2000) throw IllegalArgumentException("text is too long to speak (max 2000 characters).")
            PhoneCommand("termux-tts-speak ${q(text)}", PhoneRisk.EFFECT, "Speak: ${clip(text)}", 120)
        }
        "torch" -> {
            val v = a["value"]?.trim()?.lowercase().orEmpty()
            if (v != "on" && v != "off") throw IllegalArgumentException("value must be on or off.")
            PhoneCommand("termux-torch $v", PhoneRisk.EFFECT, "Turn the torch $v")
        }
        "brightness" -> {
            val v = a["value"]?.trim()?.lowercase().orEmpty()
            if (v == "auto") PhoneCommand("termux-brightness auto", PhoneRisk.EFFECT, "Set the brightness to automatic")
            else {
                val n = number(a, "value", -1, 0..255)
                if (n < 0) throw IllegalArgumentException("value is required: 0 to 255, or auto.")
                PhoneCommand("termux-brightness $n", PhoneRisk.EFFECT, "Set the brightness to $n of 255")
            }
        }
        "volume_set" -> {
            val stream = a["title"]?.trim()?.lowercase().orEmpty()
            if (stream !in setOf("music", "ring", "alarm", "notification", "system", "call")) throw IllegalArgumentException("title must name the stream: music, ring, alarm, notification, system or call.")
            val n = number(a, "value", -1, 0..100)
            if (n < 0) throw IllegalArgumentException("value is required: the level (usually 0 to 15; see the volume action for each stream's maximum).")
            PhoneCommand("termux-volume $stream $n", PhoneRisk.EFFECT, "Set the $stream volume to $n")
        }
        "clipboard_get" -> PhoneCommand("termux-clipboard-get", PhoneRisk.PRIVATE, "Read the clipboard")
        "clipboard_set" -> {
            val text = need(a, "text", "the text to put on the clipboard")
            PhoneCommand("termux-clipboard-set ${q(text)}", PhoneRisk.EFFECT, "Put text on the clipboard: ${clip(text)}")
        }
        "photo" -> {
            val cam = a["value"]?.trim().orEmpty().ifEmpty { "0" }
            if (!cam.matches(Regex("\\d{1,2}"))) throw IllegalArgumentException("value is the camera number (0 = back, 1 = front).")
            val p = path(a)
            PhoneCommand("termux-camera-photo -c $cam ${shellPath(p)}", PhoneRisk.PRIVATE_WRITE, "Take a photo with camera $cam and save it to $p", 40)
        }
        "contacts" -> PhoneCommand("termux-contact-list", PhoneRisk.PRIVATE, "Read the contacts")
        "sms_list" -> {
            val n = number(a, "value", 10, 1..50)
            PhoneCommand("termux-sms-list -l $n", PhoneRisk.PRIVATE, "Read the latest $n text messages")
        }
        "call_log" -> {
            val n = number(a, "value", 10, 1..50)
            PhoneCommand("termux-call-log -l $n", PhoneRisk.PRIVATE, "Read the latest $n calls")
        }
        "sms_send" -> {
            val to = need(a, "title", "the phone number")
            if (!to.matches(Regex("\\+?[0-9 ()-]{3,20}"))) throw IllegalArgumentException("title must be a phone number (digits, spaces, + ( ) -).")
            val text = need(a, "text", "the message")
            if (text.length > 600) throw IllegalArgumentException("text is too long for one message (max 600 characters).")
            PhoneCommand("termux-sms-send -n ${q(to)} ${q(text)}", PhoneRisk.SEND, "Send a text message to $to: ${clip(text, 120)}", 40)
        }
        "media_scan" -> {
            val p = path(a)
            PhoneCommand("termux-media-scan ${shellPath(p)}", PhoneRisk.EFFECT, "Make $p show up in the Gallery and music apps")
        }
        else -> throw IllegalArgumentException("Unknown action \"$action\". Actions: ${NAMES.joinToString(", ")}.")
    }

    /** Wraps the command so a missing Termux:API app can't hang the call. */
    fun wrap(c: PhoneCommand): String = "timeout ${c.timeoutSec} ${c.command}"

    /** What to tell the model when Termux:API didn't answer. */
    fun missingApiHint(exitCode: Int?, stderr: String): String? = when {
        exitCode == 127 || stderr.contains("not found", true) ->
            "The Termux:API command isn't installed. Run ensure_tools with termux-api (it installs the package), and the user needs the Termux:API Android app too (F-Droid or GitHub releases, from the same source as Termux)."
        exitCode == 124 ->
            "Termux:API didn't answer in time. Most likely the Termux:API Android app isn't installed (it must come from the same source as Termux), or it lacks the permission this action needs (Android Settings → Apps → Termux:API → Permissions)."
        else -> null
    }
}

/** The tools `ensure_tools` can check and install, with Termux's package names. */
object Toolbox {
    class Entry(val id: String, val what: String, val check: String, val install: String)

    val ENTRIES: List<Entry> = listOf(
        Entry("node", "Node.js and npm (LTS)", "command -v node && command -v npm", "pkg install -y nodejs-lts"),
        Entry("ffmpeg", "ffmpeg: convert and edit audio and video", "command -v ffmpeg", "pkg install -y ffmpeg"),
        Entry("imagemagick", "ImageMagick: convert and edit pictures", "command -v magick || command -v convert", "pkg install -y imagemagick"),
        Entry("tesseract", "tesseract: read text from pictures (OCR)", "command -v tesseract", "pkg install -y tesseract"),
        Entry("poppler", "pdftotext, pdftoppm and friends: read PDFs", "command -v pdftotext", "pkg install -y poppler"),
        Entry("zip", "zip, unzip", "command -v zip && command -v unzip", "pkg install -y zip unzip"),
        Entry("wget", "wget", "command -v wget", "pkg install -y wget"),
        Entry("openssl", "openssl command line", "command -v openssl", "pkg install -y openssl-tool"),
        Entry("gnupg", "gpg: signatures and encryption", "command -v gpg", "pkg install -y gnupg"),
        Entry("cmake", "cmake", "command -v cmake", "pkg install -y cmake"),
        Entry("sqlite", "sqlite3 command line", "command -v sqlite3", "pkg install -y sqlite"),
        Entry("ssh", "ssh, scp (openssh)", "command -v ssh", "pkg install -y openssh"),
        Entry("rsync", "rsync", "command -v rsync", "pkg install -y rsync"),
        Entry("termux-api", "termux-* commands for the phone tool (also needs the Termux:API Android app)", "command -v termux-battery-status", "pkg install -y termux-api"),
        Entry("py-science", "Python: numpy and Pillow (installed as Termux packages: pip would have to compile them)", "python -c \"import numpy, PIL\"", "pkg install -y python-numpy python-pillow"),
        Entry("py-web", "Python: requests and beautifulsoup4", "python -c \"import requests, bs4\"", "pip install requests beautifulsoup4"),
        Entry("yt-dlp", "yt-dlp: download video and audio from many sites (needs ffmpeg for merging)", "command -v yt-dlp", "pip install yt-dlp"),
        Entry("pandas", "Python: pandas (a Termux package; may be missing from the user's mirror)", "python -c \"import pandas\"", "pkg install -y python-pandas"),
    )

    val IDS: List<String> get() = ENTRIES.map { it.id }

    /** Null when every id is known; "all" stands for the whole list. Returns the entries in catalog order. */
    fun select(ids: List<String>): List<Entry> {
        val wanted = ids.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (wanted.isEmpty() || "all" in wanted) return ENTRIES
        val unknown = wanted.filter { w -> ENTRIES.none { it.id == w } }
        if (unknown.isNotEmpty()) throw IllegalArgumentException("Unknown tool ${unknown.joinToString(", ") { "\"$it\"" }}. Known: ${IDS.joinToString(", ")}, or all.")
        return ENTRIES.filter { it.id in wanted }
    }

    /** One bash script: checks each entry and, when [install], installs the missing ones, one at a time so one failure doesn't stop the rest. */
    fun script(entries: List<Entry>, install: Boolean): String = buildString {
        append("export DEBIAN_FRONTEND=noninteractive\n")
        append("INSTALL=").append(if (install) 1 else 0).append("\n")
        append("log=\"§{TMPDIR:-§{PREFIX:-§HOME/.local}/tmp}/aurora-ensure.log\"; : > \"§log\" 2>/dev/null || log=/dev/null\n")
        append("updated=0\n")
        entries.forEachIndexed { i, e ->
            append("c$i() { ").append(e.check).append("; } >/dev/null 2>&1\n")
            append("i$i() { ").append(e.install).append("; }\n")
        }
        append(
            """
            run_one() {
              if "c§1"; then echo "§2: installed"; return; fi
              if [ "§INSTALL" != 1 ]; then echo "§2: missing"; return; fi
              if [ "§updated" = 0 ]; then apt-get update >>"§log" 2>&1; updated=1; fi
              "i§1" >>"§log" 2>&1; rc=§?
              if "c§1"; then echo "§2: installed now"; else echo "§2: FAILED (exit §rc)"; tail -n 5 "§log" | sed 's/^/    /'; fi
            }
            """.trimIndent().replace('§', '$'),
        ).append("\n")
        entries.forEachIndexed { i, e -> append("run_one $i ${e.id}\n") }
    }.replace('§', '$')

    class Report(val installed: List<String>, val installedNow: List<String>, val missing: List<String>, val failed: List<String>)

    fun parseReport(out: String): Report {
        val installed = ArrayList<String>(); val now = ArrayList<String>(); val missing = ArrayList<String>(); val failed = ArrayList<String>()
        for (line in out.lines()) {
            val m = Regex("^([a-z0-9-]+): (installed now|installed|missing|FAILED).*$").find(line) ?: continue
            val id = m.groupValues[1]
            if (ENTRIES.none { it.id == id }) continue
            when (m.groupValues[2]) {
                "installed" -> installed.add(id)
                "installed now" -> now.add(id)
                "missing" -> missing.add(id)
                else -> failed.add(id)
            }
        }
        return Report(installed, now, missing, failed)
    }
}
