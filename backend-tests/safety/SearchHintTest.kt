import com.aurora.agent.safety.ExecSafety

/*
 * The hint after a slow recursive grep or find (ExecSafety.searchHint): it must fire for those and only those, never change a
 * command, and stay quiet for fast runs.
 */
private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private const val SLOW = 27_000L

fun main() {
    fun hint(cmd: String, ms: Long = SLOW) = ExecSafety.searchHint(cmd, ms)

    // recursive grep, in all the ways it is written
    for (cmd in listOf(
        "grep -rnI --include=*.java 'jp.co.ponos' sources/",
        "grep -R TODO .",
        "grep -nr foo src",
        "grep --recursive foo .",
        "grep --dereference-recursive foo .",
        "egrep -rn 'a|b' .",
        "fgrep -r needle .",
        "cd src && time grep -R TODO .",
        "FOO=1 nice -n 5 grep -rn x .",
        "timeout 60 grep -rho foo . | sort | uniq -c",
        "cat list.txt | xargs echo && grep -rl x .",
        "(grep -rn x .)",
    )) {
        val h = hint(cmd)
        ok("recursive grep is recognised: $cmd", h != null && h.contains("grep -r") && h.contains("rg") && h.contains("27 s"), h.toString())
    }

    // find as a listing
    for (cmd in listOf("find . -type f", "find /storage/emulated/0/proj -name '*.kt'", "find . -type f | wc -l", "time find . -name x", "cd d; find . -maxdepth 4 -type d")) {
        val h = hint(cmd)
        ok("find as a listing is recognised: $cmd", h != null && h.contains("find") && h.contains("fd"), h.toString())
    }
    val both = hint("grep -rn foo . ; find . -type f")
    ok("both together are named together", both != null && both.contains("grep -r and find"), both.toString())

    // things that must not trigger
    for (cmd in listOf(
        "rg -n foo .", "rg -j 7 foo .", "fd -e kt", "git grep -r foo", "git grep foo",
        "grep foo file.txt", "grep -n foo a.txt b.txt", "cat a | grep foo", "grep -c foo big.log", "grep -A5 -B2 foo x",
        "find . -name '*.tmp' -delete", "find . -type f -exec grep -l x {} +", "find . -name '*.py' -execdir echo {} \\;", "find . -ok rm {} \\;",
        "find . -name x -fprint out.txt", "echo 'grep -r foo .'", "python3 scan.py", "make -j7", "ls -R", "sed -n '1,5p' f",
        "", "   ",
    )) {
        ok("no hint for: '$cmd'", hint(cmd) == null, hint(cmd).toString())
    }

    // fast runs are left alone, the limit is exact
    ok("a fast recursive grep gets no hint", hint("grep -rn foo .", 3_000) == null)
    ok("just under the limit gets no hint", hint("grep -rn foo .", ExecSafety.SLOW_SEARCH_MS - 1) == null)
    ok("at the limit it does", hint("grep -rn foo .", ExecSafety.SLOW_SEARCH_MS)?.contains("10 s") == true)

    // content: advice only, short, and honest about what rg skips
    val h = hint("grep -rn foo .")!!
    ok("the hint says rg skips hidden and ignored files", h.contains("--hidden") && h.contains("--no-ignore") && h.contains("gitignore"))
    ok("it says how to install", h.contains("pkg install -y ripgrep fd"))
    ok("it is a single bracketed line", h.startsWith("[tip: ") && h.endsWith("]") && !h.contains('\n'))
    ok("and short enough to be cheap", h.length < 700, "${h.length} chars")
    ok("the same command always gives the same hint", hint("grep -rn foo .") == h)

    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    if (failures != 0) System.exit(1)
}
