package com.aurora.agent.model

/** One piece of a line with its formatting. Consecutive runs with equal styles are merged. */
data class InlineRun(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val code: Boolean = false,
    /** Inside "quoted speech", tinted so roleplay dialogue stands out. */
    val dialogue: Boolean = false,
    /** Set for [text](url) links. */
    val link: String? = null,
)

/**
 * Inline Markdown as chat and roleplay writers use it:
 * `*action*` and `_italic_` → italic, `**bold**` and `__bold__` → bold, `***both***`,
 * `~~strike~~`, `` `code` ``, `[text](url)`, and "dialogue" in straight or curly quotes.
 * Markers nest (`**bold with *italic* inside**`), a backslash escapes one, and anything
 * unmatched (like a half-streamed `*action`) stays literal, so `2 * 3 * 4`, `snake_case_name`
 * and `a*b` never turn italic.
 */
object InlineMarkdown {

    private const val ESCAPABLE = "\\`*_~[]()\"#>-!|"

    fun parse(s: String): List<InlineRun> {
        val out = ArrayList<InlineRun>()
        Parser(s, out).run(0, s.length, Style())
        return merge(out)
    }

    private data class Style(
        val bold: Boolean = false,
        val italic: Boolean = false,
        val strike: Boolean = false,
        val dialogue: Boolean = false,
        val link: String? = null,
    )

    private class Parser(val s: String, val out: MutableList<InlineRun>) {

        fun emit(text: String, st: Style, code: Boolean = false) {
            if (text.isEmpty()) return
            out += InlineRun(text, st.bold, st.italic, st.strike, code, st.dialogue, st.link)
        }

        private fun isSpace(c: Char) = c.isWhitespace()
        private fun isWordChar(c: Char) = c.isLetterOrDigit()

        /** An opening marker must be followed by a non-space character. */
        private fun canOpen(i: Int, len: Int, end: Int): Boolean =
            i + len < end && !isSpace(s[i + len])

        /**
         * Index of the matching closer for [marker] after [from], or -1. A closer follows a
         * non-space character. For single `*` and `_`, doubled markers are skipped over so
         * `*a **b** c*` closes at the last star. Word-internal underscores never count.
         */
        private fun findCloser(marker: String, from: Int, end: Int): Int {
            var j = from
            while (j < end) {
                val c = s[j]
                if (c == '\\') {
                    j += 2
                    continue
                }
                if (c == '`') {
                    val close = s.indexOf('`', j + 1)
                    if (close in (j + 1) until end) {
                        j = close + 1
                        continue
                    }
                }
                if (s.startsWith(marker, j) && j > from && !isSpace(s[j - 1])) {
                    val single = marker.length == 1
                    val doubledHere = single && j + 1 < end && s[j + 1] == marker[0]
                    val doubledBefore = single && s[j - 1] == marker[0]
                    if (single && (doubledHere || doubledBefore)) {
                        // Part of ** or __: let the inner pass handle it.
                        j += if (doubledHere) 2 else 1
                        continue
                    }
                    if (marker[0] == '_' && j + marker.length < end && isWordChar(s[j + marker.length])) {
                        j += marker.length
                        continue
                    }
                    return j
                }
                j++
            }
            return -1
        }

        fun run(start: Int, end: Int, st: Style) {
            val buf = StringBuilder()
            fun flush() {
                emit(buf.toString(), st)
                buf.clear()
            }
            var i = start
            while (i < end) {
                val c = s[i]

                // \* and friends: the next character is literal.
                if (c == '\\' && i + 1 < end && s[i + 1] in ESCAPABLE) {
                    buf.append(s[i + 1])
                    i += 2
                    continue
                }

                // `code` (contents are never formatted)
                if (c == '`') {
                    val close = s.indexOf('`', i + 1)
                    if (close >= i + 2 && close < end) {
                        flush()
                        emit(s.substring(i + 1, close), st, code = true)
                        i = close + 1
                        continue
                    }
                }

                // ***bold italic*** / **bold** / __bold__ / *italic* / _italic_ / ~~strike~~
                val marker = when {
                    s.startsWith("***", i) -> "***"
                    s.startsWith("**", i) -> "**"
                    s.startsWith("__", i) -> "__"
                    s.startsWith("~~", i) -> "~~"
                    c == '*' -> "*"
                    c == '_' -> "_"
                    else -> null
                }
                if (marker != null) {
                    val underscore = marker[0] == '_'
                    val leftOk = !underscore || i == start || !isWordChar(s[i - 1])
                    if (leftOk && canOpen(i, marker.length, end)) {
                        val close = findCloser(marker, i + marker.length, end)
                        if (close > i + marker.length) {
                            flush()
                            val inner = when (marker) {
                                "***" -> st.copy(bold = true, italic = true)
                                "**", "__" -> st.copy(bold = true)
                                "~~" -> st.copy(strike = true)
                                else -> st.copy(italic = true)
                            }
                            run(i + marker.length, close, inner)
                            i = close + marker.length
                            continue
                        }
                    }
                    // Not a formatting marker: keep the run of marker characters literal.
                    var k = i
                    while (k < end && s[k] == c) k++
                    buf.append(s, i, k)
                    i = k
                    continue
                }

                // [text](url)
                if (c == '[') {
                    val mid = s.indexOf("](", i + 1)
                    val close = if (mid in (i + 1) until end) s.indexOf(')', mid + 2) else -1
                    if (mid > i && close in (mid + 2) until end && s.substring(i + 1, mid).none { it == '\n' }) {
                        flush()
                        run(i + 1, mid, st.copy(link = s.substring(mid + 2, close).trim()))
                        i = close + 1
                        continue
                    }
                }

                // "dialogue" / “dialogue”: tinted, quotes included, formatting inside still works.
                if (!st.dialogue && (c == '"' || c == '“')) {
                    val closeChar = if (c == '“') '”' else '"'
                    val prevOk = i == start || !isWordChar(s[i - 1])
                    val close = s.indexOf(closeChar, i + 1)
                    if (prevOk && close in (i + 2) until end && !isSpace(s[i + 1]) && s.substring(i + 1, close).none { it == '\n' }) {
                        flush()
                        val inner = st.copy(dialogue = true)
                        emit(c.toString(), inner)
                        run(i + 1, close, inner)
                        emit(closeChar.toString(), inner)
                        i = close + 1
                        continue
                    }
                }

                buf.append(c)
                i++
            }
            flush()
        }
    }

    private fun merge(runs: List<InlineRun>): List<InlineRun> {
        val out = ArrayList<InlineRun>(runs.size)
        for (r in runs) {
            val last = out.lastOrNull()
            if (last != null && last.copy(text = "") == r.copy(text = "")) {
                out[out.lastIndex] = last.copy(text = last.text + r.text)
            } else {
                out += r
            }
        }
        return out
    }
}
