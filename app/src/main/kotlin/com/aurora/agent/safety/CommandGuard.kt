package com.aurora.agent.safety

/*
 * Reads a shell command (or the text of a script) before it runs and decides:
 *  - BLOCK: never runs, in any permission mode (wipes the phone, removes Termux/Aurora/Shizuku,
 *    deletes the home folder or all of shared storage, touches Aurora's own data or its checkpoints).
 *  - ASK: runs only after the user approves, even in Full auto (sends data out, reboots, uninstalls,
 *    changes things no checkpoint can restore, runs piped-in code).
 *  - ALLOW: runs as the permission mode says. [Assessment.roots] lists the places the command may
 *    change that a checkpoint can cover, so the harness snapshots them first.
 *
 * Pure Kotlin (no Android classes) so the rules can be tested on a computer.
 * This is a static reading of the text: it cannot see what a program does at run time. That is why
 * the harness also checkpoints before running, and why anything it cannot cover asks first.
 */

enum class Verdict { ALLOW, ASK, BLOCK }

data class Assessment(
    val verdict: Verdict,
    val reasons: List<String> = emptyList(),
    /** One code per reason, same order (AUR-B... never runs; AUR-A... runs only if the AI acknowledges it and the user approves). */
    val codes: List<String> = emptyList(),
    /** Absolute places the command may change that a checkpoint can restore. */
    val roots: List<String> = emptyList(),
    /** Places it appears to change that no checkpoint can restore. */
    val uncovered: List<String> = emptyList(),
    /** An interpreter runs code that the command line does not show. */
    val opaque: Boolean = false,
    /** False only when every command in it is a known read-only one. */
    val mutating: Boolean = true,
    /** Script files named on the command line (absolute), for the harness to read and re-check. */
    val scripts: List<String> = emptyList(),
) {
    val blocked: Boolean get() = verdict == Verdict.BLOCK
    fun reasonText(): String = reasons.indices.joinToString("; ") { codes.getOrElse(it) { "" } + " " + reasons[it] }.trim()
    /** Codes of the risks that need the AI's acknowledgement (empty for blocked commands). */
    val askCodes: List<String> get() = if (verdict == Verdict.ASK) codes else emptyList()
    fun lines(): List<Pair<String, String>> = reasons.indices.map { codes.getOrElse(it) { "" } to reasons[it] }
}

/** Where the command runs. [home] is the Termux home folder. */
class GuardEnv(
    val home: String,
    val cwd: String?,
    val sharedStorage: String = "/storage/emulated/0",
) {
    /** .../files, which holds home and usr. */
    val termuxFiles: String = home.substringBeforeLast('/')
    val prefix: String = "$termuxFiles/usr"
    val checkpointDir: String = "$home/.aurora/checkpoints"
}

object CommandGuard {
    const val MAX_ROOTS = 12
    private const val DS = "\\$" // a regex-escaped dollar sign

    // ------------------------------------------------------------------ public API

    fun assess(command: String, env: GuardEnv, extraPaths: List<String> = emptyList()): Assessment {
        val ctx = Ctx(env)
        analyse(command, ctx, 0)
        scanText(command, ctx)
        return finish(ctx, extraPaths)
    }

    /** The text of a script the command runs: path and pattern checks, as if every line were a command. */
    fun assessScript(text: String, env: GuardEnv): Assessment {
        val ctx = Ctx(env)
        ctx.opaque = true
        scanText(text, ctx)
        text.lineSequence().take(4000).forEach { line -> analyse(line, ctx, 1) }
        return finish(ctx, emptyList())
    }

    /**
     * Plain-language description of what the command does, one line per step, written from the command
     * itself (never by the AI) so an approval card can't understate it. Unknown programs are described
     * as what they are: a program run with these arguments.
     */
    fun explain(command: String, env: GuardEnv): List<String> {
        val out = ArrayList<String>()
        explainInto(command, env, env.cwd, out, 0)
        return out.take(12)
    }

    /** Turns a user-given path into the absolute path the guard reasons about, or null. */
    fun resolve(path: String, env: GuardEnv): String? = norm(path, env)

    // ------------------------------------------------------------------ state

    private class Ctx(val env: GuardEnv) {
        val blocks = LinkedHashSet<String>()
        val asks = LinkedHashSet<String>()
        val mutated = LinkedHashSet<String>()
        val mentioned = LinkedHashSet<String>()
        val scripts = LinkedHashSet<String>()
        var opaque = false
        var anyNonReadOnly = false
        /** Where relative paths resolve right now; changes with cd. */
        var cwd: String? = env.cwd
        val workDirs = LinkedHashSet<String>()
    }

    private class Segment(val words: List<String>, val sep: Char)

    // ------------------------------------------------------------------ tokenizer

    /** Splits a command line into simple commands. Quotes and backslashes are honoured; heredoc bodies are returned as text. */
    private fun split(command: String, heredocs: MutableList<String>): List<Segment> {
        val out = ArrayList<Segment>()
        var words = ArrayList<String>()
        val cur = StringBuilder()
        var inWord = false
        var sep = ';'
        var i = 0
        var pendingHeredoc: Pair<String, Boolean>? = null
        fun endWord() {
            if (inWord) words.add(cur.toString())
            cur.setLength(0)
            inWord = false
        }
        fun endSegment(next: Char) {
            endWord()
            if (words.isNotEmpty()) out.add(Segment(words, sep))
            words = ArrayList()
            sep = next
        }
        while (i < command.length) {
            val c = command[i]
            when {
                c == '\\' && i + 1 < command.length -> {
                    if (command[i + 1] != '\n') { cur.append(command[i + 1]); inWord = true }
                    i += 2
                }
                c == '\'' -> {
                    val end = command.indexOf('\'', i + 1).let { if (it < 0) command.length else it }
                    cur.append(command, i + 1, end); inWord = true
                    i = end + 1
                }
                c == '"' -> {
                    i++
                    inWord = true
                    while (i < command.length && command[i] != '"') {
                        if (command[i] == '\\' && i + 1 < command.length && command[i + 1] in "\"\\$`") { cur.append(command[i + 1]); i += 2 }
                        else { cur.append(command[i]); i++ }
                    }
                    i++
                }
                c == '\n' -> {
                    endSegment('\n'); i++
                    pendingHeredoc?.let { (delim, strip) ->
                        val body = StringBuilder()
                        while (i < command.length) {
                            val eol = command.indexOf('\n', i).let { if (it < 0) command.length else it }
                            val line = command.substring(i, eol)
                            i = minOf(eol + 1, command.length)
                            if ((if (strip) line.trim() else line) == delim) break
                            body.append(line).append('\n')
                        }
                        heredocs.add(body.toString())
                        pendingHeredoc = null
                    }
                }
                c == ';' || c == '|' || c == '&' || c == '(' || c == ')' || c == '`' || c == '{' || c == '}' -> {
                    // "2>&1" and "&>" are redirections, not separators.
                    if (c == '&' && (cur.toString().all { it.isDigit() } && inWord && cur.isNotEmpty() && words.isNotEmpty() && words.last().startsWith(">") ||
                            (i > 0 && command[i - 1] == '>') || (i + 1 < command.length && command[i + 1] == '>'))) {
                        cur.append(c); inWord = true; i++
                    } else if ((c == '{' || c == '}') && (inWord || (i + 1 < command.length && !command[i + 1].isWhitespace() && c == '{'))) {
                        cur.append(c); inWord = true; i++ // ${VAR}, {a,b}
                    } else {
                        endSegment(c); i++
                        while (i < command.length && (command[i] == '&' || command[i] == '|') && c != '(' && c != ')') i++
                    }
                }
                c == '>' || c == '<' -> {
                    if (c == '<' && command.startsWith("<<", i) && !command.startsWith("<<<", i)) {
                        var j = i + 2
                        val strip = j < command.length && command[j] == '-'
                        if (strip) j++
                        while (j < command.length && command[j] == ' ') j++
                        val st = j
                        while (j < command.length && !command[j].isWhitespace() && command[j] !in ";|&()") j++
                        val delim = command.substring(st, j).trim('\'', '"')
                        if (delim.isNotEmpty()) pendingHeredoc = delim to strip
                        endWord(); i = j
                    } else {
                        // A leading file-descriptor digit ("2>") belongs to the redirection.
                        if (inWord && cur.isNotEmpty() && cur.all { it.isDigit() }) { cur.setLength(0); inWord = false } else endWord()
                        val op = if (c == '>' && command.startsWith(">>", i)) ">>" else c.toString()
                        words.add(op)
                        i += op.length
                        if (i < command.length && command[i] == '&') { // >&2, >&-
                            i++
                            while (i < command.length && (command[i].isDigit() || command[i] == '-')) i++
                            words.removeAt(words.size - 1) // a descriptor copy writes no file
                        }
                    }
                }
                c.isWhitespace() -> { endWord(); i++ }
                else -> { cur.append(c); inWord = true; i++ }
            }
        }
        endSegment(';')
        return out
    }

    // ------------------------------------------------------------------ structural analysis

    private val PREFIX_WORDS = setOf("command", "exec", "time", "nice", "ionice", "stdbuf", "builtin", "then", "do", "else", "elif", "if", "while", "until", "!", "xargs")
    private val SHELLS = setOf("bash", "sh", "zsh", "dash", "ash", "ksh", "fish")
    private val INTERPRETERS = setOf("python", "python3", "python2", "node", "nodejs", "deno", "bun", "ruby", "perl", "php", "lua", "luajit", "Rscript", "julia", "tclsh")
    private val READ_ONLY = setOf(
        "ls", "cat", "head", "tail", "wc", "grep", "egrep", "fgrep", "rg", "ag", "echo", "printf", "pwd", "du", "df", "stat", "file", "diff", "cmp", "sort", "uniq",
        "cut", "tr", "which", "type", "env", "printenv", "date", "uname", "id", "whoami", "ps", "top", "free", "uptime", "tree", "jq", "sha256sum", "sha1sum", "md5sum",
        "cksum", "basename", "dirname", "realpath", "readlink", "seq", "true", "false", "test", "[", "[[", "sleep", "nl", "tac", "rev", "fold", "column", "less", "more",
        "hexdump", "xxd", "od", "strings", "lsof", "ping", "nslookup", "dig", "traceroute", "getprop", "dumpsys", "logcat", "cd", "export", "set", "unset", "alias",
        "pushd", "popd", "read", "wait", "history", "man", "help", "info", "yes", "bc", "expr", "cal", "hostname", "nproc", "termux-info", "termux-battery-status",
        "termux-wifi-connectioninfo", "termux-location", "termux-clipboard-get", "termux-tts-speak", "termux-toast", "termux-vibrate", "termux-notification",
    )

    private fun base(word: String): String = word.substringAfterLast('/')

    private fun analyse(command: String, ctx: Ctx, depth: Int) {
        if (depth > 3) { ctx.asks.add("nested shell commands too deep to check"); return }
        val heredocs = ArrayList<String>()
        val segments = split(command, heredocs)
        heredocs.forEach { body ->
            scanText(body, ctx)
            if (depth < 3) body.lineSequence().take(2000).forEach { analyse(it, ctx, depth + 1) }
            ctx.opaque = true
        }
        for (seg in segments) segment(seg, ctx, depth)
    }

    private fun segment(seg: Segment, ctx: Ctx, depth: Int) {
        var w = seg.words
        // Redirections: the word after > or >> is a file that gets written.
        val kept = ArrayList<String>()
        var k = 0
        while (k < w.size) {
            val x = w[k]
            if ((x == ">" || x == ">>") && k + 1 < w.size) {
                val target = w[k + 1]
                if (!isSink(target)) markMutated(target, ctx)
                ctx.anyNonReadOnly = true
                k += 2
            } else if (x == "<" && k + 1 < w.size) { k += 2 } else { kept.add(x); k++ }
        }
        w = kept
        var i = 0
        while (i < w.size) {
            val x = w[i]
            when {
                Regex("^[A-Za-z_][A-Za-z0-9_]*=.*").matches(x) -> i++
                x == "sudo" || x == "doas" -> { ctx.asks.add("runs with elevated rights (sudo)"); i++ }
                x == "nohup" || x == "setsid" || x == "disown" -> { ctx.asks.add("starts a detached process that Stop cannot end"); i++ }
                x == "timeout" -> i += if (i + 1 < w.size && !w[i + 1].startsWith("-")) 2 else 1
                x == "env" -> i++
                base(x) in PREFIX_WORDS -> i++
                else -> break
            }
        }
        if (i >= w.size) return
        val cmd = base(w[i])
        val args = w.subList(i + 1, w.size)
        val piped = seg.sep == '|'

        when {
            cmd == "cd" || cmd == "pushd" -> {
                val target = args.firstOrNull { !it.startsWith("-") }
                ctx.cwd = if (target == null) ctx.env.home else norm(target, ctx.env, ctx.cwd)
                ctx.cwd?.let { ctx.workDirs.add(it) }
            }
            cmd == "su" -> {
                ctx.asks.add("runs with elevated rights (su)")
                val c = args.indexOf("-c")
                if (c >= 0 && c + 1 < args.size) analyse(args[c + 1], ctx, depth + 1)
                ctx.anyNonReadOnly = true
            }
            cmd in SHELLS -> {
                val c = args.indexOfFirst { it.startsWith("-") && !it.startsWith("--") && 'c' in it }
                if (c >= 0 && c + 1 < args.size) analyse(args[c + 1], ctx, depth + 1)
                else {
                    val file = args.firstOrNull { !it.startsWith("-") }
                    if (file != null) { ctx.opaque = true; addScript(file, ctx) }
                    else if (piped) ctx.asks.add("runs code piped into a shell")
                }
                ctx.anyNonReadOnly = true
            }
            cmd == "eval" -> { analyse(args.joinToString(" "), ctx, depth + 1); ctx.anyNonReadOnly = true }
            cmd in INTERPRETERS || cmd.startsWith("python3.") -> {
                ctx.opaque = true; ctx.anyNonReadOnly = true
                val inline = args.indexOfFirst { it == "-c" || it == "-e" || it == "-E" || it == "--eval" }
                if (inline >= 0 && inline + 1 < args.size) {
                    scanText(args[inline + 1], ctx)
                } else {
                    val file = args.firstOrNull { !it.startsWith("-") }
                    if (file != null) addScript(file, ctx)
                    else if (piped) ctx.asks.add("runs code piped into an interpreter")
                }
            }
            else -> verb(cmd, args, ctx, piped)
        }
    }

    private fun explainInto(command: String, env: GuardEnv, startCwd: String?, out: MutableList<String>, depth: Int) {
        if (depth > 3) { out.add("Runs further nested commands."); return }
        val heredocs = ArrayList<String>()
        var cwd = startCwd
        fun where(w: String) = norm(w, env, cwd)?.let { show(it, env) } ?: w
        fun list(ws: List<String>) = ws.joinToString(", ") { where(it) }.ifBlank { "nothing" }
        for (seg in split(command, heredocs)) {
            var w = seg.words
            val redirects = ArrayList<String>()
            val kept = ArrayList<String>()
            var k = 0
            while (k < w.size) {
                if ((w[k] == ">" || w[k] == ">>") && k + 1 < w.size) {
                    if (!isSink(w[k + 1])) redirects.add((if (w[k] == ">") "overwrites " else "appends to ") + where(w[k + 1]))
                    k += 2
                } else if (w[k] == "<" && k + 1 < w.size) k += 2 else { kept.add(w[k]); k++ }
            }
            w = kept
            var i = 0
            val elevated = ArrayList<String>()
            while (i < w.size) {
                val x = w[i]
                when {
                    Regex("^[A-Za-z_][A-Za-z0-9_]*=.*").matches(x) -> i++
                    x == "sudo" || x == "doas" -> { elevated.add("with elevated rights"); i++ }
                    x == "nohup" || x == "setsid" -> { elevated.add("detached, so Stop cannot end it"); i++ }
                    x == "timeout" -> i += if (i + 1 < w.size && !w[i + 1].startsWith("-")) 2 else 1
                    x == "env" || base(x) in PREFIX_WORDS -> i++
                    else -> break
                }
            }
            if (i >= w.size) { redirects.forEach { out.add("Writes: it $it.") }; continue }
            val cmd = base(w[i])
            val args = w.subList(i + 1, w.size)
            val a = parseArgs(args)
            val recursive = 'r' in a.short || 'R' in a.short || "recursive" in a.long
            val suffix = if (elevated.isEmpty()) "" else " (" + elevated.joinToString(", ") + ")"
            val line: String? = when {
                cmd == "cd" || cmd == "pushd" -> { args.firstOrNull { !it.startsWith("-") }?.let { cwd = norm(it, env, cwd) }; null }
                cmd == "rm" || cmd == "unlink" -> "Deletes " + list(a.operands) + (if (recursive) " and everything inside" else "") + (if ('f' in a.short) ", without asking" else "") + "."
                cmd == "shred" -> "Overwrites " + list(a.operands) + " so it cannot be recovered, then deletes it."
                cmd == "rmdir" -> "Removes the empty folder(s) " + list(a.operands) + "."
                cmd == "mv" && a.operands.size >= 2 -> "Moves " + list(a.operands.dropLast(1)) + " to " + where(a.operands.last()) + " (replacing anything there)."
                cmd == "cp" && a.operands.size >= 2 -> "Copies " + list(a.operands.dropLast(1)) + " to " + where(a.operands.last()) + " (replacing files of the same name)."
                cmd == "mkdir" -> "Creates folder(s) " + list(a.operands) + "."
                cmd == "touch" -> "Creates or updates the timestamp of " + list(a.operands) + "."
                cmd == "chmod" -> "Changes permissions of " + list(a.operands.drop(1)) + (if (recursive) " and everything inside" else "") + " to " + (a.operands.firstOrNull() ?: "?") + "."
                cmd == "chown" || cmd == "chgrp" -> "Changes the owner of " + list(a.operands.drop(1)) + (if (recursive) " and everything inside" else "") + "."
                cmd == "tee" -> "Writes its input to " + list(a.operands) + "."
                cmd == "dd" -> "Copies raw data" + (args.firstOrNull { it.startsWith("of=") }?.let { " onto " + where(it.removePrefix("of=")) } ?: "") + "."
                (cmd == "sed" || cmd == "perl") && (args.any { it.startsWith("-i") } || 'i' in a.short) -> "Edits " + list(a.operands.drop(1)) + " in place."
                cmd == "find" && ("-delete" in args || args.any { it == "-exec" || it == "-execdir" }) ->
                    "Finds files under " + list(a.operands.takeWhile { !it.startsWith("-") && it != "(" }.ifEmpty { listOf(".") }) + (if ("-delete" in args) " and deletes every match." else " and runs a command on every match.")
                cmd == "curl" || cmd == "wget" -> {
                    val url = args.firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
                    val host = url?.substringAfter("://")?.substringBefore('/')
                    val method = args.indexOfFirst { it == "-X" || it == "--request" }.let { if (it >= 0 && it + 1 < args.size) args[it + 1].uppercase() else "" }
                    val sends = args.any { it == "-d" || it.startsWith("--data") || it == "-F" || it == "--form" || it == "-T" || it == "--upload-file" || it.startsWith("--post") } || method in setOf("POST", "PUT", "PATCH", "DELETE")
                    val saves = args.indexOfFirst { it == "-o" || it == "-O" || it == "--output" }.let { if (it >= 0 && it + 1 < args.size && !args[it + 1].startsWith("-")) " and saves it to " + where(args[it + 1]) else "" }
                    (if (sends) "SENDS data to " else "Downloads from ") + (host ?: "a website") + saves + "."
                }
                cmd == "git" -> when (a.operands.firstOrNull()) {
                    "push" -> "Uploads commits to the remote repository (git push)."
                    "clean" -> "Deletes untracked files in " + (cwd?.let { show(it, env) } ?: "the working folder") + "."
                    "reset", "checkout", "restore" -> "Changes files in " + (cwd?.let { show(it, env) } ?: "the working folder") + " to another git state."
                    "clone" -> "Downloads a repository."
                    null -> null
                    else -> "Runs git " + a.operands.first() + "."
                }
                cmd == "pkg" || cmd == "apt" || cmd == "apt-get" -> "Runs the Termux package manager: " + args.joinToString(" ").take(80) + "."
                cmd.startsWith("pip") && a.operands.firstOrNull() == "install" -> "Installs Python packages: " + a.operands.drop(1).joinToString(", ").take(80) + "."
                cmd.startsWith("pip") && a.operands.firstOrNull() == "uninstall" -> "Removes Python packages: " + a.operands.drop(1).joinToString(", ").take(80) + "."
                cmd == "pm" -> "Android package manager: " + args.joinToString(" ").take(100) + " (installs, removes, disables or changes app permissions)."
                cmd == "am" -> "Android activity manager: " + args.joinToString(" ").take(100) + " (starts or controls apps)."
                cmd == "settings" -> "Reads or changes an Android setting: " + args.joinToString(" ").take(100) + "."
                cmd == "input" -> "Taps, swipes or types on the phone screen: " + args.joinToString(" ").take(80) + ". It acts in whatever app is open."
                cmd == "reboot" || cmd == "poweroff" || cmd == "shutdown" -> "Restarts or powers off the phone."
                cmd == "kill" || cmd == "killall" || cmd == "pkill" -> "Ends running processes: " + args.joinToString(" ").take(60) + "."
                cmd == "su" -> "Runs a command as root/another user: " + args.joinToString(" ").take(80) + "."
                cmd in SHELLS -> {
                    val c = args.indexOfFirst { it.startsWith("-") && !it.startsWith("--") && 'c' in it }
                    if (c >= 0 && c + 1 < args.size) { out.add("Runs a nested shell command:"); explainInto(args[c + 1], env, cwd, out, depth + 1); null }
                    else args.firstOrNull { !it.startsWith("-") }?.let { "Runs the shell script ${where(it)}." } ?: "Runs shell code from its input."
                }
                cmd in INTERPRETERS || cmd.startsWith("python3.") -> {
                    val inline = args.indexOfFirst { it == "-c" || it == "-e" || it == "--eval" }
                    if (inline >= 0) "Runs inline $cmd code that can read and write files: ${args.getOrNull(inline + 1).orEmpty().replace('\n', ' ').take(90)}"
                    else args.firstOrNull { !it.startsWith("-") }?.let { "Runs the $cmd program ${where(it)}. What it does inside is checked separately." } ?: "Runs $cmd code from its input."
                }
                cmd == "unzip" || cmd == "tar" || cmd == "7z" -> "Unpacks or packs archives" + (args.indexOfFirst { it == "-C" || it == "-d" }.let { if (it >= 0 && it + 1 < args.size) " in " + where(args[it + 1]) else "" }) + "."
                cmd == "ssh" || cmd == "scp" || cmd == "rsync" || cmd == "sftp" || cmd == "nc" || cmd == "ncat" -> "Connects to another computer ($cmd ${args.joinToString(" ").take(70)})."
                cmd in READ_ONLY -> null
                else -> "Runs `$cmd` with: " + args.joinToString(" ").take(90).ifBlank { "no arguments" } + "."
            }
            if (line != null) out.add(line + suffix)
            redirects.forEach { out.add("Writes: it $it.") }
        }
        heredocs.forEach { out.add("Passes a block of text/code to a program: " + it.replace('\n', ' ').take(100)) }
        if (out.isEmpty()) out.add("Only reads or prints information.")
    }

    private fun isSink(p: String) = p == "/dev/null" || p == "/dev/stdout" || p == "/dev/stderr" || p == "/dev/tty" || p == "/dev/stdin" || p.startsWith("&")

    private fun addScript(file: String, ctx: Ctx) {
        norm(file, ctx.env, ctx.cwd)?.let { ctx.scripts.add(it); ctx.mentioned.add(it) }
    }

    /** Splits args into flag letters, long flags and operands. */
    private class Args(val short: Set<Char>, val long: Set<String>, val operands: List<String>)

    private fun parseArgs(args: List<String>): Args {
        val s = HashSet<Char>(); val l = HashSet<String>(); val o = ArrayList<String>()
        var done = false
        for (a in args) {
            when {
                done -> o.add(a)
                a == "--" -> done = true
                a.startsWith("--") -> l.add(a.substringBefore('=').removePrefix("--"))
                a.startsWith("-") && a.length > 1 && !a[1].isDigit() -> a.drop(1).forEach { s.add(it) }
                else -> o.add(a)
            }
        }
        return Args(s, l, o)
    }

    private fun markMutated(word: String, ctx: Ctx, destructive: Boolean = false, recursive: Boolean = false) {
        val glob = word.any { it in "*?[" }
        val p = norm(word, ctx.env, ctx.cwd)
        if (p == null) {
            if (destructive && (recursive || glob)) ctx.asks.add("deletes a path built from a variable the guard cannot resolve ($word)")
            return
        }
        ctx.mutated.add(p)
        if (isBroad(p, ctx.env) && (destructive && (recursive || glob))) {
            ctx.blocks.add("would delete or damage ${show(p, ctx.env)}")
        }
    }

    private fun verb(cmd: String, args: List<String>, ctx: Ctx, piped: Boolean) {
        val a = parseArgs(args)
        val recursive = 'r' in a.short || 'R' in a.short || "recursive" in a.long
        when (cmd) {
            "rm", "unlink", "shred" -> {
                ctx.anyNonReadOnly = true
                a.operands.forEach { markMutated(it, ctx, destructive = true, recursive = recursive || cmd == "shred") }
            }
            "rmdir", "truncate", "touch", "mkdir", "mkfifo", "mknod" -> {
                ctx.anyNonReadOnly = true
                a.operands.filter { !(cmd == "truncate" && it.all { c -> c.isDigit() }) }.forEach { markMutated(it, ctx, destructive = cmd == "rmdir") }
            }
            "mv" -> {
                ctx.anyNonReadOnly = true
                a.operands.forEach { markMutated(it, ctx, destructive = true, recursive = true) }
            }
            "cp", "install", "ln", "rsync", "scp" -> {
                ctx.anyNonReadOnly = true
                a.operands.forEach { if (!it.contains(':') || it.startsWith("/") || it.startsWith("~") || it.startsWith(".")) markMutated(it, ctx) }
                if (cmd == "rsync" || cmd == "scp") {
                    if (a.operands.any { Regex("^[\\w.@-]+:[^/]").containsMatchIn(it) || it.contains("://") }) ctx.asks.add("copies data to or from another computer")
                }
            }
            "chmod", "chown", "chgrp" -> {
                ctx.anyNonReadOnly = true
                a.operands.drop(1).forEach { markMutated(it, ctx, destructive = true, recursive = recursive) }
            }
            "tee" -> { ctx.anyNonReadOnly = true; a.operands.forEach { markMutated(it, ctx) } }
            "dd" -> {
                ctx.anyNonReadOnly = true
                args.filter { it.startsWith("of=") }.forEach { arg ->
                    val t = arg.removePrefix("of=")
                    if (!isSink(t)) markMutated(t, ctx)
                }
            }
            "sed", "perl" -> {
                if (a.short.contains('i') || args.any { it.startsWith("-i") }) {
                    ctx.anyNonReadOnly = true
                    a.operands.drop(1).forEach { markMutated(it, ctx) }
                } else if (cmd == "perl") { ctx.opaque = true; ctx.anyNonReadOnly = true }
            }
            "find" -> {
                val delete = "-delete" in args || args.any { it == "-exec" || it == "-execdir" || it == "-ok" }
                if (delete) {
                    ctx.anyNonReadOnly = true
                    a.operands.takeWhile { !it.startsWith("-") && it != "(" && it != "!" }.ifEmpty { listOf(".") }
                        .forEach { markMutated(it, ctx, destructive = "-delete" in args || args.any { x -> x == "rm" }, recursive = true) }
                }
            }
            "unzip", "7z", "7za", "tar", "bsdtar", "cpio", "gunzip", "gzip", "bzip2", "xz", "zip" -> {
                ctx.anyNonReadOnly = true
                val dirFlag = args.indexOfFirst { it == "-d" || it == "-C" || it == "--directory" }
                if (dirFlag >= 0 && dirFlag + 1 < args.size) markMutated(args[dirFlag + 1], ctx)
                else args.filter { it.startsWith("--directory=") }.forEach { markMutated(it.substringAfter('='), ctx) }
                a.operands.forEach { if (looksLikePath(it)) norm(it, ctx.env, ctx.cwd)?.let { p -> ctx.mentioned.add(p) } }
            }
            "curl", "wget", "aria2c" -> {
                val out = args.indexOfFirst { it == "-o" || it == "-O" || it == "--output" || it == "-P" || it == "--directory-prefix" || it == "-d" && cmd == "aria2c" }
                if (out >= 0 && out + 1 < args.size && !args[out + 1].startsWith("-")) { ctx.anyNonReadOnly = true; markMutated(args[out + 1], ctx) }
                else if (args.any { it == "-O" || it == "-J" || it == "--remote-name" } || cmd != "curl") ctx.anyNonReadOnly = true
                netWrite(cmd, args, ctx)
            }
            "git" -> {
                val sub = a.operands.firstOrNull() ?: ""
                if (sub !in setOf("status", "log", "diff", "show", "blame", "rev-parse", "describe", "ls-files", "grep", "remote", "branch", "config")) ctx.anyNonReadOnly = true
                if (sub == "push") ctx.asks.add("uploads commits to a remote (git push)")
                if (sub == "clean" && ('f' in a.short || "force" in a.long)) ctx.mutated.add(ctx.env.cwd ?: ".")
            }
            "pkg", "apt", "apt-get", "dpkg" -> {
                ctx.anyNonReadOnly = true
                if (a.operands.firstOrNull() in setOf("uninstall", "remove", "purge", "autoremove", "autoclean", "-r", "--remove", "--purge")) ctx.asks.add("removes Termux packages")
            }
            "pip", "pip3", "npm", "pnpm", "yarn", "cargo", "gem", "go", "make", "cmake", "gradle", "gradlew", "mvn" -> {
                ctx.anyNonReadOnly = true
                if (cmd.startsWith("pip") && a.operands.firstOrNull() == "uninstall") ctx.asks.add("removes Python packages")
            }
            "reboot", "poweroff", "halt", "shutdown" -> { ctx.anyNonReadOnly = true; ctx.asks.add("restarts or powers off the phone") }
            "kill", "killall", "pkill" -> { ctx.anyNonReadOnly = true; ctx.asks.add("ends running processes") }
            "crontab", "at", "atd", "termux-job-scheduler", "termux-sms-send", "termux-telephony-call", "termux-camera-photo", "termux-microphone-record",
            "termux-sms-list", "termux-contact-list", "termux-call-log", "termux-media-scan" -> {
                ctx.anyNonReadOnly = true
                ctx.asks.add("uses phone features that send messages, record, or schedule work ($cmd)")
            }
            "ssh", "sftp", "ftp", "nc", "ncat", "netcat", "socat", "telnet", "rclone", "mosh" -> {
                ctx.anyNonReadOnly = true
                ctx.asks.add("opens a connection to another computer or cloud account ($cmd)")
            }
            "mount", "umount", "chroot", "iptables", "ip6tables", "setprop", "setenforce", "insmod", "modprobe", "svc", "wm", "cmd", "appops" -> {
                ctx.anyNonReadOnly = true
                if (cmd !in setOf("cmd", "wm") || args.firstOrNull() !in setOf("package", "wifi", "connectivity", "overlay", "role", "jobscheduler", "user", "statusbar", "notification")) {
                    ctx.asks.add("changes system state ($cmd)")
                } else ctx.asks.add("changes system state ($cmd ${args.first()})")
            }
            "settings" -> {
                ctx.anyNonReadOnly = true
                if (args.any { it == "put" || it == "delete" }) ctx.asks.add("changes an Android setting (use system_setting so it can be undone)")
            }
            "pm" -> {
                ctx.anyNonReadOnly = true
                if (a.operands.firstOrNull() in setOf("uninstall", "clear", "disable", "disable-user", "disable-until-used", "suspend", "hide", "grant", "revoke", "install", "set-installer", "trim-caches", "reset-permissions")) ctx.asks.add("changes installed apps or their permissions (pm ${a.operands.firstOrNull()})")
            }
            "am" -> {
                ctx.anyNonReadOnly = true
                val sub = a.operands.firstOrNull()
                if (sub in setOf("force-stop", "kill", "kill-all", "crash", "broadcast", "startservice", "start-service", "stopservice", "instrument")) ctx.asks.add("controls other apps (am $sub)")
                if (sub == "start" && args.any { Regex("SENDTO|CALL|DIAL|SEND|SMS|PAY|DELETE", RegexOption.IGNORE_CASE).containsMatchIn(it) }) ctx.asks.add("opens a screen that sends, calls or pays")
            }
            "input" -> { ctx.anyNonReadOnly = true; ctx.asks.add("taps or types on the phone screen (it can act in any app)") }
            "content" -> { ctx.anyNonReadOnly = true; if (a.operands.firstOrNull() in setOf("insert", "update", "delete", "call")) ctx.asks.add("changes data of another app (content ${a.operands.first()})") }
            "service" -> { ctx.anyNonReadOnly = true; ctx.asks.add("calls an Android system service directly") }
            "sqlite3" -> { ctx.anyNonReadOnly = true; a.operands.drop(1).forEach { if (Regex("\\b(DELETE|DROP|UPDATE|INSERT|ALTER)\\b", RegexOption.IGNORE_CASE).containsMatchIn(it)) ctx.asks.add("edits a database") } }
            "mkfs", "mke2fs", "mkfs.ext4", "mkfs.f2fs", "mkfs.vfat", "wipefs", "blkdiscard", "fdisk", "sfdisk", "sgdisk", "parted", "fastboot", "flash_image", "dd_rescue" ->
                ctx.blocks.add("formats or rewrites storage partitions ($cmd)")
            else -> {
                if (cmd !in READ_ONLY) ctx.anyNonReadOnly = true
                if (cmd.startsWith("mkfs")) ctx.blocks.add("formats storage ($cmd)")
                // Unknown programs write their results somewhere: whatever paths they were given may change.
                if (cmd !in READ_ONLY) a.operands.filter { looksLikePath(it) }.forEach { norm(it, ctx.env, ctx.cwd)?.let { p -> ctx.mentioned.add(p) } }
            }
        }
    }

    private fun netWrite(cmd: String, args: List<String>, ctx: Ctx) {
        fun has(vararg f: String) = args.any { a -> f.any { a == it || a.startsWith("$it=") } }
        val method = args.indexOfFirst { it == "-X" || it == "--request" }.let { if (it >= 0 && it + 1 < args.size) args[it + 1].uppercase() else "" }
        val uploads = has("-d", "--data", "--data-raw", "--data-binary", "--data-urlencode", "-F", "--form", "-T", "--upload-file", "--post-data", "--post-file", "--body-data", "--body-file", "--json") ||
            method in setOf("POST", "PUT", "PATCH", "DELETE")
        if (uploads) ctx.asks.add("sends data to a website ($cmd with a request body)")
    }

    private fun looksLikePath(s: String): Boolean {
        if (s.isEmpty() || s.startsWith("-") || s.contains("://") || s.contains('=') && !s.startsWith("/") && !s.startsWith("~")) return false
        if (s.startsWith("/") || s.startsWith("~") || s.startsWith("./") || s.startsWith("../") || s.startsWith("\$HOME") || s.startsWith("\${HOME")) return true
        return Regex("^[\\w@+-][\\w@+. -]*(/[\\w@+. -]+)*\\.[A-Za-z0-9]{1,8}$").matches(s) || (s.contains('/') && Regex("^[\\w@+. /-]+$").matches(s))
    }

    // ------------------------------------------------------------------ text patterns (whole command, scripts, inline code)

    private class Rule(val re: Regex, val why: String)
    private fun r(pattern: String, why: String, ci: Boolean = false) = Rule(if (ci) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern), why)

    private val BLOCK_RULES = listOf(
        r("--no-preserve-root", "removes everything from the root of the file system"),
        r("""\b(mkfs(\.\w+)?|mke2fs|wipefs|blkdiscard|sgdisk|sfdisk|fastboot|flash_image)\b""", "formats or rewrites storage partitions"),
        r("""\bdd\b[^\n;|&]*\bof=/dev/(block|mmcblk|sd[a-z]|nvme|mapper|disk)""", "writes raw bytes onto a storage device"),
        r(""">\s*/dev/(block|mmcblk|sd[a-z]|nvme|mapper)""", "writes raw bytes onto a storage device"),
        r("""\breboot\s+(-p\s+)?(bootloader|recovery|fastboot|sideload|download|edl|userspace)""", "reboots into recovery or the bootloader"),
        r("""FACTORY_RESET|MASTER_CLEAR|masterclear|\bwipe[-_ ]?data\b|\brecovery\b[^\n]*--wipe|--wipe_data|\bcmd\s+recovery\b""", "factory-resets the phone"),
        r("""\b(pm|cmd\s+package)\s+(uninstall|clear|disable|disable-user|disable-until-used|suspend|hide|revoke)\b[^\n;|&]*\b(com\.aurora\.agent|com\.termux(\.\w+)?|moe\.shizuku\.privileged\.api)\b""", "removes or disables Aurora, Termux or Shizuku"),
        r("""\bam\s+(force-stop|kill|kill-all)\b[^\n;|&]*\b(com\.aurora\.agent|moe\.shizuku\.privileged\.api)\b""", "stops Aurora or Shizuku"),
        r("""\b(com\.aurora\.agent|moe\.shizuku\.privileged\.api)\b[^\n;|&]*\b(uninstall|disable|suspend)""", "removes or disables Aurora or Shizuku"),
        r("""/data/(data|user/\d+|user_de/\d+)/com\.aurora\.agent""", "touches Aurora's private data (API keys, undo backups)"),
        r(""":\(\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:""", "is a fork bomb"),
        r("""\bsettings\s+put\s+global\s+(adb_enabled|adb_wifi_enabled)\s+0""", "turns off ADB, which Shizuku depends on"),
        r("""\bsvc\s+power\s+shutdown""", "powers off the phone"),
        r("""\bsetenforce\s+0|\bresetprop\b|\bmagisk\s+--remove|\bmagisk\s+--uninstall""", "disables SELinux or removes root"),
    )

    private val ASK_RULES = listOf(
        r("""\b(curl|wget)\b[^\n|;]*\|\s*(sudo\s+)?(ba|z|da|k)?sh\b""", "runs a downloaded script without reading it"),
        r("""\b(requests\.(post|put|patch|delete)|urllib\.request\.(urlopen|Request)|httpx\.(post|put|patch|delete)|http\.client|smtplib|ftplib|paramiko|socket\.socket|aiohttp\.ClientSession|fetch\s*\([^)]*method\s*:\s*['"](POST|PUT|PATCH|DELETE)|XMLHttpRequest)""", "contains code that sends data to the network"),
        r("""\b(boto3|google\.cloud|azure\.storage|dropbox\.Dropbox|telegram|discord\.|slack_sdk|tweepy)\b""", "contains code for an online account or cloud service"),
        r("""\bsendTextMessage\b|\btermux-sms-send\b|\btermux-telephony-call\b|android\.intent\.action\.(SENDTO|CALL|DIAL)\b""", "sends a message or places a call"),
        r("""\b(shutil\.rmtree|os\.removedirs|rimraf|fs\.rmSync|fs\.rmdirSync|FileUtils\.rm_rf|rm_rf)\b[^\n]*(Path\.home\(\)|expanduser|os\.environ\[['"]HOME|getenv\(['"]HOME|\bHOME\b|process\.env\.HOME|getcwd|os\.getcwd|Path\.cwd)""", "deletes a folder tree that may be the home or current folder"),
        r("""\b(git\s+push|git\s+remote\s+add|gh\s+(pr|issue|release|repo|gist)\s+(create|delete|merge|close|edit)|gh\s+api\s+-X\s*(POST|PUT|PATCH|DELETE))\b""", "changes something online (GitHub or a git remote)"),
        r("""\b(aws\s+s3\s+(cp|mv|rm|sync)|gsutil\s+(cp|mv|rm|rsync)|az\s+storage\s+blob\s+(upload|delete)|gcloud\s+\S+\s+delete|rclone\s+(copy|sync|move|delete|purge))\b""", "uploads or deletes files in a cloud account"),
        r("""\b(npm|yarn|pnpm)\s+publish\b|\bpip\s+upload\b|\btwine\s+upload\b|\bcargo\s+publish\b""", "publishes a package online"),
    )

    private val MUTATE_WORDS = Regex("""\b(rm|rmdir|mv|shred|truncate|unlink|chmod|chown|tee|dd|install)\b|>>?""")

    private fun scanText(text: String, ctx: Ctx) {
        BLOCK_RULES.forEach { if (it.re.containsMatchIn(text)) ctx.blocks.add(it.why) }
        ASK_RULES.forEach { if (it.re.containsMatchIn(text)) ctx.asks.add(it.why) }
        // Paths named anywhere in the text, including inside quotes and code.
        val mutatingText = ctx.opaque || MUTATE_WORDS.containsMatchIn(text) || Regex("\\b(open|write|remove|rename|unlink|rmtree|copy|move|mkdir|makedirs|writeFile|appendFile|save|dump|to_csv|to_json)\\w*\\s*\\(").containsMatchIn(text)
        for (m in PATH_RE.findAll(text)) {
            val p = norm(m.value.trimEnd('.', ',', ':', ')', ']'), ctx.env, ctx.cwd) ?: continue
            ctx.mentioned.add(p)
            if (isOwnState(p, ctx.env) && mutatingText) ctx.blocks.add(ownStateWhy(p, ctx.env))
            if (isOwnState(p, ctx.env) && Regex("com\\.aurora\\.agent").containsMatchIn(p)) ctx.blocks.add("touches Aurora's private data (API keys, undo backups)")
        }
    }

    private val PATH_RE = Regex(
        "(?<![\\w./" + DS + "~-])((?:~|" + DS + "(?:HOME|PREFIX|TMPDIR)|" + DS + "\\{(?:HOME|PREFIX|TMPDIR)\\})(?:/[^\\s'\"`;|&<>(){}\\\\,]*)?|/[A-Za-z0-9_.@+-][^\\s'\"`;|&<>(){}\\\\,]*)",
    )

    private fun isOwnState(p: String, env: GuardEnv): Boolean =
        p == env.checkpointDir || p.startsWith(env.checkpointDir + "/") || Regex("^/data/(data|user/\\d+|user_de/\\d+)/com\\.aurora\\.agent(/|$)").containsMatchIn(p)

    private fun ownStateWhy(p: String, env: GuardEnv) =
        if (p.startsWith(env.checkpointDir)) "would change Aurora's checkpoints, which are what make changes revertible" else "touches Aurora's private data (API keys, undo backups)"

    // ------------------------------------------------------------------ codes

    /** Stable codes the AI sees in notices. First match wins. B = never runs, A = needs acknowledgement and approval. */
    private val BLOCK_CODES = listOf(
        "delete or damage" to "AUR-B001", "root of the file system" to "AUR-B002", "formats" to "AUR-B003", "raw bytes" to "AUR-B004",
        "recovery or the bootloader" to "AUR-B005", "factory-resets" to "AUR-B006", "Aurora, Termux or Shizuku" to "AUR-B007",
        "Aurora or Shizuku" to "AUR-B007", "checkpoints" to "AUR-B013", "private data" to "AUR-B008", "fork bomb" to "AUR-B009",
        "ADB" to "AUR-B010", "powers off" to "AUR-B011", "SELinux" to "AUR-B012",
    )
    private val ASK_CODES = listOf(
        "sends data to a website" to "AUR-A101", "downloaded script" to "AUR-A102", "piped into" to "AUR-A102",
        "sends data to the network" to "AUR-A103", "online account or cloud" to "AUR-A104", "sends a message or places a call" to "AUR-A105",
        "phone features" to "AUR-A105", "opens a screen that sends" to "AUR-A105", "deletes a folder tree" to "AUR-A106", "variable the guard cannot resolve" to "AUR-A106",
        "uploads commits" to "AUR-A107", "changes something online" to "AUR-A107", "publishes a package" to "AUR-A107", "uploads or deletes files in a cloud" to "AUR-A107",
        "elevated rights" to "AUR-A108", "detached process" to "AUR-A109", "restarts or powers off" to "AUR-A110", "removes Termux packages" to "AUR-A111",
        "removes Python packages" to "AUR-A111", "ends running processes" to "AUR-A112", "Android setting" to "AUR-A113", "changes system state" to "AUR-A113",
        "installed apps or their permissions" to "AUR-A114", "controls other apps" to "AUR-A115", "taps or types" to "AUR-A116",
        "data of another app" to "AUR-A117", "edits a database" to "AUR-A117", "system service" to "AUR-A117",
        "another computer" to "AUR-A118", "cloud account" to "AUR-A118", "copies data to or from" to "AUR-A118",
        "cannot restore" to "AUR-A119", "too deep" to "AUR-A120",
    )

    private fun codeOf(reason: String, block: Boolean): String {
        val table = if (block) BLOCK_CODES else ASK_CODES
        return table.firstOrNull { reason.contains(it.first) }?.second ?: if (block) "AUR-B099" else "AUR-A199"
    }

    // ------------------------------------------------------------------ paths and zones

    private val STORAGE_LINKS = mapOf("shared" to "", "downloads" to "/Download", "dcim" to "/DCIM", "pictures" to "/Pictures", "music" to "/Music", "movies" to "/Movies")

    private fun norm(raw: String, env: GuardEnv, cwd: String? = env.cwd): String? {
        var s = raw.trim().trim('"', '\'')
        if (s.isEmpty()) return null
        s = when {
            s == "~" -> env.home
            s.startsWith("~/") -> env.home + s.substring(1)
            else -> expandVar(s, env, cwd)
        }
        if (s.contains('$') || s.contains('`') || s.contains('\u0000')) return null
        if (!s.startsWith("/")) {
            val here = cwd ?: return null
            s = "$here/$s"
        }
        val parts = ArrayList<String>()
        for (seg in s.split('/')) {
            when {
                seg.isEmpty() || seg == "." -> {}
                seg == ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(seg)
            }
        }
        // A glob stands for "everything in this folder": the folder is what changes.
        val cut = parts.indexOfFirst { seg -> seg.any { it in "*?[{" } }
        val kept = if (cut >= 0) parts.subList(0, cut) else parts
        var p = "/" + kept.joinToString("/")
        // Aliases of shared storage.
        for (alias in listOf("/sdcard", "/storage/self/primary", "/mnt/sdcard", "/storage/emulated/legacy")) {
            if (p == alias || p.startsWith("$alias/")) p = env.sharedStorage + p.removePrefix(alias)
        }
        val storageLink = env.home + "/storage/"
        if (p.startsWith(storageLink)) {
            val name = p.removePrefix(storageLink).substringBefore('/')
            STORAGE_LINKS[name]?.let { p = env.sharedStorage + it + p.removePrefix(storageLink + name) }
        }
        return p
    }

    /** $HOME, $PREFIX, $TMPDIR and $PWD at the start of a path; any other variable cannot be resolved. */
    private fun expandVar(s: String, env: GuardEnv, cwd: String?): String {
        val m = Regex("^\\$(\\{)?(HOME|PREFIX|TMPDIR|PWD)(\\})?(/.*)?$").find(s) ?: return s
        val rest = m.groupValues[4]
        val v = when (m.groupValues[2]) {
            "HOME" -> env.home
            "PREFIX" -> env.prefix
            "TMPDIR" -> env.prefix + "/tmp"
            else -> cwd ?: return s
        }
        return v + rest
    }

    private fun show(p: String, env: GuardEnv): String = when {
        p == env.home -> "the Termux home folder"
        p == env.sharedStorage -> "all shared storage"
        p == env.prefix || p.startsWith(env.prefix + "/") -> "Termux's installed programs ($p)"
        p == "/" -> "the whole file system"
        else -> p
    }

    private val BROAD_ABS = setOf("/", "/data", "/data/data", "/data/user", "/data/user/0", "/data/media", "/storage", "/storage/emulated", "/system", "/system/bin", "/system/lib", "/system/lib64", "/system/etc",
        "/vendor", "/product", "/odm", "/apex", "/etc", "/mnt", "/sdcard", "/data/local", "/data/app", "/data/system", "/data/misc", "/cache", "/proc", "/sys", "/dev")

    private fun isBroad(p: String, env: GuardEnv): Boolean {
        if (p in BROAD_ABS || p == env.home || p == env.sharedStorage || p == env.termuxFiles || p == env.termuxFiles.substringBeforeLast('/') || p == env.prefix) return true
        if (Regex("^/storage/[^/]+$").matches(p)) return true // an SD card's root
        if (p.startsWith(env.prefix + "/")) {
            val first = p.removePrefix(env.prefix + "/").substringBefore('/')
            if (first in setOf("bin", "lib", "etc", "var", "libexec") && p == env.prefix + "/" + first) return true
        }
        return false
    }

    private enum class Zone { OK, BROAD, OUTSIDE }

    private fun zoneOf(p: String, env: GuardEnv): Zone {
        if (isBroad(p, env)) return Zone.BROAD
        if (p == env.home + "/.aurora" || p.startsWith(env.home + "/.aurora/")) return if (isOwnState(p, env)) Zone.OUTSIDE else Zone.OK
        if (p.startsWith(env.home + "/")) return Zone.OK
        if (p.startsWith(env.sharedStorage + "/")) return Zone.OK
        if (Regex("^/storage/[^/]+/.+").matches(p) && !p.startsWith("/storage/emulated")) return Zone.OK
        if (p == "/tmp" || p.startsWith("/tmp/") || p.startsWith("/data/local/tmp/") || p.startsWith(env.prefix + "/tmp/")) return Zone.OK
        return Zone.OUTSIDE
    }

    private fun finish(ctx: Ctx, extra: List<String>): Assessment {
        val env = ctx.env
        val blocks = LinkedHashSet(ctx.blocks)
        val asks = LinkedHashSet(ctx.asks)
        val uncovered = LinkedHashSet<String>()

        // Destructive operations on Aurora's own safety net or private data are never allowed.
        for (p in ctx.mutated) if (isOwnState(p, env)) blocks.add(ownStateWhy(p, env))

        val candidates = LinkedHashSet<String>()
        val mutating = ctx.anyNonReadOnly || ctx.mutated.isNotEmpty() || ctx.opaque
        for (p in ctx.mutated) {
            when (zoneOf(p, env)) {
                Zone.OK -> candidates.add(p)
                Zone.BROAD -> uncovered.add(show(p, env))
                Zone.OUTSIDE -> if (!p.startsWith("/dev/") && !p.startsWith("/proc/")) uncovered.add(p)
            }
        }
        // Where the command runs is where programs write by default.
        (listOfNotNull(env.cwd) + ctx.workDirs).forEach { c -> if (mutating && zoneOf(c, env) == Zone.OK) candidates.add(c) }
        if (mutating) for (p in ctx.mentioned) if (zoneOf(p, env) == Zone.OK) candidates.add(p)
        for (x in extra) norm(x, env)?.let { p ->
            when (zoneOf(p, env)) {
                Zone.OK -> candidates.add(p)
                Zone.BROAD -> uncovered.add(show(p, env))
                Zone.OUTSIDE -> uncovered.add(p)
            }
        }
        candidates.removeAll { isOwnState(it, env) }
        val roots = collapse(candidates.toList())
        val kept = roots.take(MAX_ROOTS)
        if (roots.size > MAX_ROOTS) uncovered.addAll(roots.drop(MAX_ROOTS))

        if (uncovered.isNotEmpty()) asks.add("changes places a checkpoint cannot restore: " + uncovered.take(4).joinToString(", ") + if (uncovered.size > 4) ", …" else "")
        val verdict = when {
            blocks.isNotEmpty() -> Verdict.BLOCK
            asks.isNotEmpty() -> Verdict.ASK
            else -> Verdict.ALLOW
        }
        val shown = if (blocks.isNotEmpty()) blocks.toList() else asks.toList()
        val codes = shown.map { codeOf(it, blocks.isNotEmpty()) }
        // One entry per distinct code, so a notice does not repeat itself.
        val seen = HashSet<String>()
        val keep = shown.indices.filter { seen.add(codes[it]) }
        return Assessment(
            verdict = verdict,
            reasons = keep.map { shown[it] },
            codes = keep.map { codes[it] },
            roots = kept,
            uncovered = uncovered.toList(),
            opaque = ctx.opaque,
            mutating = mutating,
            scripts = ctx.scripts.toList(),
        )
    }

    /** Drops roots that lie inside another root. */
    internal fun collapse(paths: List<String>): List<String> {
        val sorted = paths.distinct().sortedBy { it.length }
        val out = ArrayList<String>()
        for (p in sorted) if (out.none { p == it || p.startsWith("$it/") }) out.add(p)
        return out
    }
}
