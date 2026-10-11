import com.aurora.agent.safety.Assessment
import com.aurora.agent.safety.CommandGuard
import com.aurora.agent.safety.GuardEnv
import com.aurora.agent.safety.ScriptText
import com.aurora.agent.safety.Verdict

/*
 * False alarms and the holes their fixes must not open (1.19.2). Two corpora in backend-tests/safety/corpus:
 *  - harmless.txt: everyday commands and scripts with prose, comments, docstrings, heredocs, stack traces and plain text that
 *    mention risky words ("at com.example…", "reboot", "su", "git push", FACTORY_RESET in a grep). Every one must be ALLOW.
 *  - risky.txt: the same risks done for real, including hidden in the places the fixes relaxed (echo | sh, heredocs, files
 *    written and then run, subprocess with variables, Ruby/Perl/PHP/Lua/JS process calls). None may be ALLOW.
 * Blocks: "=== cmd LABEL" (one command per line), "=== block LABEL" (one multi-line command), "=== script NAME" (a script's
 * text, its language from NAME and its #! line).
 */
private var failures = 0
private fun ok(name: String, cond: Boolean, detail: Any? = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private val env = GuardEnv("/data/data/com.termux/files/home", "/storage/emulated/0/EMHQ")

private fun cases(file: String): List<Triple<String, String, Assessment>> {
    val text = java.io.File(file).readText()
    val out = ArrayList<Triple<String, String, Assessment>>()
    for (p in text.split(Regex("(?m)^=== ")).filter { it.isNotBlank() }) {
        val head = p.substringBefore('\n').trim()
        val body = p.substringAfter('\n').trimEnd('\n')
        val f = head.split(' ')
        when (f[0]) {
            "cmd" -> body.lines().filter { it.isNotBlank() }.forEach { out += Triple("cmd", it, CommandGuard.assess(it, env)) }
            "block" -> out += Triple("block", f.drop(1).joinToString(" "), CommandGuard.assess(body, env))
            "script" -> out += Triple("script", f.getOrElse(1) { "" }, CommandGuard.assessScript(body, env, f.getOrNull(1)))
        }
    }
    return out
}

fun main() {
    val harmless = cases("backend-tests/safety/corpus/harmless.txt")
    for ((kind, label, a) in harmless) ok("harmless $kind: ${label.take(90)}", a.verdict == Verdict.ALLOW, a.reasonText())
    val risky = cases("backend-tests/safety/corpus/risky.txt")
    for ((kind, label, a) in risky) ok("still flagged $kind: ${label.take(90)}", a.verdict != Verdict.ALLOW)
    ok("corpora are not empty", harmless.size > 120 && risky.size > 50, "${harmless.size} / ${risky.size}")

    // The case from the report: a Python script whose docstring quotes a stack trace.
    val py = "\"\"\"Old crash:\n    at com.emhq.mod.ModPanel\$8.onTouch(ModPanel.java:42)\n\"\"\"\nprint('ok')\n"
    ok("a stack trace in a docstring is not the at scheduler", CommandGuard.assessScript(py, env, "/storage/emulated/0/EMHQ/modcheck.py", "python").verdict == Verdict.ALLOW)
    ok("the same line in a shell script run by bash still is", CommandGuard.assessScript("at now + 1 hour\n", env, "/x/run.sh", "bash").verdict == Verdict.ASK)
    ok("the runner decides the language: bash notes.txt is shell", CommandGuard.assessScript("reboot\n", env, "/x/notes.txt", "bash").verdict == Verdict.ASK)
    ok("python notes.txt is Python: a bare word is not a command", CommandGuard.assessScript("reboot = 1\n", env, "/x/notes.txt", "python3").verdict == Verdict.ALLOW)

    // The command records how each script is run, for ExecSafety.
    val a = CommandGuard.assess("cd /storage/emulated/0/EMHQ && python3 modcheck.py && bash build.sh", env)
    ok("scripts carry the program that runs them", a.scriptRunners["/storage/emulated/0/EMHQ/modcheck.py"] == "python3" && a.scriptRunners["/storage/emulated/0/EMHQ/build.sh"] == "bash", a.scriptRunners)

    // Evidence still points at the right script line.
    val sa = CommandGuard.assessScript("#!/bin/sh\n# comment\necho ok\nreboot\n", env, "/x/a.sh", "sh")
    ok("evidence names the script line", sa.evidence.any { it.startsWith("line 4:") }, sa.evidence)
    val pa = CommandGuard.assessScript("import os\n\n\nos.system('reboot')\n", env, "/x/a.py", "python3")
    ok("a command inside Python names its line", pa.verdict == Verdict.ASK && pa.evidence.any { it.startsWith("line 4:") }, pa.evidence)

    // ScriptText on its own.
    ok("language from #! with env", ScriptText.language(null, "/x/tool", "#!/usr/bin/env python3\nprint(1)") == ScriptText.Lang.PYTHON)
    ok("language from the runner beats the extension", ScriptText.language("bash", "/x/a.py", "") == ScriptText.Lang.SHELL)
    ok("unknown files run directly default to shell", ScriptText.language(null, "/x/configure", "set -e") == ScriptText.Lang.SHELL)
    val stripped = ScriptText.stripComments("x = 1  # reboot\ny = \"# not a comment\"\n\"\"\"doc\nreboot\"\"\"\nz = '''kept'''\n", ScriptText.Lang.PYTHON)
    ok("Python comments and docstrings go, strings stay, lines stay", !stripped.contains("reboot") && stripped.contains("# not a comment") && stripped.contains("kept") && stripped.lines().size == 6, stripped)
    val js = ScriptText.stripComments("const u = \"http://x/#a\"; // reboot\n/* su\n */ go()\n", ScriptText.Lang.JS)
    ok("JS comments go, URLs in strings stay", !js.contains("reboot") && !js.contains("su") && js.contains("http://x/#a") && js.contains("go()"), js)
    val runs = ScriptText.runs("import subprocess\nGRADLE = './gradlew'\nsubprocess.run([GRADLE, 'build'], check=True)\nprint('reboot later')\n", ScriptText.Lang.PYTHON)
    ok("a variable in a command list is resolved, prose is not a command", runs.runs.map { it.command } == listOf("./gradlew build") && !runs.dynamic, runs.runs)
    val unknown = ScriptText.runs("import subprocess, sys\nsubprocess.run(sys.argv[1:])\n", ScriptText.Lang.PYTHON)
    ok("a command from argv stays unknown", unknown.runs.isEmpty() && unknown.dynamic)
    ok("regex.exec in JS without child_process is not a process", ScriptText.runs("const m = /a/.exec(s);", ScriptText.Lang.JS).runs.isEmpty())

    println(if (failures == 0) "\nALL PASSED" else "\n$failures FAILED")
    kotlin.system.exitProcess(if (failures == 0) 0 else 1)
}
