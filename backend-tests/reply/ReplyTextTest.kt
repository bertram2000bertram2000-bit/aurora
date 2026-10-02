import com.aurora.agent.model.ReplyText
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.model.ToolBlock

/*
 * What the copy buttons under an AI reply put on the clipboard (ReplyText): the Markdown as written, the same text without Markdown
 * marks, and all the text pieces of one message.
 */
private var failures = 0
private fun same(name: String, got: String, want: String) {
    if (got == want) println("ok   $name") else { failures++; println("FAIL $name\n  got:  ${got.replace("\n", "\\n")}\n  want: ${want.replace("\n", "\\n")}") }
}
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

fun main() {
    val md = ReplyText::markdown
    val plain = ReplyText::plain

    // ---- Markdown: as written, only tidied at the edges
    same("markdown: untouched text", md("**Hi** there\n- a\n- b"), "**Hi** there\n- a\n- b")
    same("markdown: Windows line endings", md("a\r\nb\rc"), "a\nb\nc")
    same("markdown: blank lines around it go", md("\n\n  \nHello\n\n\n"), "Hello")
    same("markdown: first line keeps its indentation", md("\n    code()\nnext"), "    code()\nnext")
    same("markdown: inner blank lines stay", md("a\n\n\nb"), "a\n\n\nb")
    same("markdown: trailing spaces on the last line go", md("end   \n"), "end")
    same("markdown: empty", md(""), "")
    same("markdown: only blanks", md(" \n\t\n"), "")

    // ---- plain: marks removed, words kept
    same("plain: bold, code and a heading from a real answer",
        plain("**The conclusive result:** the tools Aurora actually fans out (`rg -j7`, `fd`) are **flat across all three rounds** — 4.9 s"),
        "The conclusive result: the tools Aurora actually fans out (rg -j7, fd) are flat across all three rounds — 4.9 s")
    same("plain: headings", plain("# One\n## Two\n###### Six\ntext"), "One\nTwo\nSix\ntext")
    same("plain: a # without a space is not a heading", plain("#hashtag stays"), "#hashtag stays")
    same("plain: italic, bold italic, strike", plain("*a* _b_ ***c*** ~~d~~"), "a b c d")
    same("plain: bold with italic inside", plain("**bold with *italic* inside**"), "bold with italic inside")
    same("plain: escaped marks come out literal", plain("\\*not italic\\* and \\# and \\`tick\\`"), "*not italic* and # and `tick`")
    same("plain: arithmetic and snake_case are not marks", plain("2 * 3 * 4 and snake_case_name and a*b"), "2 * 3 * 4 and snake_case_name and a*b")
    same("plain: an unmatched mark stays", plain("half *streamed"), "half *streamed")
    same("plain: dialogue keeps its quotes", plain("She said \"hello **there**\" and left"), "She said \"hello there\" and left")

    // links
    same("plain: a link shows its address", plain("see [Aurora](https://example.org/a?b=1) now"), "see Aurora (https://example.org/a?b=1) now")
    same("plain: a link whose text is the address is written once", plain("[https://example.org](https://example.org)"), "https://example.org")
    same("plain: a link with bold inside writes the address once", plain("[a **b** c](http://u)"), "a b c (http://u)")
    same("plain: a link with code inside", plain("[`rg`](http://u) works"), "rg (http://u) works")
    same("plain: two links on a line", plain("[a](http://1) and [b](http://2)"), "a (http://1) and b (http://2)")

    // lists
    same("plain: dashes, stars and plus become bullets", plain("- one\n* two\n+ three"), "• one\n• two\n• three")
    same("plain: nested bullets keep their indentation", plain("- one\n  - sub **x**\n    - deeper"), "• one\n  • sub x\n    • deeper")
    same("plain: numbered lists keep their numbers", plain("1. **First** thing\n2) second"), "1. First thing\n2) second")
    same("plain: bold at the start of a line is not a bullet", plain("**Note:** careful"), "Note: careful")
    same("plain: a bullet with a link", plain("- [x](http://u) done"), "• x (http://u) done")

    // code
    same("plain: a fence is dropped, the code is kept exactly",
        plain("Run:\n```bash\nrg -j\"\$AURORA_JOBS\" '**x**' .\n# comment\n\n  indented\n```\nDone"),
        "Run:\nrg -j\"\$AURORA_JOBS\" '**x**' .\n# comment\n\n  indented\nDone")
    same("plain: an unfinished fence keeps the rest as code", plain("a\n```\n**b**\n- c"), "a\n**b**\n- c")
    same("plain: two blank lines inside code stay", plain("```\nx\n\n\ny\n```"), "x\n\n\ny")
    same("plain: a tilde-less fence with a language and text after", plain("```kotlin\nval a = 1\n```\n\nafter"), "val a = 1\n\nafter")

    // quotes, rules, tables, spacing
    same("plain: quotes lose the marker", plain("> a **b**\n> c\n>> d"), "a b\nc\nd")
    same("plain: a rule becomes one blank line", plain("a\n\n---\n\nb"), "a\n\nb")
    same("plain: a rule directly between lines", plain("a\n***\nb"), "a\n\nb")
    same("plain: table rows are kept", plain("| a | **b** |\n|---|---|\n| 1 | 2 |"), "| a | b |\n|---|---|\n| 1 | 2 |")
    same("plain: many blank lines become one", plain("a\n\n\n\nb"), "a\n\nb")
    same("plain: paragraph line breaks stay", plain("line one\nline two"), "line one\nline two")
    same("plain: blank lines at both ends go", plain("\n\n**a**\n\n"), "a")
    same("plain: empty", plain(""), "")
    same("plain: only marks", plain("---"), "")
    same("plain: text without marks is unchanged", plain("Just a sentence. Another one, with commas."), "Just a sentence. Another one, with commas.")
    same("plain: umlauts and emoji survive", plain("**Größe** ist ✓ 🚀 `ä`"), "Größe ist ✓ 🚀 ä")
    val once = plain("## T\n- **a** [l](http://u)\n```\nc\n```")
    same("plain: applying it twice changes nothing more", plain(once), once)

    // a long reply is handled in one pass (this runs on a tap, on the main thread)
    val big = buildString { repeat(4000) { append("- item **$it** with `code` and [link](http://u/$it)\n\n") } }
    val t0 = System.nanoTime()
    val p = plain(big)
    val ms = (System.nanoTime() - t0) / 1_000_000
    ok("plain: 4,000 bullets come out right", p.lines().first() == "• item 0 with code and link (http://u/0)" && p.contains("• item 3999 with code"), p.take(80))
    ok("plain: 4,000 bullets in under 2 s ($ms ms)", ms < 2000)

    // ---- whole reply: all the text pieces of one message
    val blocks = listOf(
        TextBlock("a", "I'll look at the file first.\n"),
        ToolBlock("t1", "read_file", "{}", batch = 1, startedAt = 0),
        ThinkingBlock("k", "secret thoughts", startedAt = 0),
        TextBlock("b", "\n\nHere is the result: **done**.\n\n"),
        TextBlock("c", "   \n"),
    )
    same("whole: text pieces joined by a blank line, tools and thinking left out", ReplyText.whole(blocks), "I'll look at the file first.\n\nHere is the result: **done**.")
    ok("whole: counts the pieces with text", ReplyText.textBlocks(blocks) == 2, ReplyText.textBlocks(blocks).toString())
    same("whole: no text at all", ReplyText.whole(listOf(ToolBlock("t", "x", "{}", 1, startedAt = 0))), "")
    ok("whole: no text at all counts zero", ReplyText.textBlocks(emptyList()) == 0)
    same("whole: one piece is that piece", ReplyText.whole(listOf(TextBlock("a", "only"))), "only")

    if (failures > 0) { println("\n$failures FAILED"); System.exit(1) }
    println("ALL PASSED")
}
