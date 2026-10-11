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
    /** The program each of [scripts] is run with ("bash", "python3", …), which tells its language. */
    val scriptRunners: Map<String, String> = emptyMap(),
    /** Places the command (or the AI's backup_paths) names as changed; without the working folder, which is only a guess. */
    val explicitRoots: List<String> = emptyList(),
    /**
     * The command, as written, changes files: it redirects into a file, or runs rm, mv, cp, tee, sed -i, tar x and the like.
     * When the AI says a command only reads and this is true, the AI is wrong, and no program has to run to see it.
     * False does not mean the command only reads: a program or script can still write ([mutating] and [opaque] say that).
     */
    val writer: Boolean = false,
    /**
     * What set off each reason, same order: the part of the command (or "line N: …" of a script) that matched. Empty when
     * the reason is about the whole command. Shown to the AI and on the approval card, so nobody has to hunt for it.
     */
    val evidence: List<String> = emptyList(),
) {
    val blocked: Boolean get() = verdict == Verdict.BLOCK
    fun reasonText(): String = reasons.indices.joinToString("; ") { codes.getOrElse(it) { "" } + " " + reasons[it] + flagged(it) }.trim()
    /** Codes of the risks that need the AI's acknowledgement (empty for blocked commands). */
    val askCodes: List<String> get() = if (verdict == Verdict.ASK) codes else emptyList()
    fun lines(): List<Pair<String, String>> = reasons.indices.map { codes.getOrElse(it) { "" } to reasons[it] + flagged(it) }

    private fun flagged(i: Int): String {
        val e = evidence.getOrNull(i)?.takeIf { it.isNotBlank() } ?: return ""
        return " (flagged: `$e`)"
    }
}

/** Where the command runs. [home] is the Termux home folder. */
class GuardEnv(
    val home: String,
    val cwd: String?,
    val sharedStorage: String = "/storage/emulated/0",
    /** Android's shell through Shizuku (run_system_command): it can reach every app's processes, Termux's shell only its own. */
    val androidShell: Boolean = false,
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
        scanText(shellRuleText(command), ctx, SHELL_SCOPES, raw = unquoted(command), pathText = command)
        return finish(ctx, extraPaths)
    }

    /**
     * The text of a script the command runs. [name] is its file name and [runner] the program the command runs it with
     * (bash, python3, node…; null when unknown): together with its #! line they tell its language. A shell script is read
     * command by command; a program in another language is read as code, without its comments and docstrings, plus the
     * commands it hands to a shell ([ScriptText.runs]).
     */
    fun assessScript(text: String, env: GuardEnv, name: String? = null, runner: String? = null): Assessment {
        val ctx = Ctx(env)
        ctx.opaque = true
        val lang = ScriptText.language(runner, name, text)
        if (lang == ScriptText.Lang.SHELL) shellLines(text, ctx, 1, keepLine = false) else scanCode(text, lang, ctx, 1)
        // Text whose origin isn't known at all (no file name, no program, no #! line) is read both ways.
        if (runner == null && name == null && lang == ScriptText.Lang.SHELL && !text.startsWith("#!")) scanCode(text, ScriptText.Lang.OTHER, ctx, 1)
        ctx.line = null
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

    /** A set of reasons that remembers, for each, what was being read when it was first added (see [Assessment.evidence]). */
    private class Flagged(private val ctx: Ctx) : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            if (element !in ctx.evidence) ctx.here()?.let { ctx.evidence[element] = it }
            return super.add(element)
        }
    }

    private class Ctx(val env: GuardEnv) {
        /** Reason → the text that set it off. */
        val evidence = HashMap<String, String>()
        /** The simple command being read right now, and the script line it is on (assessScript only). */
        var current: String? = null
        var line: Int? = null
        fun here(): String? = current?.let { excerpt((line?.let { n -> "line $n: " } ?: "") + it) }
        /** Shell variables assigned earlier in the command or script with a value the guard can read (see [resolveVars]). */
        val vars = HashMap<String, String>()
        /**
         * The tokenizer reads "$(cmd …)" as a "$" word followed by cmd as its own command. A word that needs to know what
         * that command is (X=$(mktemp -d), kill $(cat x.pid)) leaves this to be called with the next command read.
         */
        var afterSubst: ((String, List<String>) -> Unit)? = null
        val blocks: LinkedHashSet<String> = Flagged(this)
        val asks: LinkedHashSet<String> = Flagged(this)
        val mutated = LinkedHashSet<String>()
        val mentioned = LinkedHashSet<String>()
        val scripts = LinkedHashSet<String>()
        /** The program each script is run with (bash, python3…), for its language. */
        val scriptRunners = HashMap<String, String>()
        var opaque = false
        var anyNonReadOnly = false
        /** Something in the command is seen to change files (see [Assessment.writer]). Always implies [anyNonReadOnly]. */
        var writes = false
        var needsWorkingTree = false
        /**
         * Files this command writes with text it contains (cat > run.py <<EOF, echo … > x.sh), by absolute path. When the
         * same command then runs one of them, that text is what runs: the file doesn't exist yet for the harness to read.
         */
        val writtenFiles = HashMap<String, String>()
        /** What is piped into the command being read was read already (see readPipedText). */
        var seenInput = false
        /** How many commands deep this is inside a find -exec that is being read to see what it does. */
        var execDepth = 0
        /** Where relative paths resolve right now; changes with cd. */
        var cwd: String? = env.cwd
        val workDirs = LinkedHashSet<String>()
    }

    private class Segment(val words: List<String>, val sep: Char)

    /** A heredoc body and the simple commands of the line that feeds it (they decide whether it is shell, code or text). */
    private class Heredoc(val body: String, val consumers: List<Segment>)

    // ------------------------------------------------------------------ tokenizer

    /**
     * Splits a command line into simple commands. Quotes and backslashes are honoured, `#` comments are skipped (a `#` that
     * starts a word, outside quotes, comments out the rest of the line, as in the shell), and heredoc bodies are returned as
     * text together with the commands of the line that reads them.
     */
    private fun split(command: String, heredocs: MutableList<Heredoc>): List<Segment> {
        val out = ArrayList<Segment>()
        var words = ArrayList<String>()
        val cur = StringBuilder()
        var inWord = false
        var sep = ';'
        var i = 0
        var lineStart = 0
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
                c == '#' && !inWord -> {
                    // A comment: nothing up to the end of the line is a command.
                    i = command.indexOf('\n', i).let { if (it < 0) command.length else it }
                }
                c == '\n' -> {
                    endSegment('\n'); i++
                    val consumers = out.subList(lineStart, out.size).toList()
                    pendingHeredoc?.let { (delim, strip) ->
                        val body = StringBuilder()
                        while (i < command.length) {
                            val eol = command.indexOf('\n', i).let { if (it < 0) command.length else it }
                            val line = command.substring(i, eol)
                            i = minOf(eol + 1, command.length)
                            if ((if (strip) line.trim() else line) == delim) break
                            body.append(line).append('\n')
                        }
                        heredocs.add(Heredoc(body.toString(), consumers))
                        pendingHeredoc = null
                    }
                    lineStart = out.size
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
                        if (c == '>' && i < command.length && command[i] == '|') i++ // >| is a redirect, not a pipe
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
    /** Prefix programs that take options, and which of those options take a separate value. */
    private val OPTION_VALUES = mapOf(
        "xargs" to setOf("-n", "-I", "-P", "-d", "-s", "-L", "-E", "-a", "-l"),
        "nice" to setOf("-n", "--adjustment"),
        "ionice" to setOf("-c", "-n", "-p", "--class", "--classdata"),
        "stdbuf" to emptySet(),
        "time" to emptySet(),
        "timeout" to setOf("-k", "-s", "--kill-after", "--signal"),
        "env" to setOf("-u", "-C", "-S", "--unset", "--chdir", "--split-string"),
        "sudo" to setOf("-u", "-g", "-h", "-p", "-C", "-D", "-R", "-r", "-t", "-U", "--user", "--group", "--host", "--prompt", "--chdir", "--chroot"),
        "doas" to setOf("-u", "-C"),
        "nohup" to emptySet(),
        "setsid" to emptySet(),
        "command" to emptySet(),
        "builtin" to emptySet(),
        "exec" to setOf("-a"),
    )

    /**
     * Index of the first word after the options of the wrapper [name] that starts at [from]: "nice -n 10 rm" gives the
     * index of rm. Without this an option such as -k in "timeout -k 2 5 rm -rf ~" would be taken for the command and
     * the real one never looked at.
     */
    private fun afterOptions(w: List<String>, from: Int, name: String): Int {
        val withValue = OPTION_VALUES[name]
        var i = from
        while (i < w.size && w[i].length > 1 && w[i].startsWith("-")) i += if (withValue != null && w[i] in withValue) 2 else 1
        return i
    }
    private val SHELLS = setOf("bash", "sh", "zsh", "dash", "ash", "ksh", "fish")
    private val INTERPRETERS = setOf("python", "python3", "python2", "node", "nodejs", "deno", "bun", "ruby", "perl", "php", "lua", "luajit", "Rscript", "julia", "tclsh")
    private val READ_ONLY = setOf(
        "ls", "cat", "head", "tail", "wc", "grep", "egrep", "fgrep", "rg", "ag", "echo", "printf", "pwd", "du", "df", "stat", "file", "diff", "cmp", "sort", "uniq",
        "cut", "tr", "which", "type", "env", "printenv", "date", "uname", "id", "whoami", "ps", "top", "free", "uptime", "tree", "jq", "sha256sum", "sha1sum", "md5sum",
        "cksum", "basename", "dirname", "realpath", "readlink", "seq", "true", "false", "test", "[", "[[", "sleep", "nl", "tac", "rev", "fold", "column", "less", "more",
        "hexdump", "xxd", "od", "strings", "lsof", "ping", "nslookup", "dig", "traceroute", "getprop", "dumpsys", "logcat", "cd", "export", "set", "unset", "alias",
        "pushd", "popd", "read", "wait", "history", "man", "help", "info", "yes", "bc", "expr", "cal", "hostname", "nproc", "termux-info", "termux-battery-status",
        "termux-wifi-connectioninfo", "termux-location", "termux-clipboard-get", "termux-tts-speak", "termux-toast", "termux-vibrate", "termux-notification",
        // Programs that only print (any output file they could take is handled in [verb]):
        "zcat", "gzcat", "bzcat", "xzcat", "zgrep", "zless", "zipinfo", "readelf", "objdump", "nm", "ldd", "sha512sum", "b2sum", "sum", "base64", "comm", "join",
        "paste", "expand", "unexpand", "fmt", "pr", "shuf", "tsort", "numfmt", "dir", "vdir", "lsattr", "getconf", "locale", "tty", "who", "w", "last", "groups",
        "arch", "factor", "pgrep", "pidof", "pstree", "ss", "netstat",
        // Shell control words and builtins that change no file by themselves (what a loop body runs is read as its own command):
        "for", "done", "fi", "esac", "case", "select", "local", "declare", "typeset", "return", "break", "continue", "shift", "let", "getopts", "exit", ":",
    )

    private val EXACT_WRITERS = setOf("rm", "unlink", "rmdir", "mkdir", "touch", "mv", "cp", "ln", "tee", "dd")

    private fun base(word: String): String = word.substringAfterLast('/')

    private fun analyse(command: String, ctx: Ctx, depth: Int) {
        if (depth > 3) { ctx.asks.add("nested shell commands too deep to check"); return }
        val heredocs = ArrayList<Heredoc>()
        val segments = split(command, heredocs)
        // A heredoc is read as what the command reading it makes of it: commands for a shell, code for an interpreter,
        // nothing for cat or tee writing a file (a note that mentions "reboot" reboots nothing).
        heredocs.forEach { h ->
            val readers = h.consumers.map { cmdOf(it.words) }
            val interpreter = readers.firstOrNull { it in INTERPRETERS || it.startsWith("python3.") }
            when {
                readers.any { it in SHELLS || it in SHELL_LIKE } -> {
                    ctx.opaque = true
                    if (depth < 3) shellLines(h.body, ctx, depth + 1, keepLine = true)
                }
                interpreter != null -> { ctx.opaque = true; scanCode(h.body, ScriptText.language(interpreter, null, h.body), ctx, depth + 1) }
                readers.isNotEmpty() && readers.all { it in DATA_READERS } -> rememberWrites(h.consumers, h.body, ctx)
                else -> {
                    ctx.opaque = true
                    scanText(h.body, ctx)
                    if (depth < 3) shellLines(h.body, ctx, depth + 1, keepLine = true)
                }
            }
        }
        for ((idx, seg) in segments.withIndex()) {
            ctx.seenInput = idx > 0 && seg.sep == '|' && readPipedText(segments[idx - 1], seg, heredocs, ctx, depth)
            val c = cmdOf(seg.words)
            if (c == "echo" || c == "printf") echoWrites(seg, c, ctx)
            runsWritten(seg, ctx, depth)
            segment(seg, ctx, depth)
            ctx.seenInput = false
        }
    }

    /** cat > F, tee F, cat >> F: remembers [body] as the text of F (see [Ctx.writtenFiles]). */
    private fun rememberWrites(consumers: List<Segment>, body: String, ctx: Ctx) {
        for (s in consumers) {
            val w = s.words
            for ((k, x) in w.withIndex()) if ((x == ">" || x == ">>") && k + 1 < w.size) norm(w[k + 1], ctx.env, ctx.cwd)?.let { ctx.writtenFiles[it] = body }
            if (cmdOf(w) == "tee") w.drop(w.indexOfFirst { base(it) == "tee" } + 1).filter { !it.startsWith("-") && it != ">" && it != ">>" && !isSink(it) }
                .forEach { f -> norm(f, ctx.env, ctx.cwd)?.let { ctx.writtenFiles[it] = body } }
        }
    }

    /** echo … > F and printf … > F: the printed words become the text of F. */
    private fun echoWrites(seg: Segment, cmd: String, ctx: Ctx) {
        val w = seg.words
        val r = w.indexOfFirst { it == ">" || it == ">>" }
        if (r < 0 || r + 1 >= w.size) return
        val words = w.subList(w.indexOfFirst { base(it) == cmd } + 1, r).filter { !(cmd == "echo" && it.matches(Regex("-[neE]+"))) }
        val text = words.joinToString(" ").let { if (cmd == "printf" || "-e" in w) it.replace("\\n", "\n") else it }
        norm(w[r + 1], ctx.env, ctx.cwd)?.let { ctx.writtenFiles[it] = text }
    }

    /**
     * The command runs a file written earlier in the same command (python3 x.py, bash x.sh, ./x.sh, sh x): what it runs is
     * the text written there, read now in the file's language.
     */
    private fun runsWritten(seg: Segment, ctx: Ctx, depth: Int) {
        if (ctx.writtenFiles.isEmpty() || depth >= 3) return
        val w = seg.words.filter { !ENV_ASSIGN.matches(it) }
        if (w.isEmpty()) return
        val first = w.first()
        val runner = base(first)
        val file = when {
            runner in SHELLS || runner in INTERPRETERS || runner.startsWith("python3.") || runner == "source" || runner == "." ->
                w.drop(1).firstOrNull { !it.startsWith("-") }
            else -> first
        } ?: return
        val path = norm(file, ctx.env, ctx.cwd) ?: return
        val body = ctx.writtenFiles.remove(path) ?: return
        val lang = ScriptText.language(if (file == first) null else runner, path, body)
        if (lang == ScriptText.Lang.SHELL) shellLines(body, ctx, depth + 1, keepLine = true) else scanCode(body, lang, ctx, depth + 1)
        ctx.opaque = true
    }

    /**
     * Code piped into a shell or interpreter from text the command itself contains (a heredoc into cat, or echo/printf of
     * literal words) is visible: it is read here as what it is, and the "runs code piped into …" question isn't needed.
     * Input the guard can't see (curl … | sh, cat file | python) still asks. Returns true when the input was read.
     */
    private fun readPipedText(source: Segment, reader: Segment, heredocs: List<Heredoc>, ctx: Ctx, depth: Int): Boolean {
        val from = cmdOf(source.words)
        val to = cmdOf(reader.words)
        val toShell = to in SHELLS
        val toCode = to in INTERPRETERS || to.startsWith("python3.")
        if (!toShell && !toCode) return false
        if (from == "cat" && source.words.count { !it.startsWith("-") } == 1) return heredocs.any { h -> h.consumers.any { it === source } }
        if (from != "echo" && from != "printf") return false
        val args = source.words.drop(source.words.indexOfFirst { base(it) == from } + 1).filter { !(from == "echo" && it.matches(Regex("-[neE]+"))) }
        if (args.isEmpty() || args.any { it.contains('$') || it.contains('`') || it == ">" || it == ">>" || it == "<" }) return false
        val text = args.joinToString(" ").let { if (from == "printf" || "-e" in source.words) it.replace("\\n", "\n").replace("\\t", "\t") else it }
        if (toShell) {
            if (depth < 3) shellLines(text, ctx, depth + 1, keepLine = true)
        } else {
            scanCode(text, ScriptText.language(to, null, text), ctx, depth + 1)
        }
        ctx.opaque = true
        return true
    }

    /** Programs that treat what they read as shell commands. */
    private val SHELL_LIKE = setOf("su", "ssh", "eval", "source", ".", "adb", "xargs", "parallel")

    /** Programs a heredoc gives only data to: they print, count, filter or store it, and never run it. */
    private val DATA_READERS = setOf(
        "cat", "tee", "head", "tail", "sort", "uniq", "wc", "grep", "egrep", "fgrep", "rg", "sed", "tr", "cut", "base64", "xxd", "od",
        "cmp", "diff", "column", "nl", "fold", "fmt", "less", "more", "jq", "md5sum", "sha1sum", "sha256sum", "read", "mapfile",
        "readarray", "done", "true", ":", "awk", "gawk", "mawk", "dd", "gzip", "xz", "bzip2", "termux-clipboard-set", "termux-toast",
    )

    /** The program a simple command runs: its first word after variable assignments and wrappers (sudo, timeout, nice…). */
    private fun cmdOf(w: List<String>): String {
        var i = 0
        while (i < w.size) {
            val x = w[i]
            when {
                x == ">" || x == ">>" || x == "<" -> i += 2
                ENV_ASSIGN.matches(x) -> i++
                x == "sudo" || x == "doas" || x == "nohup" || x == "setsid" || x == "env" -> i = afterOptions(w, i + 1, x)
                x == "timeout" -> { i = afterOptions(w, i + 1, "timeout"); if (i < w.size) i++ }
                base(x) in PREFIX_WORDS && base(x) != "xargs" -> i = afterOptions(w, i + 1, base(x))
                else -> return base(x)
            }
        }
        return ""
    }

    /**
     * Reads shell text one logical command at a time: a line, with its backslash-continued lines and any heredoc it opens.
     * Each is checked structurally and against the shell text rules, with its script line for the evidence. [keepLine] keeps
     * the line already set (a heredoc inside a script points at the line that opened it).
     */
    private fun shellLines(text: String, ctx: Ctx, depth: Int, keepLine: Boolean) {
        val lines = text.lines().take(4000)
        val outer = ctx.line
        var i = 0
        var caseDepth = 0
        while (i < lines.size) {
            val start = i
            val chunk = StringBuilder(lines[i])
            while (chunk.endsWith("\\") && i + 1 < lines.size) { chunk.setLength(chunk.length - 1); i++; chunk.append(' ').append(lines[i]) }
            // A quoted string that goes on over several lines is one command: MSG="…\nreboot later…" is text, not a reboot.
            while (!outsideQuotes(chunk.toString(), chunk.length) && i + 1 < lines.size && i - start < 200) { i++; chunk.append('\n').append(lines[i]) }
            // Inside case … esac, a pattern line ("reboot)", "--all|-a)") names a choice, not a command.
            val first = chunk.trim().split(Regex("\\s+")).firstOrNull().orEmpty()
            if (first == "case" && Regex("\\bin\\s*$").containsMatchIn(chunk.trim())) caseDepth++
            if (first == "esac" || chunk.trim().endsWith("esac")) caseDepth = maxOf(0, caseDepth - 1)
            if (caseDepth > 0 && first != "case") CASE_PATTERN.find(chunk)?.let { m -> chunk.replace(0, m.range.last + 1, " ".repeat(m.range.last + 1)) }
            heredocStart(chunk.toString())?.let { (strip, delim) ->
                while (i + 1 < lines.size) {
                    i++
                    chunk.append('\n').append(lines[i])
                    if ((if (strip) lines[i].trim() else lines[i]) == delim) break
                }
            }
            i++
            val piece = chunk.toString()
            if (piece.isBlank()) continue
            if (!keepLine) ctx.line = start + 1
            analyse(piece, ctx, depth)
            scanText(shellRuleText(piece), ctx, SHELL_SCOPES, if (keepLine) outer else start + 1, unquoted(piece), piece)
        }
        ctx.line = outer
    }

    private val CASE_PATTERN = Regex("""^\s*\(?\s*[^\s()|;]+(\s*\|\s*[^\s()|;]+)*\s*\)""")
    private val HEREDOC_START = Regex("""<<(-?)\s*(['"]?)([A-Za-z_][A-Za-z0-9_]*)\2""")

    /** The heredoc a line opens (strip tabs?, delimiter), when its `<<` is outside quotes; null when none. */
    private fun heredocStart(line: String): Pair<Boolean, String>? {
        for (m in HEREDOC_START.findAll(line)) {
            if (line.startsWith("<<<", m.range.first)) continue
            if (outsideQuotes(line, m.range.first)) return (m.groupValues[1] == "-") to m.groupValues[3]
        }
        return null
    }

    /** True when position [at] of [line] is not inside a '…' or "…" string. */
    private fun outsideQuotes(line: String, at: Int): Boolean {
        var q: Char? = null
        var i = 0
        while (i < at) {
            val c = line[i]
            when {
                c == '\\' && q != '\'' -> i++
                q == null && (c == '\'' || c == '"') -> q = c
                q != null && c == q -> q = null
            }
            i++
        }
        return q == null
    }

    /**
     * Shell text without its quoted strings and comments, punctuation intact: what the raw rules (the fork bomb) read, so
     * that a quoted mention of one in an echo or a note isn't taken for the thing itself.
     */
    private fun unquoted(text: String): String {
        val sb = StringBuilder()
        var q: Char? = null
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                q == null && c == '\\' && i + 1 < text.length -> { sb.append(c).append(text[i + 1]); i += 2; continue }
                q == null && (c == '\'' || c == '"') -> q = c
                q != null && c == q -> q = null
                q == '"' && c == '\\' -> i++
                q == null && c == '#' && (i == 0 || text[i - 1].isWhitespace() || text[i - 1] == ';') -> {
                    i = text.indexOf('\n', i).let { if (it < 0) text.length else it }
                    continue
                }
                q == null -> sb.append(c)
                c == '\n' -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }

    /**
     * Program code in [lang]: the code rules on the code without its comments and docstrings, then every command the
     * program hands to a shell, read as a shell command.
     */
    private fun scanCode(code: String, lang: ScriptText.Lang, ctx: Ctx, depth: Int) {
        val outer = ctx.line
        val stripped = ScriptText.stripComments(code, lang)
        scanText(stripped, ctx, CODE_SCOPES, outer)
        // Commands built from variables the program assigns elsewhere are resolved by ScriptText.runs; reading every string
        // of the program as a command instead would turn its messages ("at least one file…") into commands again.
        for (r in ScriptText.runs(stripped, lang).runs.take(400)) {
            val line = (outer ?: 1) + r.line - 1
            ctx.line = line
            analyse(r.command, ctx, maxOf(depth, 1))
            scanText(shellRuleText(r.command), ctx, SHELL_SCOPES, line, unquoted(r.command), r.command)
        }
        ctx.line = outer
    }

    /** Programs whose arguments are plain text, never run: their words can't set off a text rule. */
    // termux-notification is not here: its --action and --button actions are shell commands it runs when tapped.
    private val TEXT_ARGS = setOf("echo", "printf", "termux-toast", "termux-tts-speak", "test", "[", "[[", "true", "false", ":", "logger")
    /** Programs whose first operand is a pattern or script of their own (a search term, a sed script, a jq filter). */
    private val PATTERN_FIRST = setOf("grep", "egrep", "fgrep", "zgrep", "rg", "ag", "ack", "sed", "jq")
    /** What takes a command on its input: text piped into one of these is code after all. */
    private val RUNS_INPUT = SHELLS + INTERPRETERS + setOf("xargs", "eval", "su", "sudo", "doas", "source", ".", "parallel", "ssh", "adb")

    /**
     * [command] as the shell text rules should see it: comments and heredoc bodies gone (the tokenizer does that), and the
     * plain-text arguments of echo, printf and the like, the search pattern of grep, the script of sed and the message of
     * git commit blanked out, unless that text is piped into a shell or interpreter. Redirections stay. Before 1.19.2 the
     * rules read the raw text, so `echo "remember to git push"` asked for approval and `grep -rn FACTORY_RESET src/` was
     * blocked as a factory reset.
     */
    private fun shellRuleText(command: String): String {
        val segs = split(command, ArrayList())
        val sb = StringBuilder()
        for ((idx, seg) in segs.withIndex()) {
            if (idx > 0) sb.append(if (seg.sep == '\n') "\n" else " ${seg.sep} ")
            val w = seg.words
            val cmd = cmdOf(w)
            val fedToRunner = idx + 1 < segs.size && segs[idx + 1].sep == '|' && cmdOf(segs[idx + 1].words) in RUNS_INPUT
            val masked = HashSet<Int>()
            if (!fedToRunner) {
                val at = w.indexOfFirst { base(it) == cmd }
                if (at >= 0) {
                    var k = at + 1
                    var operand = 0
                    while (k < w.size) {
                        val x = w[k]
                        if (x == ">" || x == ">>" || x == "<") { k += 2; continue }
                        when {
                            cmd in TEXT_ARGS -> masked += k
                            cmd in PATTERN_FIRST -> {
                                if ((x == "-e" || x == "--regexp" || x == "--expression") && k + 1 < w.size) { masked += k + 1; k += 2; continue }
                                if (x.startsWith("--regexp=") || x.startsWith("--expression=") || (x.startsWith("-e") && x.length > 2 && cmd != "jq")) masked += k
                                else if (!x.startsWith("-") && operand++ == 0 && w.none { it == "-e" || it == "--regexp" || it == "--expression" || it.startsWith("--regexp=") || it.startsWith("--expression=") }) masked += k
                            }
                            cmd == "git" -> {
                                if ((x == "-m" || x == "--message" || x == "-F") && k + 1 < w.size) { masked += k + 1; k += 2; continue }
                                if (x.startsWith("--message=") || x.startsWith("--grep=") || (x.startsWith("-m") && x.length > 2)) masked += k
                            }
                        }
                        k++
                    }
                }
            }
            sb.append(w.indices.joinToString(" ") { if (it in masked) "…" else w[it] })
        }
        return sb.toString()
    }

    /** Reads one simple command, remembering it as the evidence for whatever it sets off. */
    private fun segment(seg: Segment, ctx: Ctx, depth: Int) {
        val before = ctx.current
        ctx.current = seg.words.joinToString(" ")
        try {
            segmentBody(seg, ctx, depth)
        } finally {
            ctx.current = before
        }
    }

    private fun segmentBody(seg: Segment, ctx: Ctx, depth: Int) {
        var w = seg.words
        // Redirections: the word after > or >> is a file that gets written.
        val kept = ArrayList<String>()
        var k = 0
        while (k < w.size) {
            val x = w[k]
            if ((x == ">" || x == ">>") && k + 1 < w.size) {
                val target = w[k + 1]
                // 2>/dev/null and > /dev/null write no file: they must not turn a read into a write.
                if (!isSink(target)) { markMutated(target, ctx); markWrite(ctx) }
                k += 2
            } else if (x == "<" && k + 2 < w.size && w[k + 1] == ">") { // <> file: opened for reading and writing, created if missing
                if (!isSink(w[k + 2])) { markMutated(w[k + 2], ctx); markWrite(ctx) }
                k += 3
            } else if (x == "<" && k + 1 < w.size) { k += 2 } else { kept.add(x); k++ }
        }
        w = kept
        var i = 0
        while (i < w.size) {
            val x = w[i]
            when {
                ENV_ASSIGN.matches(x) -> { assign(x, ctx); i++ }
                x == "sudo" || x == "doas" -> { ctx.asks.add("runs with elevated rights (sudo)"); i = afterOptions(w, i + 1, x) }
                x == "nohup" || x == "setsid" || x == "disown" -> { ctx.asks.add("starts a detached process that Stop cannot end"); i = afterOptions(w, i + 1, x) }
                x == "timeout" -> { i = afterOptions(w, i + 1, "timeout"); if (i < w.size) i++ } // the duration
                x == "env" -> i = afterOptions(w, i + 1, "env")
                // "command -v foo" only looks a program up.
                x == "command" && i + 1 < w.size && (w[i + 1] == "-v" || w[i + 1] == "-V") -> return
                base(x) in PREFIX_WORDS -> {
                    // The options of xargs, nice and the like come before the command they start: "xargs -0 grep -l x".
                    i = afterOptions(w, i + 1, base(x))
                }
                else -> break
            }
        }
        if (i >= w.size) return
        val cmd = base(w[i])
        val args = w.subList(i + 1, w.size)
        val piped = seg.sep == '|'
        ctx.afterSubst?.let { f -> ctx.afterSubst = null; f(cmd, args) }
        // export X=…, local X=…: assignments too.
        if (cmd in ASSIGNERS) args.filter { ENV_ASSIGN.matches(it) }.forEach { assign(it, ctx) }
        // for NAME in WORDS: NAME stands for any of WORDS, so it is resolved to the folder that holds all of them
        // (rm -rf "$f" then deletes inside that folder, never more). Unknown words leave NAME unresolved.
        if (cmd == "for" && args.size >= 2 && args[1] == "in") forLoop(args[0], args.drop(2), ctx)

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
                if (c >= 0 && c + 1 < args.size) {
                    // The text after -c is the whole command: reading it tells what the shell does.
                    analyse(args[c + 1], ctx, depth + 1)
                } else {
                    val file = args.firstOrNull { !it.startsWith("-") }
                    if (file != null) { ctx.opaque = true; addScript(file, ctx, cmd) }
                    else if (piped && !ctx.seenInput) ctx.asks.add("runs code piped into a shell")
                    ctx.anyNonReadOnly = true
                }
            }
            cmd == "eval" -> { analyse(args.joinToString(" "), ctx, depth + 1); ctx.anyNonReadOnly = true }
            cmd in INTERPRETERS || cmd.startsWith("python3.") -> {
                ctx.opaque = true; ctx.anyNonReadOnly = true
                // perl -pi and ruby -i edit the files they are given in place.
                if ((cmd == "perl" || cmd == "ruby") && args.any { it.length > 1 && it[0] == '-' && it[1] != '-' && it.drop(1).takeWhile { c -> c.isLetter() }.contains('i') }) ctx.writes = true
                val inline = args.indexOfFirst { it == "-c" || it == "-e" || it == "-E" || it == "--eval" }
                if (inline >= 0 && inline + 1 < args.size) {
                    scanCode(args[inline + 1], ScriptText.language(cmd, null, ""), ctx, depth + 1)
                } else {
                    val file = args.firstOrNull { !it.startsWith("-") }
                    if (file != null && file != "-") addScript(file, ctx, cmd)
                    else if (piped && !ctx.seenInput) ctx.asks.add("runs code piped into an interpreter")
                }
            }
            else -> {
                // Only narrow backups for commands whose complete destination set is parsed below.
                val preciseWriter = cmd in EXACT_WRITERS &&
                    (cmd !in setOf("cp", "mv", "ln") || args.none { it.startsWith("-") })
                // Copy/move/link options may hide a destination or create backup siblings.
                if (cmd !in READ_ONLY && !preciseWriter) ctx.needsWorkingTree = true
                verb(cmd, args, ctx, piped)
            }
        }
    }

    private fun explainInto(command: String, env: GuardEnv, startCwd: String?, out: MutableList<String>, depth: Int) {
        if (depth > 3) { out.add("Runs further nested commands."); return }
        val heredocs = ArrayList<Heredoc>()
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
                    ENV_ASSIGN.matches(x) -> i++
                    x == "sudo" || x == "doas" -> { elevated.add("with elevated rights"); i = afterOptions(w, i + 1, x) }
                    x == "nohup" || x == "setsid" -> { elevated.add("detached, so Stop cannot end it"); i = afterOptions(w, i + 1, x) }
                    x == "timeout" -> { i = afterOptions(w, i + 1, "timeout"); if (i < w.size) i++ }
                    x == "env" || base(x) in PREFIX_WORDS -> i = afterOptions(w, i + 1, base(x))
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
        heredocs.forEach { out.add("Passes a block of text/code to a program: " + it.body.replace('\n', ' ').take(100)) }
        if (out.isEmpty()) out.add("Only reads or prints information.")
    }

    private fun isSink(p: String) = p == "/dev/null" || p == "/dev/stdout" || p == "/dev/stderr" || p == "/dev/tty" || p == "/dev/stdin" || p.startsWith("&")

    private fun addScript(file: String, ctx: Ctx, runner: String) {
        norm(file, ctx.env, ctx.cwd)?.let { ctx.scripts.add(it); ctx.mentioned.add(it); ctx.scriptRunners.putIfAbsent(it, runner) }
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

    private fun markMutated(raw: String, ctx: Ctx, destructive: Boolean = false, recursive: Boolean = false) {
        val word = resolveVars(raw, ctx)
        val glob = word.any { it in "*?[" }
        val p = norm(word, ctx.env, ctx.cwd)
        if (p == null) {
            ctx.needsWorkingTree = true
            if (destructive && (recursive || glob)) ctx.asks.add("deletes a path built from a variable the guard cannot resolve ($word)")
            return
        }
        ctx.mutated.add(p)
        if (isBroad(p, ctx.env) && (destructive && (recursive || glob))) {
            ctx.blocks.add("would delete or damage ${show(p, ctx.env)}")
        }
    }

    private val ASSIGNERS = setOf("export", "local", "readonly", "declare", "typeset")
    private val VAR_REF = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)(:?[-?=+][^}]*)?\}|\$([A-Za-z_][A-Za-z0-9_]*)""")
    private val MKTEMP = Regex("""^\$\(\s*mktemp\b[^)]*\)$|^`\s*mktemp\b[^`]*`$""")

    /**
     * Records NAME=value. A value the guard can read (literal, or made of variables it knows) is kept; anything else
     * (command output, arithmetic, an unknown variable) forgets NAME, so it stays unresolved. A fresh `mktemp` folder
     * counts as a place in Termux's temp folder: deleting it again is what such scripts do.
     */
    private fun assign(word: String, ctx: Ctx) {
        val name = word.substringBefore('=')
        val value = word.substringAfter('=')
        if (MKTEMP.matches(value.trim())) { ctx.vars[name] = ctx.env.prefix + "/tmp/mktemp.$name"; return }
        if (value == "$" || value == "`") {
            // X=$(…): known only if the command inside is mktemp.
            ctx.vars.remove(name)
            ctx.afterSubst = { cmd, _ -> if (cmd == "mktemp") ctx.vars[name] = ctx.env.prefix + "/tmp/mktemp.$name" }
            return
        }
        val v = resolveVars(value, ctx)
        // HOME, PREFIX, TMPDIR and PWD at the start are read by norm(); anything else with a $ stays unknown.
        if ((v.contains('$') && !VAR_PATH.matches(v)) || v.contains('`')) ctx.vars.remove(name) else ctx.vars[name] = v
    }

    private fun forLoop(name: String, words: List<String>, ctx: Ctx) {
        val items = words.map { resolveVars(it, ctx) }
        if (items.isEmpty() || items.any { it.contains('$') || it.contains('`') }) { ctx.vars.remove(name); return }
        val paths = items.map { norm(it.trimEnd('/'), ctx.env, ctx.cwd) }
        if (paths.any { it == null }) { ctx.vars.remove(name); return }
        // The deepest folder that holds every item.
        var common = paths.first()!!.substringBeforeLast('/', "/")
        for (p in paths.drop(1)) while (common.isNotEmpty() && p != common && !p!!.startsWith("$common/")) common = common.substringBeforeLast('/', "")
        ctx.vars[name] = if (paths.size == 1) paths.first()!! else (common.ifEmpty { "/" } + "/*")
    }

    /**
     * Replaces $NAME, ${NAME}, ${NAME:?msg} and ${NAME:-default} with values recorded by [assign]. Unknown names are
     * left as they are (and keep the path unresolved). HOME, PREFIX, TMPDIR and PWD are left for [norm], which knows them.
     */
    internal fun resolveVarsFor(word: String, vars: Map<String, String>): String {
        if (!word.contains('$')) return word
        return VAR_REF.replace(word) { m ->
            val name = m.groupValues[1].ifEmpty { m.groupValues[3] }
            val op = m.groupValues[2]
            val known = vars[name]
            when {
                known != null -> known
                op.startsWith(":-") || op.startsWith("-") -> {
                    val def = op.substringAfter('-')
                    if (def.contains('$')) m.value else def
                }
                // ${HOME:?} stops the script when HOME is unset, so where it continues HOME is simply HOME.
                op.startsWith(":?") || op.startsWith("?") -> "\${" + name + "}"
                else -> m.value
            }
        }
    }

    private fun resolveVars(word: String, ctx: Ctx): String = resolveVarsFor(word, ctx.vars)

    /** The command changes files: it is not read-only, and it is a writer ([Assessment.writer]). */
    private fun markWrite(ctx: Ctx) { ctx.anyNonReadOnly = true; ctx.writes = true }

    /** The output file of a program that takes one: "-o FILE", "-oFILE", "--output FILE" or "--output=FILE". */
    private fun flagValue(args: List<String>, short: Char?, long: String?): String? {
        for ((i, x) in args.withIndex()) {
            if (x == "--") break
            if (long != null && x == "--$long") return args.getOrNull(i + 1)
            if (long != null && x.startsWith("--$long=")) return x.substringAfter('=')
            if (short != null && x == "-$short") return args.getOrNull(i + 1)
            if (short != null && x.length > 2 && x[0] == '-' && x[1] == short) return x.substring(2)
        }
        return null
    }

    /** A program was told to write its result to [path]. "-" and /dev/null write no file. */
    private fun writesTo(path: String?, ctx: Ctx) {
        if (path == null || path == "-" || isSink(path)) return
        markWrite(ctx)
        markMutated(path, ctx)
    }

    /**
     * awk only prints unless its program redirects (print > file), pipes (print | "cmd", "cmd" | getline), calls system(),
     * or loads a program file or an extension (-f, -i inplace, -l). Anything that might is not treated as a read.
     * A comparison such as $3 > 5 is not a redirect, because only the print statement redirects.
     */
    private val AWK_DANGER = Regex("\\bprintf?\\b[^;}\\n]*(>|\\|)|\\|\\s*&?\\s*getline|\\bsystem\\s*\\(|@load|@include")
    private val AWK_SINK = Regex(">\\s*\"/dev/(stderr|stdout|null)\"")

    private fun awkOnlyPrints(args: List<String>): Boolean {
        var skip = false
        for (x in args) {
            if (skip) { skip = false; continue }
            when {
                x == "--" -> {}
                x == "-F" || x == "-v" -> skip = true
                x.startsWith("-F") || (x.startsWith("-v") && !x.startsWith("--")) -> {}
                x == "-f" || x == "-i" || x == "-l" || x == "-E" -> return false
                !x.startsWith("--") && (x.startsWith("-f") || x.startsWith("-i") || x.startsWith("-l") || x.startsWith("-E")) -> return false
                x.startsWith("--file") || x.startsWith("--include") || x.startsWith("--load") || x.startsWith("--exec") -> return false
                // gawk's profiler, pretty-printer and variable dump write a file (awkprof.out, awkvars.out, or the one named).
                !x.startsWith("--") && (x.startsWith("-p") || x.startsWith("-o") || x.startsWith("-d") || x.startsWith("-D")) -> return false
                x.startsWith("--profile") || x.startsWith("--pretty-print") || x.startsWith("--dump-variables") || x.startsWith("--debug") -> return false
                AWK_DANGER.containsMatchIn(x.replace(AWK_SINK, "")) -> return false
            }
        }
        return true
    }

    /** sed -n 'w out' and s/x/y/w out write a file; the e command and flag run a command. -f runs a script file. */
    private val SED_RISKY = Regex("(^|[;{}\\n!/\$0-9,])\\s*[wWe](\\s|/|$)|/[gpiImM0-9]*[we][gpiImM0-9]*(\\s|$)")

    private fun sedOnlyPrints(args: List<String>): Boolean {
        if ("--sandbox" in args) return true // the w, r and e commands are refused
        var i = 0
        var script: String? = null
        val scripts = ArrayList<String>()
        while (i < args.size) {
            val x = args[i]
            when {
                x == "-e" || x == "--expression" -> { args.getOrNull(i + 1)?.let { scripts.add(it) }; i++ }
                x.startsWith("--expression=") -> scripts.add(x.substringAfter('='))
                x == "-f" || x == "--file" || x.startsWith("--file=") || (x.startsWith("-f") && !x.startsWith("--")) -> return false
                x.startsWith("-") -> {}
                script == null && scripts.isEmpty() -> script = x
            }
            i++
        }
        script?.let { scripts.add(it) }
        return scripts.none { SED_RISKY.containsMatchIn(it) }
    }

    /** The command words after -exec / -execdir (and -ok / -okdir) of a find, up to the closing ; or +. */
    private fun findExecs(args: List<String>): List<List<String>> {
        val out = ArrayList<List<String>>()
        var i = 0
        while (i < args.size) {
            if (args[i] == "-exec" || args[i] == "-execdir" || args[i] == "-ok" || args[i] == "-okdir") {
                var j = i + 1
                val words = ArrayList<String>()
                while (j < args.size && args[j] != ";" && args[j] != "+") { words.add(args[j]); j++ }
                out.add(words)
                i = j
            }
            i++
        }
        return out
    }

    /** Reads what a command run by find does, as a command of its own, without adding anything to [ctx] but its risks. */
    private fun execProbe(words: List<String>, ctx: Ctx): Ctx {
        val sub = Ctx(ctx.env)
        sub.cwd = ctx.cwd
        sub.execDepth = ctx.execDepth + 1
        if (words.isEmpty() || sub.execDepth > 3) { sub.anyNonReadOnly = true; return sub }
        segment(Segment(words, ';'), sub, 1)
        return sub
    }

    /** "git -C dir -c k=v status -s" → ("status", ["-s"]). */
    private fun gitSub(args: List<String>): Pair<String, List<String>> {
        var i = 0
        while (i < args.size) {
            val x = args[i]
            when {
                x == "-C" || x == "-c" || x == "--git-dir" || x == "--work-tree" || x == "--namespace" -> i += 2
                x.startsWith("-") -> i++
                else -> return x to args.subList(i + 1, args.size)
            }
        }
        return "" to emptyList()
    }

    private val GIT_READ = setOf("status", "log", "diff", "show", "blame", "rev-parse", "describe", "ls-files", "grep", "ls-tree", "cat-file", "shortlog",
        "rev-list", "name-rev", "for-each-ref", "show-ref", "merge-base", "diff-tree", "check-ignore", "ls-remote", "whatchanged", "count-objects", "var", "version", "help")

    private fun gitOnlyReads(sub: String, rest: List<String>): Boolean {
        val a = parseArgs(rest)
        return when (sub) {
            "" -> true // git --version, git --help
            in GIT_READ -> true
            "branch" -> a.operands.isEmpty() && a.short.none { it in "dDmMcCuf" } &&
                a.long.none { it in setOf("delete", "move", "copy", "set-upstream-to", "unset-upstream", "edit-description", "force") }
            "tag" -> a.operands.isEmpty() || 'l' in a.short || "list" in a.long
            "config" -> a.long.any { it in setOf("get", "get-all", "get-regexp", "list", "get-urlmatch", "show-origin") } || 'l' in a.short ||
                (a.operands.size == 1 && a.long.none { it in setOf("add", "unset", "unset-all", "replace-all", "edit", "remove-section", "rename-section") } && 'e' !in a.short)
            "remote" -> a.operands.isEmpty() || a.operands.first() in setOf("show", "get-url")
            "stash" -> a.operands.firstOrNull() in setOf("list", "show")
            "worktree" -> a.operands.firstOrNull() == "list"
            "submodule" -> a.operands.firstOrNull() == "status"
            "reflog" -> a.operands.isEmpty() || a.operands.first() == "show"
            else -> false
        }
    }

    /** Archive tools: true when the invocation only lists, tests or prints, and does not unpack or pack anything. */
    private fun archiveOnlyReads(cmd: String, args: List<String>, a: Args): Boolean = when (cmd) {
        "unzip" -> a.short.any { it in "lZtpvc" } && args.none { it == "-d" || (it.startsWith("-d") && it.length > 2) }
        "tar", "bsdtar" -> {
            // "tar tf x.tar" has no dash: its first word is the flags.
            val first = args.firstOrNull()
            val old = if (first != null && !first.startsWith("-") && first.all { it.isLetter() }) first.toSet() else emptySet()
            val flags = a.short + old
            ('t' in flags || "list" in a.long) &&
                flags.none { it in "xcruAIF" } &&
                a.long.none { it in setOf("extract", "get", "create", "append", "update", "delete", "concatenate", "remove-files", "use-compress-program", "checkpoint-action", "to-command", "info-script", "new-volume-script", "rsh-command") }
        }
        "7z", "7za" -> a.operands.firstOrNull() in setOf("l", "t")
        "gunzip", "gzip", "bzip2", "xz" -> a.short.any { it in "ctl" } || a.long.any { it in setOf("stdout", "to-stdout", "test", "list") }
        else -> false
    }

    private val WRITE_VERBS = setOf("install", "i", "ci", "uninstall", "remove", "rm", "add", "update", "upgrade", "up", "link", "unlink", "publish", "pack",
        "prune", "dedupe", "init", "create", "new", "get", "clean", "fix", "format", "fmt", "tidy")
    private val PKG_READ = mapOf(
        "pip" to setOf("list", "show", "freeze", "check", "--version", "-V", "help", "debug", "index", "inspect"),
        "npm" to setOf("ls", "list", "view", "info", "show", "outdated", "why", "explain", "--version", "-v", "help", "ping", "root", "prefix", "bin", "search"),
        // cargo tree and cargo metadata can write Cargo.lock; go env -w writes a file: not counted as reads
        "cargo" to setOf("--version", "-V", "search", "help", "locate-project"),
        "gem" to setOf("list", "info", "search", "which", "environment", "--version", "help", "contents", "dependency", "query"),
        "go" to setOf("version", "list", "help", "doc"),
    )
    private fun pkgFamily(cmd: String) = when (cmd) { "pip", "pip3" -> "pip"; "npm", "pnpm", "yarn" -> "npm"; else -> cmd }

    private val SQLITE_RISKY = Regex("(?i)\\b(writefile|load_extension|attach|edit)\\b|(^|\\n)\\s*\\.")
    private val WGET_STDOUT = Regex("^-[A-Za-z]*O-$")

    private fun verb(cmd: String, args: List<String>, ctx: Ctx, piped: Boolean) {
        val a = parseArgs(args)
        val recursive = 'r' in a.short || 'R' in a.short || "recursive" in a.long
        when (cmd) {
            "rm", "unlink", "shred" -> {
                markWrite(ctx)
                a.operands.forEach { markMutated(it, ctx, destructive = true, recursive = recursive || cmd == "shred") }
            }
            "rmdir", "truncate", "touch", "mkdir", "mkfifo", "mknod" -> {
                markWrite(ctx)
                a.operands.filter { !(cmd == "truncate" && it.all { c -> c.isDigit() }) }.forEach { markMutated(it, ctx, destructive = cmd == "rmdir") }
            }
            "mv" -> {
                markWrite(ctx)
                a.operands.forEach { markMutated(it, ctx, destructive = true, recursive = true) }
            }
            "cp", "install", "ln", "rsync", "scp" -> {
                markWrite(ctx)
                a.operands.forEach { if (!it.contains(':') || it.startsWith("/") || it.startsWith("~") || it.startsWith(".")) markMutated(it, ctx) }
                if (cmd == "rsync" || cmd == "scp") {
                    if (a.operands.any { REMOTE_OPERAND.containsMatchIn(it) || it.contains("://") }) ctx.asks.add("copies data to or from another computer")
                }
            }
            "chmod", "chown", "chgrp" -> {
                markWrite(ctx)
                a.operands.drop(1).forEach { markMutated(it, ctx, destructive = true, recursive = recursive) }
            }
            "tee" -> {
                ctx.anyNonReadOnly = true
                a.operands.forEach { if (!isSink(it)) { ctx.writes = true; markMutated(it, ctx) } }
            }
            "dd" -> {
                ctx.anyNonReadOnly = true
                args.filter { it.startsWith("of=") }.forEach { arg ->
                    val t = arg.removePrefix("of=")
                    if (!isSink(t)) { ctx.writes = true; markMutated(t, ctx) }
                }
            }
            "sed" -> {
                if (a.short.contains('i') || args.any { it.startsWith("-i") } || "in-place" in a.long) {
                    markWrite(ctx)
                    a.operands.drop(1).forEach { markMutated(it, ctx) }
                } else if (!sedOnlyPrints(args)) ctx.anyNonReadOnly = true
            }
            "perl" -> {
                if (a.short.contains('i') || args.any { it.startsWith("-i") }) {
                    markWrite(ctx)
                    a.operands.drop(1).forEach { markMutated(it, ctx) }
                } else { ctx.opaque = true; ctx.anyNonReadOnly = true }
            }
            "awk", "gawk", "mawk", "nawk" -> {
                if (!awkOnlyPrints(args)) {
                    ctx.anyNonReadOnly = true
                    a.operands.filter { looksLikePath(it) }.forEach { norm(it, ctx.env, ctx.cwd)?.let { p -> ctx.mentioned.add(p) } }
                }
            }
            "sort", "shuf" -> writesTo(flagValue(args, 'o', "output"), ctx)
            "less", "more" -> { writesTo(flagValue(args, 'o', "log-file"), ctx); writesTo(flagValue(args, 'O', "LOG-FILE"), ctx) }
            "rg", "ag" -> if (args.any { it.startsWith("--pre") || it.startsWith("--hostname-bin") || it.startsWith("--pager") }) ctx.anyNonReadOnly = true // runs a program per file
            "file" -> if ('C' in a.short || "compile" in a.long) markWrite(ctx) // file -C writes a compiled magic file
            "history" -> if (args.isNotEmpty()) ctx.anyNonReadOnly = true // history -w and -a write the history file
            "tree" -> writesTo(flagValue(args, 'o', null), ctx)
            "logcat" -> writesTo(flagValue(args, 'f', "file"), ctx)
            "uniq" -> if (a.operands.size >= 2) writesTo(a.operands[1], ctx)
            "xxd" -> if ('r' in a.short && a.operands.size >= 2) writesTo(a.operands[1], ctx)
            "find" -> {
                val fileWriters = args.indices.filter { args[it] == "-fprint" || args[it] == "-fprintf" || args[it] == "-fls" || args[it] == "-fprint0" }
                fileWriters.forEach { writesTo(args.getOrNull(it + 1), ctx) }
                val del = "-delete" in args
                val prompts = args.any { it == "-ok" || it == "-okdir" }
                // What a find runs on every match is a command of its own: reading it tells whether the find only reads.
                var execWrites = false
                var execUnknown = false
                val findRoot = args.takeWhile { !it.startsWith("-") && it != "(" && it != "!" }.firstOrNull() ?: "."
                if (!prompts) for (words in findExecs(args)) {
                    // {} stands for what find found, which lies under the folder it searches.
                    val sub = execProbe(words.map { if (it == "{}") findRoot else it }, ctx)
                    ctx.asks.addAll(sub.asks); ctx.blocks.addAll(sub.blocks)
                    if (sub.writes) { execWrites = true; ctx.mutated.addAll(sub.mutated) } else if (sub.anyNonReadOnly || sub.opaque) execUnknown = true
                }
                if (del || prompts || execWrites || execUnknown) {
                    ctx.anyNonReadOnly = true
                    if (del || prompts || execWrites) ctx.writes = true
                    a.operands.takeWhile { !it.startsWith("-") && it != "(" && it != "!" }.ifEmpty { listOf(".") }
                        .forEach { markMutated(it, ctx, destructive = del || args.any { x -> x == "rm" }, recursive = true) }
                }
            }
            "unzip", "7z", "7za", "tar", "bsdtar", "cpio", "gunzip", "gzip", "bzip2", "xz", "zip" -> {
                if (cmd == "cpio") ctx.anyNonReadOnly = true // reads or writes depending on a flag that is easy to miss
                else if (!archiveOnlyReads(cmd, args, a)) markWrite(ctx)
                if (ctx.anyNonReadOnly) {
                    val dirFlag = args.indexOfFirst { it == "-d" || it == "-C" || it == "--directory" }
                    if (dirFlag >= 0 && dirFlag + 1 < args.size) markMutated(args[dirFlag + 1], ctx)
                    else args.filter { it.startsWith("--directory=") }.forEach { markMutated(it.substringAfter('='), ctx) }
                    a.operands.forEach { if (looksLikePath(it)) norm(it, ctx.env, ctx.cwd)?.let { p -> ctx.mentioned.add(p) } }
                }
            }
            "curl", "wget", "aria2c" -> {
                fun takesOutput(x: String): Boolean = x == "-o" || x == "--output" || x == "-P" || x == "--directory-prefix" ||
                    (cmd != "curl" && x == "-O") || (cmd == "aria2c" && x == "-d") ||
                    (x.length > 2 && x[0] == '-' && x[1] != '-' && (x.endsWith("o") || (cmd == "wget" && x.endsWith("O"))))
                val outIdx = args.indexOfFirst { takesOutput(it) }
                val target = if (outIdx >= 0 && outIdx + 1 < args.size && (!args[outIdx + 1].startsWith("-") || args[outIdx + 1] == "-")) args[outIdx + 1] else null
                val stdoutOnly = args.any { it == "--spider" || WGET_STDOUT.matches(it) || it == "--output-document=-" }
                when {
                    target != null -> writesTo(target, ctx)
                    stdoutOnly -> {}
                    args.any { it == "-O" || it == "-J" || it == "--remote-name" || it == "--remote-name-all" || (cmd == "curl" && it.length > 2 && it[0] == '-' && it[1] != '-' && it.endsWith("O")) } || cmd != "curl" -> markWrite(ctx)
                }
                if (cmd == "curl") {
                    writesTo(flagValue(args, 'c', "cookie-jar"), ctx)
                    writesTo(flagValue(args, 'D', "dump-header"), ctx)
                    for (l in listOf("trace", "trace-ascii", "stderr", "libcurl", "etag-save")) writesTo(flagValue(args, null, l), ctx)
                    if (args.any { it == "-K" || it == "--config" }) ctx.anyNonReadOnly = true
                }
                netWrite(cmd, args, ctx)
            }
            "git" -> {
                val (sub, rest) = gitSub(args)
                val ra = parseArgs(rest)
                if (!gitOnlyReads(sub, rest)) markWrite(ctx)
                // git diff --output=FILE and git log --output=FILE write the file they are given.
                else flagValue(rest, null, "output")?.let { writesTo(it, ctx) }
                if (sub == "push" && rest.none { it == "--dry-run" || it == "-n" }) ctx.asks.add("uploads commits to a remote (git push)")
                if (sub == "clean" && ('f' in ra.short || "force" in ra.long)) ctx.mutated.add(ctx.env.cwd ?: ".")
            }
            "pkg", "apt", "apt-get", "dpkg" -> {
                val first = args.firstOrNull { !it.startsWith("-") || cmd == "dpkg" }
                val reads = when (cmd) {
                    "pkg" -> first in setOf("list-installed", "list-all", "search", "show", "files")
                    "dpkg" -> first in setOf("-l", "-L", "-s", "-S", "-p", "--list", "--listfiles", "--status", "--search", "--print-architecture", "--get-selections")
                    else -> first in setOf("list", "search", "show", "policy", "depends", "rdepends", "showpkg", "madison") || args.any { it == "-s" || it == "--simulate" || it == "--dry-run" }
                }
                if (!reads) markWrite(ctx)
                if (a.operands.firstOrNull() in setOf("uninstall", "remove", "purge", "autoremove", "autoclean", "-r", "--remove", "--purge")) ctx.asks.add("removes Termux packages")
            }
            "pip", "pip3", "npm", "pnpm", "yarn", "cargo", "gem", "go" -> {
                val first = args.firstOrNull { !it.startsWith("-") || it in setOf("--version", "-V", "-v") }.orEmpty()
                val family = pkgFamily(cmd)
                if (first !in (PKG_READ[family] ?: emptySet())) {
                    if (first in WRITE_VERBS) markWrite(ctx) else ctx.anyNonReadOnly = true
                }
                if (cmd.startsWith("pip") && a.operands.firstOrNull() == "uninstall") ctx.asks.add("removes Python packages")
            }
            "make", "cmake", "gradle", "gradlew", "mvn" -> ctx.anyNonReadOnly = true
            "reboot", "poweroff", "halt", "shutdown" -> { ctx.anyNonReadOnly = true; ctx.asks.add("restarts or powers off the phone") }
            "kill", "killall", "pkill" -> {
                ctx.anyNonReadOnly = true
                // Ending one named process (a PID, a job, a server started for the task) is routine. Ask only for broad
                // ones: every process (-1, 0, a process group), by user, or by a name that would hit the shell, Python or
                // Node as a whole, Termux, Aurora's bridge or Android itself.
                // In Android's shell a PID can belong to any app or to Android itself: there every kill asks.
                if (ctx.env.androidShell) ctx.asks.add("ends running processes")
                else if (cmd == "kill" && args.lastOrNull() == "$") {
                    // kill $(…): fine when the PID comes from a pid file or from pgrep -f for one script.
                    val why = "ends running processes"
                    val here = ctx.here()
                    ctx.afterSubst = { sub, subArgs ->
                        val fromFile = sub == "cat" && subArgs.size == 1 && subArgs[0].endsWith(".pid")
                        val fromPgrep = sub == "pgrep" && narrowKill("pkill", subArgs, parseArgs(subArgs))
                        if (!fromFile && !fromPgrep) { here?.let { ctx.evidence.putIfAbsent(why, it) }; ctx.asks.add(why) }
                    }
                } else if (!narrowKill(cmd, args, a)) ctx.asks.add("ends running processes")
            }
            "crontab", "at", "atd", "termux-job-scheduler", "termux-sms-send", "termux-telephony-call", "termux-camera-photo", "termux-microphone-record",
            "termux-sms-list", "termux-contact-list", "termux-call-log" -> {
                // crontab -l only lists the table; termux-job-scheduler --pending only lists jobs.
                val lists = (cmd == "crontab" && args == listOf("-l")) || (cmd == "termux-job-scheduler" && args.all { it == "-p" || it == "--pending" } && args.isNotEmpty())
                if (!lists) {
                    ctx.anyNonReadOnly = true
                    ctx.asks.add("uses phone features that send messages, record, or schedule work ($cmd)")
                }
            }
            "termux-notification" -> {
                // Its actions are shell commands Termux runs when the notification (or one of its buttons) is tapped.
                ctx.anyNonReadOnly = true
                val actionFlags = setOf("--action", "--button1-action", "--button2-action", "--button3-action", "--on-delete")
                args.forEachIndexed { k, x ->
                    val value = when {
                        x in actionFlags -> args.getOrNull(k + 1)
                        actionFlags.any { x.startsWith("$it=") } -> x.substringAfter('=')
                        else -> null
                    }
                    if (value != null) {
                        analyse(value, ctx, 2)
                        scanText(shellRuleText(value), ctx, SHELL_SCOPES, raw = unquoted(value), pathText = value)
                    }
                }
            }
            "ssh", "sftp", "ftp", "nc", "ncat", "netcat", "socat", "telnet", "rclone", "mosh" -> {
                ctx.anyNonReadOnly = true
                // A connection to this phone itself (a dev server's port, Termux's own sshd) sends nothing anywhere.
                if (!connectsLocally(cmd, args)) ctx.asks.add("opens a connection to another computer or cloud account ($cmd)")
            }
            "mount", "umount", "chroot", "iptables", "ip6tables", "setprop", "setenforce", "insmod", "modprobe", "svc", "wm", "cmd", "appops" -> {
                if (androidReadOnly(cmd, args)) return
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
                if (sub == "start" && sendsOrCalls(args)) ctx.asks.add("opens a screen that sends, calls or pays")
            }
            "input" -> { ctx.anyNonReadOnly = true; ctx.asks.add("taps or types on the phone screen (it can act in any app)") }
            "content" -> { ctx.anyNonReadOnly = true; if (a.operands.firstOrNull() in setOf("insert", "update", "delete", "call")) ctx.asks.add("changes data of another app (content ${a.operands.first()})") }
            "service" -> {
                // service list / service check NAME only look services up.
                if (args.firstOrNull() !in setOf("list", "check")) { ctx.anyNonReadOnly = true; ctx.asks.add("calls an Android system service directly") }
            }
            "sqlite3" -> {
                val sql = a.operands.drop(1)
                // -readonly opens the database so that nothing can be written to it; the rest rules out files the shell itself writes.
                val onlyReads = "-readonly" in args && a.operands.isNotEmpty() && sql.none { SQLITE_RISKY.containsMatchIn(it) || SQL_WRITE.containsMatchIn(it) }
                if (!onlyReads) ctx.anyNonReadOnly = true
                sql.forEach { if (SQL_WRITE.containsMatchIn(it)) ctx.asks.add("edits a database") }
            }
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

    /** Android shell commands that only read: window size and density, package queries, Wi-Fi status and the like. */
    private val CMD_READS = mapOf(
        "package" to setOf("list", "resolve-activity", "query-activities", "query-services", "query-receivers", "path", "dump", "has-feature",
            "get-install-location", "get-app-links", "get-max-users", "get-max-running-users", "list-permission-groups", "get-privapp-permissions"),
        "wifi" to setOf("status", "list-networks", "list-scan-results", "get-country-code", "list-suggestions", "get-softap-supported-features"),
        "overlay" to setOf("list", "dump", "lookup"),
        "role" to setOf("get-role-holders"),
        "user" to setOf("list", "get-max-users", "is-user-visible"),
        "jobscheduler" to setOf("get-job-state", "get-battery-seq", "get-battery-charging", "get-battery-not-low", "get-storage-seq", "get-storage-not-low"),
        "notification" to setOf("list", "get"),
        "display" to setOf("get-displays", "get-user-preferred-display-mode"),
        "battery" to setOf("get"),
        "activity" to setOf("get-config", "get-current-user", "stack", "get-standby-bucket", "list"),
        "statusbar" to emptySet(),
    )

    private fun androidReadOnly(cmd: String, args: List<String>): Boolean = when (cmd) {
        // wm size and wm density without a value only print; with one (or reset) they change the screen.
        "wm" -> args.isEmpty() || (args.first() in setOf("size", "density", "overscan") && args.drop(1).none { !it.startsWith("-") || it == "-d" } ) ||
            (args.first() in setOf("size", "density") && args.size == 3 && args[1] == "-d")
        "cmd" -> args.size >= 2 && CMD_READS[args[0]]?.contains(args[1]) == true
        "mount" -> args.isEmpty() || args == listOf("-l")
        else -> false
    }

    /** ssh, nc and the like reaching only this phone (localhost, 127.0.0.1, a .local name), never another computer. */
    private fun connectsLocally(cmd: String, args: List<String>): Boolean {
        if (cmd in setOf("rclone", "socat")) return false
        val withValue = setOf("-p", "-i", "-l", "-o", "-F", "-L", "-R", "-D", "-J", "-c", "-m", "-b", "-E", "-W", "-w", "-s", "-q", "-x", "-X", "-P", "-g", "-e")
        val operands = ArrayList<String>()
        var i = 0
        while (i < args.size) {
            val x = args[i]
            when {
                x in withValue -> i += 2
                x.startsWith("-") -> i++
                else -> { operands += x; i++ }
            }
        }
        val hosts = when (cmd) {
            // Only the first operand is the host; the rest is the command to run there.
            "ssh", "sftp", "mosh", "ftp", "telnet" -> listOfNotNull(operands.firstOrNull())
            else -> operands.filter { !it.all { c -> c.isDigit() } }
        }
        return hosts.isNotEmpty() && hosts.all { isLocalHost(hostOf(it.substringAfter('@'))) }
    }

    private val SIGNAL = Regex("^-(\\d{1,2}|[A-Z]{2,8}|SIG[A-Z]{2,8})$")
    private val PID_WORD = Regex("""^(\d{2,7}|%\d{0,3}|%%|%\+|%-|\$!|\$\{?[A-Za-z_][A-Za-z0-9_]*\}?|\$\(\s*cat\s+[^)\s]+\s*\)|`\s*cat\s+[^`\s]+\s*`)$""")
    private val BROAD_NAMES = setOf(
        "python", "python3", "python2", "node", "bash", "sh", "zsh", "dash", "java", "dalvikvm", "app_process", "termux", "com.termux",
        "aurora", "com.aurora.agent", "bridge", "bridge.py", "system_server", "zygote", "zygote64", "surfaceflinger", "adbd", "shizuku",
        "sshd", "init", "logd", "servicemanager", "su", "magisk", "magiskd", ".", ".*", "",
    )

    private fun narrowKill(cmd: String, args: List<String>, a: Args): Boolean {
        if (cmd == "kill") {
            var i = 0
            val targets = ArrayList<String>()
            while (i < args.size) {
                val x = args[i]
                when {
                    x == "-s" || x == "-n" -> i += 2
                    x == "-l" || x == "-L" -> return true // only lists signal names
                    SIGNAL.matches(x) -> i++
                    else -> { targets += x; i++ }
                }
            }
            return targets.isNotEmpty() && targets.all { PID_WORD.matches(it) && it != "1" }
        }
        // pkill / killall: one specific pattern, no user or group selection, not a name that covers too much.
        if (args.any { it == "-u" || it == "-U" || it == "-g" || it == "-G" || it.startsWith("--user") || it == "-P" || it == "-s" }) return false
        val names = a.operands.filter { !it.startsWith("-") }
        if (names.size != 1) return false
        val n = names.first().lowercase().trim('"', '\'')
        if (n in BROAD_NAMES || n.length < 4) return false
        val words = n.split(' ', '/', '.', '-', '_').filter { it.isNotBlank() }
        if (words.any { it in setOf("termux", "aurora", "bridge", "shizuku", "system_server", "zygote", "magisk") }) return false
        // Only processes started from a script or program file of the task ("python server.py", "node dist/app.js",
        // "./game-server"): a bare program or app name ("chrome", "com.android.chrome") may be another app's.
        if (PACKAGE_LIKE.matches(n)) return false
        return FILE_LIKE.containsMatchIn(n)
    }

    private val PACKAGE_LIKE = Regex("^[a-z][a-z0-9_]*(\\.[a-z0-9_]+){2,}(:[\\w.]+)?$")
    private val FILE_LIKE = Regex("\\.(py|js|mjs|cjs|ts|sh|jar|rb|pl|php|lua|bin|out|elf|apk)\\b|(^|\\s)\\.{0,2}/[\\w.-]")

    private fun netWrite(cmd: String, args: List<String>, ctx: Ctx) {
        fun has(vararg f: String) = args.any { a -> f.any { a == it || a.startsWith("$it=") } }
        val method = args.indexOfFirst { it == "-X" || it == "--request" }.let { if (it >= 0 && it + 1 < args.size) args[it + 1].uppercase() else "" }
        val uploads = has("-d", "--data", "--data-raw", "--data-binary", "--data-urlencode", "-F", "--form", "-T", "--upload-file", "--post-data", "--post-file", "--body-data", "--body-file", "--json") ||
            method in setOf("POST", "PUT", "PATCH", "DELETE")
        // A request to this phone (a dev server, a game's local API) or the home network sends nothing out of it.
        val targets = args.filter { it.contains("://") || HOST_PORT.matches(it) }
        if (uploads && targets.isNotEmpty() && targets.all { isLocalHost(hostOf(it)) }) return
        if (uploads) ctx.asks.add("sends data to a website ($cmd with a request body)")
    }

    private val HOST_PORT = Regex("""^[A-Za-z0-9.\-]+:\d{1,5}(/.*)?$|^\[[0-9a-fA-F:]+\](:\d{1,5})?(/.*)?$""")
    private val URL_HOST = Regex("""\b(?:https?|wss?|ftp)://(?:[^@/\s'"]+@)?(\[[0-9a-fA-F:]+\]|[A-Za-z0-9.\-]+)""")
    private val TUPLE_HOST = Regex("""\(\s*['"]([A-Za-z0-9.\-:]*)['"]\s*,\s*\d{1,5}\s*\)|\bhost\s*=\s*['"]([A-Za-z0-9.\-:]+)['"]""")

    /** The host of a URL or host:port word. */
    private fun hostOf(word: String): String {
        val rest = word.substringAfter("://", word).substringAfter('@')
        if (rest.startsWith("[")) return rest.substringBefore(']') + "]"
        return rest.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
    }

    /** This phone, or an address that only exists on the local network. */
    internal fun isLocalHost(host: String): Boolean {
        val h = host.lowercase().removeSuffix(".")
        if (h == "localhost" || h.endsWith(".localhost") || h == "0.0.0.0" || h == "[::1]" || h == "::1" || h.endsWith(".local")) return true
        val parts = h.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || h.count { it == '.' } != 3) return false
        return parts[0] == 127 || parts[0] == 10 || (parts[0] == 192 && parts[1] == 168) || (parts[0] == 172 && parts[1] in 16..31) ||
            (parts[0] == 169 && parts[1] == 254)
    }

    /** Every address the code names (URLs, ("host", port), host="…") is local, and it names at least one. */
    private fun onlyLocalTargets(text: String): Boolean {
        val hosts = URL_HOST.findAll(text).map { it.groupValues[1] }.toMutableList()
        // ("", 8000) is every interface of this phone: a server, not a destination.
        TUPLE_HOST.findAll(text).forEach { m -> m.groups[1]?.let { g -> if (g.value.isNotEmpty()) hosts += g.value } ?: run { hosts += m.groupValues[2] } }
        return hosts.isNotEmpty() && hosts.all { isLocalHost(it) }
    }

    private fun looksLikePath(s: String): Boolean {
        if (s.isEmpty() || s.startsWith("-") || s.contains("://") || s.contains('=') && !s.startsWith("/") && !s.startsWith("~")) return false
        if (s.startsWith("/") || s.startsWith("~") || s.startsWith("./") || s.startsWith("../") || s.startsWith("\$HOME") || s.startsWith("\${HOME")) return true
        return PATH_LIKE_FILE.matches(s) || (s.contains('/') && PATH_LIKE_SLASH.matches(s))
    }

    // ------------------------------------------------------------------ text patterns (whole command, scripts, inline code)

    /**
     * [hints] are literal words of which at least one must appear in any text the pattern can match. Checking them
     * first (a plain substring search) lets almost every text skip the regex: a 15 KB script ran 23 patterns over
     * its whole text, several times per command, on the UI thread, and that was most of the time Aurora spent
     * reading a command. A hint list must never be stricter than the pattern: the rule tests compare both.
     */
    /** Where a text rule applies: to shell command text, to program code, or to both. */
    private enum class Scope { SHELL, CODE, BOTH }

    /**
     * [exempt] gets the line a match is on and the whole text; true means this match is harmless (a server socket that only
     * listens, a folder below the current one). A rule fires on its first match that isn't exempt.
     */
    private class Rule(
        val re: Regex, val why: String, val hints: List<String>, val localOk: Boolean = false,
        val scope: Scope = Scope.BOTH, val exempt: ((String, String) -> Boolean)? = null,
        /** Matched against the command's own unquoted text (its punctuation intact), not the per-command view. */
        val raw: Boolean = false,
    ) {
        fun hit(text: String): MatchResult? {
            if (hints.none { text.contains(it) }) return null
            for (m in re.findAll(text)) {
                val ex = exempt ?: return m
                val start = text.lastIndexOf('\n', m.range.first - 1) + 1
                val end = text.indexOf('\n', m.range.first).let { if (it < 0) text.length else it }
                if (!ex(text.substring(start, end), text)) return m
            }
            return null
        }
        fun matches(text: String): Boolean = hit(text) != null
    }
    private fun r(pattern: String, why: String, vararg hints: String) = Rule(Regex(pattern), why, hints.toList())
    /** A rule about shell commands: it reads command text, never prose in a program's strings. */
    private fun rs(pattern: String, why: String, vararg hints: String) = Rule(Regex(pattern), why, hints.toList(), scope = Scope.SHELL)
    /** A rule about program code (Python, JavaScript…): its calls, not shell words. */
    private fun rc(pattern: String, why: String, vararg hints: String, exempt: ((String, String) -> Boolean)? = null) =
        Rule(Regex(pattern), why, hints.toList(), scope = Scope.CODE, exempt = exempt)
    /** A network rule that doesn't apply when every address the code names is this phone or the local network. */
    private fun rLocal(pattern: String, why: String, vararg hints: String, exempt: ((String, String) -> Boolean)? = null) =
        Rule(Regex(pattern), why, hints.toList(), localOk = true, scope = Scope.CODE, exempt = exempt)

    private val BLOCK_RULES = listOf(
        rs("--no-preserve-root", "removes everything from the root of the file system", "--no-preserve-root"),
        rs("""\b(mkfs(\.\w+)?|mke2fs|wipefs|blkdiscard|sgdisk|sfdisk|fastboot|flash_image)\b""", "formats or rewrites storage partitions", "mkfs", "mke2fs", "wipefs", "blkdiscard", "sgdisk", "sfdisk", "fastboot", "flash_image"),
        rs("""\bdd\b[^\n;|&]*\bof=/dev/(block|mmcblk|sd[a-z]|nvme|mapper|disk)""", "writes raw bytes onto a storage device", "of=/dev/"),
        rs(""">\s*/dev/(block|mmcblk|sd[a-z]|nvme|mapper)""", "writes raw bytes onto a storage device", "/dev/"),
        rs("""\breboot\s+(-p\s+)?(bootloader|recovery|fastboot|sideload|download|edl|userspace)""", "reboots into recovery or the bootloader", "reboot"),
        // Shell only: a program reaches these through a command it runs, which is read as shell too. "wipe data" is the old
        // toolbox command, not the words in a folder name (wipe-data/) or a message.
        rs("""FACTORY_RESET|MASTER_CLEAR|masterclear|(^|[;&|(\n]\s*)wipe\s+(data|all)\b|\brecovery\b[^\n]*--wipe|--wipe_data|\bcmd\s+recovery\b""", "factory-resets the phone", "FACTORY_RESET", "MASTER_CLEAR", "masterclear", "wipe", "recovery"),
        rs("""\b(pm|cmd\s+package)\s+(uninstall|clear|disable|disable-user|disable-until-used|suspend|hide|revoke)\b[^\n;|&]*\b(com\.aurora\.agent|com\.termux(\.\w+)?|moe\.shizuku\.privileged\.api)\b""", "removes or disables Aurora, Termux or Shizuku", "com.aurora.agent", "com.termux", "moe.shizuku.privileged.api"),
        rs("""\bam\s+(force-stop|kill|kill-all)\b[^\n;|&]*\b(com\.aurora\.agent|moe\.shizuku\.privileged\.api)\b""", "stops Aurora or Shizuku", "com.aurora.agent", "moe.shizuku.privileged.api"),
        rs("""\b(com\.aurora\.agent|moe\.shizuku\.privileged\.api)\b[^\n;|&]*\b(uninstall|disable|suspend)""", "removes or disables Aurora or Shizuku", "com.aurora.agent", "moe.shizuku.privileged.api"),
        r("""/data/(data|user/\d+|user_de/\d+)/com\.aurora\.agent""", "touches Aurora's private data (API keys, undo backups)", "com.aurora.agent"),
        Rule(Regex(""":\(\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:"""), "is a fork bomb", listOf(":()"), scope = Scope.SHELL, raw = true),
        rs("""\bsettings\s+put\s+global\s+(adb_enabled|adb_wifi_enabled)\s+0""", "turns off ADB, which Shizuku depends on", "adb_"),
        rs("""\bsvc\s+power\s+shutdown""", "powers off the phone", "svc"),
        rs("""\bsetenforce\s+0|\bresetprop\b|\bmagisk\s+--remove|\bmagisk\s+--uninstall""", "disables SELinux or removes root", "setenforce", "resetprop", "magisk"),
    )

    private val ASK_RULES = listOf(
        rs("""\b(curl|wget)\b[^\n|;]*\|\s*(sudo\s+)?(ba|z|da|k)?sh\b""", "runs a downloaded script without reading it", "curl", "wget"),
        // Calls that send something. A plain download (urlopen(url), requests.get) only reads, like curl without a body.
        rLocal(
            """\b(requests\.(post|put|patch|delete)|httpx\.(post|put|patch|delete)|urllib\.request\.Request\s*\([^\n]*\b(data|method)\s*=|urlopen\s*\([^\n]*\bdata\s*=|http\.client|smtplib|ftplib|paramiko|socket\.socket|aiohttp\.ClientSession|fetch\s*\([^)]*method\s*:\s*['"](POST|PUT|PATCH|DELETE)|XMLHttpRequest)""",
            "contains code that sends data to the network",
            "requests.", "urllib.request", "urlopen", "httpx.", "http.client", "smtplib", "ftplib", "paramiko", "socket.socket", "aiohttp.ClientSession", "fetch", "XMLHttpRequest",
            exempt = ::harmlessNetwork,
        ),
        // Only code that uses these services (an import or a client), not the word in a comment, a string or a file name.
        rc("""\b(import\s+(boto3|tweepy|slack_sdk|dropbox|telegram|discord)\b|from\s+(google\.cloud|azure\.storage|telegram|discord|slack_sdk|boto3|dropbox)\b|boto3\.(client|resource|Session)\b|dropbox\.Dropbox\b|telegram\.Bot\b|discord\.(Client|Bot)\b|slack_sdk\.\w|tweepy\.\w|require\(\s*['"](discord\.js|telegraf|node-telegram-bot-api|@slack/web-api|aws-sdk|@aws-sdk/[\w-]+|dropbox)['"]\s*\))""", "contains code for an online account or cloud service", "boto3", "google.cloud", "azure.storage", "dropbox", "telegram", "telegraf", "discord", "slack", "tweepy", "aws-sdk"),
        rs("""\btermux-sms-send\b|\btermux-telephony-call\b|android\.intent\.action\.(SENDTO|CALL|DIAL)\b""", "sends a message or places a call", "termux-sms-send", "termux-telephony-call", "android.intent.action."),
        rc("""\b(shutil\.rmtree|os\.removedirs|rimraf|fs\.rmSync|fs\.rmdirSync|FileUtils\.rm_rf|rm_rf)\b[^\n]*(Path\.home\(\)|expanduser|os\.environ\[['"]HOME|getenv\(['"]HOME|\bHOME\b|process\.env\.HOME|getcwd|os\.getcwd|Path\.cwd)""", "deletes a folder tree that may be the home or current folder", "rmtree", "removedirs", "rimraf", "rmSync", "rmdirSync", "rm_rf", exempt = ::belowBase),
        // git remote add only writes local configuration; a push (not a dry run) is what changes the remote.
        rs("""\b(git\s+push\b(?![^\n;|&]*\s(--dry-run|-n)\b)|gh\s+(pr|issue|release|repo|gist)\s+(create|delete|merge|close|edit)\b|gh\s+api\s+-X\s*(POST|PUT|PATCH|DELETE)\b)""", "changes something online (GitHub or a git remote)", "git", "gh"),
        rs("""\b(aws\s+s3\s+(cp|mv|rm|sync)|gsutil\s+(cp|mv|rm|rsync)|az\s+storage\s+blob\s+(upload|delete)|gcloud\s+\S+\s+delete|rclone\s+(copy|sync|move|delete|purge))\b""", "uploads or deletes files in a cloud account", "aws", "gsutil", "az", "gcloud", "rclone"),
        rs("""(\b(npm|yarn|pnpm)\s+publish\b|\bpip\s+upload\b|\btwine\s+upload\b|\bcargo\s+publish\b)(?![^\n;|&]*\s--dry-run\b)""", "publishes a package online", "publish", "upload"),
    )

    /**
     * A network call that sends nothing out: a socket that only listens (bind/listen, never connect or sendto), an
     * http.client connection used only for GET or HEAD, an aiohttp session that only gets.
     */
    private fun harmlessNetwork(line: String, text: String): Boolean {
        if (line.contains("socket.socket")) {
            return Regex("""\.(connect|connect_ex|sendto|sendall|send)\s*\(|create_connection""").find(text) == null && text.contains(".bind(")
        }
        if (line.contains("http.client")) {
            val methods = Regex("""\.request\s*\(\s*['"](\w+)['"]""").findAll(text).map { it.groupValues[1].uppercase() }.toList()
            return methods.isNotEmpty() && methods.all { it == "GET" || it == "HEAD" } && !Regex("""\.(putrequest|send)\s*\(""").containsMatchIn(text)
        }
        if (line.contains("aiohttp.ClientSession")) {
            return !Regex("""\.(post|put|patch|delete)\s*\(|\b(data|json)\s*=""").containsMatchIn(text)
        }
        return false
    }

    /**
     * A tree deletion below the home or current folder rather than of it: os.path.join(os.getcwd(), "build"),
     * Path.cwd() / "dist", os.path.expanduser("~/.cache/x"), process.env.HOME + "/tmp/x".
     */
    private fun belowBase(line: String, @Suppress("UNUSED_PARAMETER") text: String): Boolean {
        val tail = line.substringAfter("rmtree").substringAfter("rm_rf").substringAfter("rimraf").substringAfter("rmSync")
            .substringAfter("rmdirSync").substringAfter("removedirs")
        if (Regex("""expanduser\(\s*[rfbu]?['"]~/[^'"]+['"]""").containsMatchIn(tail)) return true
        if (Regex("""join\s*\(.*,\s*[rfbu]?['"][^'"/.][^'"]*['"]""").containsMatchIn(tail)) return true
        if (Regex("""\)\s*/\s*[rfbu]?['"][^'"/.][^'"]*['"]""").containsMatchIn(tail)) return true
        if (Regex("""(HOME|getcwd\(\)|cwd\(\))[^,;]*\+\s*['"]/[^'"]+['"]""").containsMatchIn(tail)) return true
        return false
    }

    private val MUTATE_WORDS = Regex("""\b(rm|rmdir|mv|shred|truncate|unlink|chmod|chown|tee|dd|install)\b|>>?""")
    private val MUTATING_CALLS = Regex("\\b(open|write|remove|rename|unlink|rmtree|copy|move|mkdir|makedirs|writeFile|appendFile|save|dump|to_csv|to_json)\\w*\\s*\\(")
    private val OWN_APP_PATH = Regex("com\\.aurora\\.agent")
    private val ENV_ASSIGN = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*")
    private val REMOTE_OPERAND = Regex("^[\\w.@-]+:[^/]")
    private val SENSITIVE_ACTION = Regex("""\.(SENDTO|SEND|SEND_MULTIPLE|CALL|CALL_PRIVILEGED|CALL_EMERGENCY|DIAL|DELETE|UNINSTALL_PACKAGE)$""")
    private val SENSITIVE_SCHEME = setOf("tel", "sms", "smsto", "mms", "mmsto", "mailto")

    /**
     * am start of a screen that sends, calls, pays or deletes: judged by the intent's action (-a) and the scheme of its data
     * (-d tel:, sms:, mailto:), not by any word containing "pay" or "send" (a URL such as https://…/payments only opens a page).
     */
    private fun sendsOrCalls(args: List<String>): Boolean {
        fun after(flag: String) = args.indices.filter { args[it] == flag }.mapNotNull { args.getOrNull(it + 1) }
        if (after("-a").any { SENSITIVE_ACTION.containsMatchIn(it) }) return true
        if (after("-d").any { it.substringBefore(':').lowercase() in SENSITIVE_SCHEME }) return true
        // A component of a payment or banking screen, named outright.
        return after("-n").any { Regex("(?i)(pay|wallet|bank)").containsMatchIn(it) }
    }
    private val SQL_WRITE = Regex("\\b(DELETE|DROP|UPDATE|INSERT|ALTER)\\b", RegexOption.IGNORE_CASE)
    private val PATH_LIKE_FILE = Regex("^[\\w@+-][\\w@+. -]*(/[\\w@+. -]+)*\\.[A-Za-z0-9]{1,8}$")
    private val PATH_LIKE_SLASH = Regex("^[\\w@+. /-]+$")
    private val OWN_DATA_DIR = Regex("^/data/(data|user/\\d+|user_de/\\d+)/com\\.aurora\\.agent(/|$)")
    private val VAR_PATH = Regex("^\\$(\\{)?(HOME|PREFIX|TMPDIR|PWD)(\\})?(/.*)?$")
    private val SD_CARD_ROOT = Regex("^/storage/[^/]+$")
    private val SD_CARD_PATH = Regex("^/storage/[^/]+/.+")

    /**
     * Applies the text rules of [scopes] to [text]: shell command text gets the shell rules, program code the code rules
     * ([Scope.BOTH] rules apply to either). [baseLine] is the script line [text] starts on, for the evidence.
     */
    private fun scanText(text: String, ctx: Ctx, scopes: Set<Scope> = ALL_SCOPES, baseLine: Int? = null, raw: String? = null, pathText: String? = null) {
        BLOCK_RULES.forEach { rule ->
            if (rule.scope !in scopes) return@forEach
            val t = if (rule.raw) raw ?: text else text
            rule.hit(t)?.let { m -> ctx.evidence.putIfAbsent(rule.why, where(t, m, baseLine)); ctx.blocks.add(rule.why) }
        }
        ASK_RULES.forEach { rule ->
            if (rule.scope !in scopes) return@forEach
            val t = if (rule.raw) raw ?: text else text
            val m = rule.hit(t) ?: return@forEach
            if (!(rule.localOk && onlyLocalTargets(t))) { ctx.evidence.putIfAbsent(rule.why, where(t, m, baseLine)); ctx.asks.add(rule.why) }
        }
        // Paths named anywhere in the text, including inside quotes and code (for shell, the command as written, so a quoted
        // path with spaces stays one path). Computed only if a path is found.
        val paths = pathText ?: text
        val mutatingText by lazy(LazyThreadSafetyMode.NONE) { ctx.opaque || MUTATE_WORDS.containsMatchIn(paths) || MUTATING_CALLS.containsMatchIn(paths) }
        fun addPath(raw: String) {
            val p = norm(raw, ctx.env, ctx.cwd) ?: return
            ctx.mentioned.add(p)
            if (isOwnState(p, ctx.env) && mutatingText) { ctx.evidence.putIfAbsent(ownStateWhy(p, ctx.env), excerpt(raw)); ctx.blocks.add(ownStateWhy(p, ctx.env)) }
            if (isOwnState(p, ctx.env) && OWN_APP_PATH.containsMatchIn(p)) {
                ctx.evidence.putIfAbsent("touches Aurora's private data (API keys, undo backups)", excerpt(raw))
                ctx.blocks.add("touches Aurora's private data (API keys, undo backups)")
            }
        }
        // Preserve quoted paths, including spaces and parentheses. Do not rescan a fragment such as
        // /storage/emulated/0/EMHQ inside the real path /storage/emulated/0/EMHQ (1).
        val masked = StringBuilder(paths)
        for (m in QUOTED_PATH_RE.findAll(paths)) {
            addPath(m.groupValues[2])
            for (i in m.range) masked.setCharAt(i, ' ')
        }
        for (m in PATH_RE.findAll(masked)) addPath(m.value.trimEnd('.', ',', ':', ')', ']'))
    }

    private val QUOTED_PATH_RE = Regex("""(["'])((?:/|~/|\$(?:HOME|PREFIX|TMPDIR)|\$\{(?:HOME|PREFIX|TMPDIR)\})[^\r\n]*?)\1""")

    private val PATH_RE = Regex(
        "(?<![\\w./" + DS + "~-])((?:~|" + DS + "(?:HOME|PREFIX|TMPDIR)|" + DS + "\\{(?:HOME|PREFIX|TMPDIR)\\})(?:/[^\\s'\"`;|&<>(){}\\\\,]*)?|/[A-Za-z0-9_.@+-][^\\s'\"`;|&<>(){}\\\\,]*)",
    )

    /**
     * Where [m] matched in [text]: the matched words, with the line number and the line when the text has several lines or
     * starts on a known script line ([baseLine]).
     */
    private fun where(text: String, m: MatchResult, baseLine: Int? = null): String {
        if (!text.contains('\n') && baseLine == null) return excerpt(m.value.ifBlank { text })
        val lineNo = text.substring(0, m.range.first).count { it == '\n' } + (baseLine ?: 1)
        val start = text.lastIndexOf('\n', m.range.first - 1) + 1
        val end = text.indexOf('\n', m.range.first).let { if (it < 0) text.length else it }
        return excerpt("line $lineNo: " + text.substring(start, end).trim())
    }

    private val ALL_SCOPES = setOf(Scope.SHELL, Scope.CODE, Scope.BOTH)
    private val SHELL_SCOPES = setOf(Scope.SHELL, Scope.BOTH)
    private val CODE_SCOPES = setOf(Scope.CODE, Scope.BOTH)

    private val SPACES = Regex("\\s+")

    /** One line, at most 160 characters, for a notice. */
    private fun excerpt(s: String): String {
        val one = s.replace("\r", "").replace('\n', ' ').replace(SPACES, " ").trim()
        return if (one.length <= 160) one else one.take(157) + "…"
    }

    private fun isOwnState(p: String, env: GuardEnv): Boolean =
        p == env.checkpointDir || p.startsWith(env.checkpointDir + "/") || OWN_DATA_DIR.containsMatchIn(p)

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
        val m = VAR_PATH.find(s) ?: return s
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
        if (SD_CARD_ROOT.matches(p)) return true // an SD card's root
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
        if (SD_CARD_PATH.matches(p) && !p.startsWith("/storage/emulated")) return Zone.OK
        if (p == "/tmp" || p.startsWith("/tmp/") || p.startsWith("/data/local/tmp/") || p.startsWith(env.prefix + "/tmp/")) return Zone.OK
        return Zone.OUTSIDE
    }

    private fun finish(ctx: Ctx, extra: List<String>): Assessment {
        // A "$" with no command after it: treat as unknown.
        ctx.afterSubst?.let { f -> ctx.afterSubst = null; f("", emptyList()) }
        val env = ctx.env
        val blocks = LinkedHashSet(ctx.blocks)
        val asks = LinkedHashSet(ctx.asks)
        val uncovered = LinkedHashSet<String>()

        // Destructive operations on Aurora's own safety net or private data are never allowed.
        for (p in ctx.mutated) if (isOwnState(p, env)) blocks.add(ownStateWhy(p, env))

        val candidates = LinkedHashSet<String>()
        val explicit = LinkedHashSet<String>()
        val mutating = ctx.anyNonReadOnly || ctx.mutated.isNotEmpty() || ctx.opaque
        for (p in ctx.mutated) {
            when (zoneOf(p, env)) {
                Zone.OK -> { candidates.add(p); explicit.add(p) }
                Zone.BROAD -> uncovered.add(show(p, env))
                Zone.OUTSIDE -> if (!p.startsWith("/dev/") && !p.startsWith("/proc/")) uncovered.add(p)
            }
        }
        // A precise file edit must not copy a 47,000-file working tree. Unknown programs still save the tree.
        val needsTree = ctx.opaque || ctx.needsWorkingTree || (mutating && ctx.mutated.isEmpty())
        (listOfNotNull(env.cwd) + ctx.workDirs).forEach { c -> if (mutating && needsTree && zoneOf(c, env) == Zone.OK) candidates.add(c) }
        if (mutating && needsTree) for (p in ctx.mentioned) if (zoneOf(p, env) == Zone.OK) candidates.add(p)
        for (x in extra) norm(x, env)?.let { p ->
            when (zoneOf(p, env)) {
                Zone.OK -> { candidates.add(p); explicit.add(p) }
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
            scriptRunners = ctx.scriptRunners.toMap(),
            explicitRoots = collapse(explicit.filter { !isOwnState(it, env) }).take(MAX_ROOTS),
            writer = ctx.writes,
            evidence = keep.map { ctx.evidence[shown[it]].orEmpty() },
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
