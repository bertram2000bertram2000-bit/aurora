package com.aurora.agent.safety

/**
 * How the guard reads the text of a script that a command runs. Before 1.19.2 every script, whatever its language, was read
 * line by line as if each line were a shell command: a Python docstring quoting a stack trace ("at com.example.Foo.bar") was
 * taken for Android's `at` scheduler, "# reboot not needed" in a comment for a reboot, `kill -9 is never used` in a JS comment
 * for a kill. Now only shell scripts are read as shell. In any other language the guard reads the code without its comments
 * and docstrings, and reads as shell commands only what the program really hands to a shell (os.system, subprocess,
 * child_process, backticks and the like).
 *
 * Pure Kotlin, so the host tests run it.
 */
object ScriptText {

    enum class Lang { SHELL, PYTHON, JS, RUBY, PERL, PHP, LUA, R, JULIA, TCL, OTHER }

    private val SHELLS = setOf("sh", "bash", "zsh", "dash", "ash", "ksh", "fish", "mksh", "source", ".")

    /** The language from the program that runs the file, then the file's #! line, then its name. Unknown means shell. */
    fun language(runner: String?, name: String?, text: String): Lang {
        runner?.substringAfterLast('/')?.lowercase()?.let { r -> byProgram(r)?.let { return it } }
        val first = text.lineSequence().firstOrNull().orEmpty()
        if (first.startsWith("#!")) {
            val words = first.removePrefix("#!").trim().split(Regex("\\s+"))
            val prog = words.firstOrNull()?.substringAfterLast('/').orEmpty()
            val real = if (prog == "env") words.drop(1).firstOrNull { !it.startsWith("-") && !it.contains('=') }.orEmpty() else prog
            byProgram(real.lowercase())?.let { return it }
        }
        val ext = name?.substringAfterLast('/')?.substringAfterLast('.', "")?.lowercase().orEmpty()
        return when (ext) {
            "py", "pyw" -> Lang.PYTHON
            "js", "mjs", "cjs", "ts", "mts", "cts", "jsx", "tsx" -> Lang.JS
            "rb" -> Lang.RUBY
            "pl", "pm" -> Lang.PERL
            "php" -> Lang.PHP
            "lua" -> Lang.LUA
            "r" -> Lang.R
            "jl" -> Lang.JULIA
            "tcl" -> Lang.TCL
            // Compiled languages and data are never run as shell by an interpreter of their own; without a runner, they are read as text.
            "java", "kt", "kts", "c", "h", "cc", "cpp", "hpp", "go", "rs", "swift", "dart", "cs", "scala", "groovy", "gradle",
            "json", "txt", "md", "csv", "xml", "yaml", "yml", "html", "htm", "ini", "toml", "log", "properties", "cfg" -> Lang.OTHER
            else -> Lang.SHELL
        }
    }

    private fun byProgram(p: String): Lang? = when {
        p in SHELLS -> Lang.SHELL
        p.startsWith("python") || p == "pypy" || p == "pypy3" -> Lang.PYTHON
        p in setOf("node", "nodejs", "deno", "bun", "ts-node", "tsx") -> Lang.JS
        p == "ruby" -> Lang.RUBY
        p == "perl" -> Lang.PERL
        p == "php" -> Lang.PHP
        p == "lua" || p == "luajit" -> Lang.LUA
        p == "rscript" -> Lang.R
        p == "julia" -> Lang.JULIA
        p == "tclsh" -> Lang.TCL
        else -> null
    }

    /**
     * [text] without comments (and, in Python, without docstrings and other strings that stand alone as a statement), every
     * removed character replaced by a space so lines and positions stay where they were.
     */
    fun stripComments(text: String, lang: Lang): String {
        val out = StringBuilder(text)
        fun blank(from: Int, to: Int) { for (k in from until minOf(to, out.length)) if (out[k] != '\n') out.setCharAt(k, ' ') }
        val hash = lang in setOf(Lang.PYTHON, Lang.RUBY, Lang.PERL, Lang.PHP, Lang.R, Lang.JULIA, Lang.TCL, Lang.OTHER)
        val slashes = lang in setOf(Lang.JS, Lang.PHP, Lang.OTHER)
        val dashes = lang == Lang.LUA
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            // Python triple-quoted strings: a docstring (it starts a line) is prose and goes; one in an expression stays.
            if (lang == Lang.PYTHON && (text.startsWith("\"\"\"", i) || text.startsWith("'''", i))) {
                val q = text.substring(i, i + 3)
                val end = text.indexOf(q, i + 3).let { if (it < 0) n else it + 3 }
                val lineHead = text.substring(text.lastIndexOf('\n', i - 1) + 1, i)
                if (lineHead.isBlank() || lineHead.trim().matches(Regex("[rRbBuUfF]{0,2}"))) blank(i, end)
                i = end
                continue
            }
            if (c == '"' || c == '\'' || (c == '`' && lang == Lang.JS)) {
                i = stringEnd(text, i)
                continue
            }
            if (hash && c == '#' && !(lang == Lang.PHP && text.startsWith("#[", i))) {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                blank(i, end); i = end; continue
            }
            if (slashes && text.startsWith("//", i)) {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                blank(i, end); i = end; continue
            }
            if (slashes && text.startsWith("/*", i)) {
                val end = text.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                blank(i, end); i = end; continue
            }
            if (dashes && text.startsWith("--", i)) {
                val end = if (text.startsWith("--[[", i)) text.indexOf("]]", i + 4).let { if (it < 0) n else it + 2 }
                else text.indexOf('\n', i).let { if (it < 0) n else it }
                blank(i, end); i = end; continue
            }
            if (lang == Lang.RUBY && text.startsWith("=begin", i) && (i == 0 || text[i - 1] == '\n')) {
                val end = text.indexOf("\n=end", i).let { if (it < 0) n else it + 5 }
                blank(i, end); i = end; continue
            }
            i++
        }
        return out.toString()
    }

    /** Index just after the string literal that starts at [start] (its quote character), honouring backslash escapes. */
    private fun stringEnd(text: String, start: Int): Int {
        val q = text[start]
        var i = start + 1
        while (i < text.length) {
            val c = text[i]
            if (c == '\\') { i += 2; continue }
            if (c == q) return i + 1
            if (c == '\n' && q != '`') return i // an unclosed one-line string ends with its line
            i++
        }
        return text.length
    }

    /** A command the program hands to a shell (or runs as a program), and the line it is on. */
    data class Run(val command: String, val line: Int)

    /**
     * What a non-shell program runs, from calls that start other programs: os.system, os.popen, subprocess.*, Popen,
     * child_process exec/execSync/spawn/execFile, Ruby/Perl/PHP system, exec, backticks and %x(…), Runtime.exec, ProcessBuilder.
     * A call with string literals gives them as one command (a list such as ["git", "push"] is joined with spaces). [dynamic]
     * is true when some call builds its command from variables the guard cannot see.
     */
    class Runs(val runs: List<Run>, val dynamic: Boolean)

    private val CALL = Regex(
        "\\b(os\\.system|os\\.popen|os\\.exec\\w*|os\\.spawn\\w*|subprocess\\.\\w+|Popen|check_output|check_call|" +
            "execSync|execFileSync|execFile|spawnSync|spawn|exec|system|popen|shell_exec|passthru|proc_open|" +
            "Runtime\\.getRuntime\\(\\)\\.exec|ProcessBuilder|Deno\\.Command|Bun\\.spawn|Bun\\.spawnSync|io\\.popen|os\\.execute|" +
            "Kernel\\.(?:system|exec|spawn)|IO\\.popen|Open3\\.\\w+|Process\\.spawn|qx)\\s*[({]",
    )
    /** Words that, as the call above, are only method names on unrelated objects in some languages ("re.exec(…)" in JS). */
    private val PLAIN_NAMES = setOf("exec", "system", "spawn", "popen")

    fun runs(code: String, lang: Lang): Runs {
        val out = ArrayList<Run>()
        var dynamic = false
        for (m in CALL.findAll(code)) {
            val name = m.groupValues[1]
            val before = if (m.range.first > 0) code[m.range.first - 1] else ' '
            // regex.exec(str), cursor.execute(…), self.system(…): a method of something else. In JavaScript that loaded
            // child_process, cp.exec(…) and childProcess.spawn(…) are the real thing.
            if (name in PLAIN_NAMES && before == '.' && !(lang == Lang.JS && code.contains("child_process"))) continue
            if (lang == Lang.JS && name == "exec" && !code.contains("child_process")) continue
            if (lang == Lang.PYTHON && name in PLAIN_NAMES && !Regex("\\bfrom\\s+(os|subprocess)\\s+import\\b[^\\n]*\\b$name\\b").containsMatchIn(code)) continue
            val open = m.range.last
            val close = matching(code, open)
            val inside = code.substring(open + 1, close)
            val line = code.substring(0, m.range.first).count { it == '\n' } + 1
            // Perl's qx{…} / qx(…) holds the command itself, unquoted.
            if (name == "qx") { out += Run(inside, line); continue }
            val first = firstArgument(inside)
            val literals = literals(first)
            val rest = first.replace(LITERAL, "")
            val isLiteral = first.isNotBlank() && rest.replace(Regex("[\\[\\](){},+\\s]"), "").isEmpty()
            // Variables in the command ([GRADLE, "build"], cmd, f"{tool} push") are looked up where the program assigns
            // them a literal; what can't be found stays unknown ([dynamic]).
            val resolved = if (isLiteral) emptyList() else IDENT.findAll(rest).map { it.value }.filter { it !in NOT_VARIABLES }.distinct()
                .flatMap { assignedLiterals(code, it) }.toList()
            if (literals.isNotEmpty() || resolved.isNotEmpty()) out += Run((resolved + literals).joinToString(" "), line)
            if (!isLiteral && resolved.isEmpty()) dynamic = true
        }
        if (lang in setOf(Lang.RUBY, Lang.PERL)) {
            // Ruby and Perl call without brackets too: system "make", exec 'reboot'.
            for (m in Regex("""(?m)(?<![.\w])(system|exec)\s+(["'])((?:(?!\2)[^\\\n]|\\.)*)\2""").findAll(code)) {
                out += Run(m.groupValues[3], code.substring(0, m.range.first).count { it == '\n' } + 1)
            }
        }
        if (lang in setOf(Lang.RUBY, Lang.PERL, Lang.PHP)) {
            for (m in BACKTICK.findAll(code)) out += Run(m.groupValues[1].ifEmpty { m.groupValues[2] }, code.substring(0, m.range.first).count { it == '\n' } + 1)
        }
        return Runs(out, dynamic)
    }

    private val LITERAL = Regex("""[rRbBuUfF]{0,2}("(?:[^"\\\n]|\\.)*"|'(?:[^'\\\n]|\\.)*'|`(?:[^`\\]|\\.)*`)""")
    private val BACKTICK = Regex("""`([^`\n]+)`|%x\(([^)\n]+)\)""")

    /** The contents of the string literals in [s], unescaped just enough for the shell rules. */
    fun literals(s: String): List<String> = LITERAL.findAll(s).map { m ->
        val q = m.groupValues[1]
        q.substring(1, q.length - 1).replace("\\\"", "\"").replace("\\'", "'").replace("\\n", "\n")
    }.toList()

    private val IDENT = Regex("[A-Za-z_][A-Za-z0-9_]*")
    /** Names in a call's first argument that are not variables holding a command. */
    private val NOT_VARIABLES = setOf(
        "shell", "True", "False", "None", "true", "false", "null", "undefined", "os", "sys", "subprocess", "shlex", "split", "join",
        "format", "str", "f", "r", "b", "self", "this", "list", "tuple", "path", "Path", "environ", "argv", "env", "cwd", "check",
        "text", "capture_output", "stdout", "stderr", "stdin", "PIPE", "DEVNULL", "encoding", "new", "Array", "of", "String",
    )

    /**
     * The string literals assigned to [name] in [code] (NAME = "…", const NAME = […], my $NAME = '…', a triple-quoted text),
     * each assignment as one command. Empty when the program never assigns it a literal.
     */
    private fun assignedLiterals(code: String, name: String): List<String> {
        val out = ArrayList<String>()
        val assign = Regex("(?m)^[ \\t]*(?:const|let|var|my|our|local|final)?\\s*\\$?(?:self\\.|this\\.)?" + Regex.escape(name) + "\\s*(?::[^=\\n]+)?=(?![=>])\\s*")
        for (m in assign.findAll(code)) {
            val start = m.range.last + 1
            if (start >= code.length) continue
            val rhs = when {
                code.startsWith("\"\"\"", start) || code.startsWith("'''", start) -> {
                    val q = code.substring(start, start + 3)
                    val end = code.indexOf(q, start + 3)
                    if (end < 0) continue
                    out += code.substring(start + 3, end)
                    continue
                }
                code[start] == '[' || code[start] == '(' -> code.substring(start, matching(code, start) + 1)
                else -> code.substring(start, code.indexOf('\n', start).let { if (it < 0) code.length else it })
            }
            val lits = literals(rhs)
            if (lits.isNotEmpty()) out += lits.joinToString(" ")
        }
        return out
    }

    /** Index of the bracket that closes the one at [open], skipping strings; the end of the text when there is none. */
    private fun matching(code: String, open: Int): Int {
        var depth = 0
        var i = open
        while (i < code.length) {
            val c = code[i]
            when {
                c == '"' || c == '\'' || c == '`' -> { i = stringEnd(code, i); continue }
                c == '(' || c == '[' || c == '{' -> depth++
                c == ')' || c == ']' || c == '}' -> { depth--; if (depth == 0) return i }
            }
            i++
        }
        return code.length
    }

    /** The first argument of a call's argument text: up to the first comma at bracket depth 0. */
    private fun firstArgument(inside: String): String {
        var depth = 0
        var i = 0
        while (i < inside.length) {
            val c = inside[i]
            when {
                c == '"' || c == '\'' || c == '`' -> { i = stringEnd(inside, i); continue }
                c == '(' || c == '[' || c == '{' -> depth++
                c == ')' || c == ']' || c == '}' -> depth--
                c == ',' && depth == 0 -> return inside.substring(0, i)
            }
            i++
        }
        return inside
    }
}
