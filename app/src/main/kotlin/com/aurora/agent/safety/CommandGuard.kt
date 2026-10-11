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
        scanText(command, ctx)
        return finish(ctx, extraPaths)
    }

    /** The text of a script the command runs: path and pattern checks, as if every line were a command. */
    fun assessScript(text: String, env: GuardEnv): Assessment {
        val ctx = Ctx(env)
        ctx.opaque = true
        scanText(text, ctx)
        text.lineSequence().take(4000).forEachIndexed { i, line ->
            ctx.line = i + 1
            analyse(line, ctx, 1)
        }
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
        var opaque = false
        var anyNonReadOnly = false
        /** Something in the command is seen to change files (see [Assessment.writer]). Always implies [anyNonReadOnly]. */
        var writes = false
        var needsWorkingTree = false
        /** How many commands deep this is inside a find -exec that is being read to see what it does. */
        var execDepth = 0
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
        val heredocs = ArrayList<String>()
        val segments = split(command, heredocs)
        heredocs.forEach { body ->
            scanText(body, ctx)
            if (depth < 3) body.lineSequence().take(2000).forEach { analyse(it, ctx, depth + 1) }
            ctx.opaque = true
        }
        for (seg in segments) segment(seg, ctx, depth)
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
                    if (file != null) { ctx.opaque = true; addScript(file, ctx) }
                    else if (piped) ctx.asks.add("runs code piped into a shell")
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
                    scanText(args[inline + 1], ctx)
                } else {
                    val file = args.firstOrNull { !it.startsWith("-") }
                    if (file != null) addScript(file, ctx)
                    else if (piped) ctx.asks.add("runs code piped into an interpreter")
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
                if (sub == "push") ctx.asks.add("uploads commits to a remote (git push)")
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
                if (sub == "start" && args.any { SENSITIVE_START.containsMatchIn(it) }) ctx.asks.add("opens a screen that sends, calls or pays")
            }
            "input" -> { ctx.anyNonReadOnly = true; ctx.asks.add("taps or types on the phone screen (it can act in any app)") }
            "content" -> { ctx.anyNonReadOnly = true; if (a.operands.firstOrNull() in setOf("insert", "update", "delete", "call")) ctx.asks.add("changes data of another app (content ${a.operands.first()})") }
            "service" -> { ctx.anyNonReadOnly = true; ctx.asks.add("calls an Android system service directly") }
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
    private val TUPLE_HOST = Regex("""\(\s*['"]([A-Za-z0-9.\-:]+)['"]\s*,\s*\d{1,5}\s*\)|\bhost\s*=\s*['"]([A-Za-z0-9.\-:]+)['"]""")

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
        TUPLE_HOST.findAll(text).forEach { m -> hosts += m.groupValues[1].ifEmpty { m.groupValues[2] } }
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
    private class Rule(val re: Regex, val why: String, val hints: List<String>, val localOk: Boolean = false) {
        fun matches(text: String): Boolean = hints.any { text.contains(it) } && re.containsMatchIn(text)
    }
    private fun r(pattern: String, why: String, vararg hints: String) = Rule(Regex(pattern), why, hints.toList())
    /** A network rule that doesn't apply when every address the code names is this phone or the local network. */
    private fun rLocal(pattern: String, why: String, vararg hints: String) = Rule(Regex(pattern), why, hints.toList(), localOk = true)

    private val BLOCK_RULES = listOf(
        r("--no-preserve-root", "removes everything from the root of the file system", "--no-preserve-root"),
        r("""\b(mkfs(\.\w+)?|mke2fs|wipefs|blkdiscard|sgdisk|sfdisk|fastboot|flash_image)\b""", "formats or rewrites storage partitions", "mkfs", "mke2fs", "wipefs", "blkdiscard", "sgdisk", "sfdisk", "fastboot", "flash_image"),
        r("""\bdd\b[^\n;|&]*\bof=/dev/(block|mmcblk|sd[a-z]|nvme|mapper|disk)""", "writes raw bytes onto a storage device", "of=/dev/"),
        r(""">\s*/dev/(block|mmcblk|sd[a-z]|nvme|mapper)""", "writes raw bytes onto a storage device", "/dev/"),
        r("""\breboot\s+(-p\s+)?(bootloader|recovery|fastboot|sideload|download|edl|userspace)""", "reboots into recovery or the bootloader", "reboot"),
        r("""FACTORY_RESET|MASTER_CLEAR|masterclear|\bwipe[-_ ]?data\b|\brecovery\b[^\n]*--wipe|--wipe_data|\bcmd\s+recovery\b""", "factory-resets the phone", "FACTORY_RESET", "MASTER_CLEAR", "masterclear", "wipe", "recovery"),
        r("""\b(pm|cmd\s+package)\s+(uninstall|clear|disable|disable-user|disable-until-used|suspend|hide|revoke)\b[^\n;|&]*\b(com\.aurora\.agent|com\.termux(\.\w+)?|moe\.shizuku\.privileged\.api)\b""", "removes or disables Aurora, Termux or Shizuku", "com.aurora.agent", "com.termux", "moe.shizuku.privileged.api"),
        r("""\bam\s+(force-stop|kill|kill-all)\b[^\n;|&]*\b(com\.aurora\.agent|moe\.shizuku\.privileged\.api)\b""", "stops Aurora or Shizuku", "com.aurora.agent", "moe.shizuku.privileged.api"),
        r("""\b(com\.aurora\.agent|moe\.shizuku\.privileged\.api)\b[^\n;|&]*\b(uninstall|disable|suspend)""", "removes or disables Aurora or Shizuku", "com.aurora.agent", "moe.shizuku.privileged.api"),
        r("""/data/(data|user/\d+|user_de/\d+)/com\.aurora\.agent""", "touches Aurora's private data (API keys, undo backups)", "com.aurora.agent"),
        r(""":\(\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:""", "is a fork bomb", ":()"),
        r("""\bsettings\s+put\s+global\s+(adb_enabled|adb_wifi_enabled)\s+0""", "turns off ADB, which Shizuku depends on", "adb_"),
        r("""\bsvc\s+power\s+shutdown""", "powers off the phone", "svc"),
        r("""\bsetenforce\s+0|\bresetprop\b|\bmagisk\s+--remove|\bmagisk\s+--uninstall""", "disables SELinux or removes root", "setenforce", "resetprop", "magisk"),
    )

    private val ASK_RULES = listOf(
        r("""\b(curl|wget)\b[^\n|;]*\|\s*(sudo\s+)?(ba|z|da|k)?sh\b""", "runs a downloaded script without reading it", "curl", "wget"),
        rLocal("""\b(requests\.(post|put|patch|delete)|urllib\.request\.(urlopen|Request)|httpx\.(post|put|patch|delete)|http\.client|smtplib|ftplib|paramiko|socket\.socket|aiohttp\.ClientSession|fetch\s*\([^)]*method\s*:\s*['"](POST|PUT|PATCH|DELETE)|XMLHttpRequest)""", "contains code that sends data to the network", "requests.", "urllib.request", "httpx.", "http.client", "smtplib", "ftplib", "paramiko", "socket.socket", "aiohttp.ClientSession", "fetch", "XMLHttpRequest"),
        // Only code that uses these services (an import or a client), not the word in a comment, a string or a file name.
        r("""\b(import\s+(boto3|tweepy|slack_sdk|dropbox|telegram|discord)\b|from\s+(google\.cloud|azure\.storage|telegram|discord|slack_sdk|boto3|dropbox)\b|boto3\.(client|resource|Session)\b|dropbox\.Dropbox\b|telegram\.Bot\b|discord\.(Client|Bot)\b|slack_sdk\.\w|tweepy\.\w|require\(\s*['"](discord\.js|telegraf|node-telegram-bot-api|@slack/web-api|aws-sdk|@aws-sdk/[\w-]+|dropbox)['"]\s*\))""", "contains code for an online account or cloud service", "boto3", "google.cloud", "azure.storage", "dropbox", "telegram", "telegraf", "discord", "slack", "tweepy", "aws-sdk"),
        r("""\bsendTextMessage\b|\btermux-sms-send\b|\btermux-telephony-call\b|android\.intent\.action\.(SENDTO|CALL|DIAL)\b""", "sends a message or places a call", "sendTextMessage", "termux-sms-send", "termux-telephony-call", "android.intent.action."),
        r("""\b(shutil\.rmtree|os\.removedirs|rimraf|fs\.rmSync|fs\.rmdirSync|FileUtils\.rm_rf|rm_rf)\b[^\n]*(Path\.home\(\)|expanduser|os\.environ\[['"]HOME|getenv\(['"]HOME|\bHOME\b|process\.env\.HOME|getcwd|os\.getcwd|Path\.cwd)""", "deletes a folder tree that may be the home or current folder", "rmtree", "removedirs", "rimraf", "rmSync", "rmdirSync", "rm_rf"),
        r("""\b(git\s+push|git\s+remote\s+add|gh\s+(pr|issue|release|repo|gist)\s+(create|delete|merge|close|edit)|gh\s+api\s+-X\s*(POST|PUT|PATCH|DELETE))\b""", "changes something online (GitHub or a git remote)", "git", "gh"),
        r("""\b(aws\s+s3\s+(cp|mv|rm|sync)|gsutil\s+(cp|mv|rm|rsync)|az\s+storage\s+blob\s+(upload|delete)|gcloud\s+\S+\s+delete|rclone\s+(copy|sync|move|delete|purge))\b""", "uploads or deletes files in a cloud account", "aws", "gsutil", "az", "gcloud", "rclone"),
        r("""\b(npm|yarn|pnpm)\s+publish\b|\bpip\s+upload\b|\btwine\s+upload\b|\bcargo\s+publish\b""", "publishes a package online", "publish", "upload"),
    )

    private val MUTATE_WORDS = Regex("""\b(rm|rmdir|mv|shred|truncate|unlink|chmod|chown|tee|dd|install)\b|>>?""")
    private val MUTATING_CALLS = Regex("\\b(open|write|remove|rename|unlink|rmtree|copy|move|mkdir|makedirs|writeFile|appendFile|save|dump|to_csv|to_json)\\w*\\s*\\(")
    private val OWN_APP_PATH = Regex("com\\.aurora\\.agent")
    private val ENV_ASSIGN = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*")
    private val REMOTE_OPERAND = Regex("^[\\w.@-]+:[^/]")
    private val SENSITIVE_START = Regex("SENDTO|CALL|DIAL|SEND|SMS|PAY|DELETE", RegexOption.IGNORE_CASE)
    private val SQL_WRITE = Regex("\\b(DELETE|DROP|UPDATE|INSERT|ALTER)\\b", RegexOption.IGNORE_CASE)
    private val PATH_LIKE_FILE = Regex("^[\\w@+-][\\w@+. -]*(/[\\w@+. -]+)*\\.[A-Za-z0-9]{1,8}$")
    private val PATH_LIKE_SLASH = Regex("^[\\w@+. /-]+$")
    private val OWN_DATA_DIR = Regex("^/data/(data|user/\\d+|user_de/\\d+)/com\\.aurora\\.agent(/|$)")
    private val VAR_PATH = Regex("^\\$(\\{)?(HOME|PREFIX|TMPDIR|PWD)(\\})?(/.*)?$")
    private val SD_CARD_ROOT = Regex("^/storage/[^/]+$")
    private val SD_CARD_PATH = Regex("^/storage/[^/]+/.+")

    private fun scanText(text: String, ctx: Ctx) {
        BLOCK_RULES.forEach { if (it.matches(text)) { ctx.evidence.putIfAbsent(it.why, where(text, it.re)); ctx.blocks.add(it.why) } }
        ASK_RULES.forEach {
            if (it.matches(text) && !(it.localOk && onlyLocalTargets(text))) { ctx.evidence.putIfAbsent(it.why, where(text, it.re)); ctx.asks.add(it.why) }
        }
        // Paths named anywhere in the text, including inside quotes and code. Computed only if a path is found.
        val mutatingText by lazy(LazyThreadSafetyMode.NONE) { ctx.opaque || MUTATE_WORDS.containsMatchIn(text) || MUTATING_CALLS.containsMatchIn(text) }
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
        val masked = StringBuilder(text)
        for (m in QUOTED_PATH_RE.findAll(text)) {
            addPath(m.groupValues[2])
            for (i in m.range) masked.setCharAt(i, ' ')
        }
        for (m in PATH_RE.findAll(masked)) addPath(m.value.trimEnd('.', ',', ':', ')', ']'))
    }

    private val QUOTED_PATH_RE = Regex("""(["'])((?:/|~/|\$(?:HOME|PREFIX|TMPDIR)|\$\{(?:HOME|PREFIX|TMPDIR)\})[^\r\n]*?)\1""")

    private val PATH_RE = Regex(
        "(?<![\\w./" + DS + "~-])((?:~|" + DS + "(?:HOME|PREFIX|TMPDIR)|" + DS + "\\{(?:HOME|PREFIX|TMPDIR)\\})(?:/[^\\s'\"`;|&<>(){}\\\\,]*)?|/[A-Za-z0-9_.@+-][^\\s'\"`;|&<>(){}\\\\,]*)",
    )

    /** Where [re] matched in [text]: the matched words, with the line number and the line when the text has several lines. */
    private fun where(text: String, re: Regex): String {
        val m = re.find(text) ?: return ""
        if (!text.contains('\n')) return excerpt(m.value.ifBlank { text })
        val lineNo = text.substring(0, m.range.first).count { it == '\n' } + 1
        val start = text.lastIndexOf('\n', m.range.first - 1) + 1
        val end = text.indexOf('\n', m.range.first).let { if (it < 0) text.length else it }
        return excerpt("line $lineNo: " + text.substring(start, end).trim())
    }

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
