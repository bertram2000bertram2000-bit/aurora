package com.aurora.agent.model

/**
 * What "copy" puts on the clipboard for an AI reply. The chat draws the Markdown the model wrote (headings, bold, bullets, code
 * blocks); these functions give the same text back in the three forms people ask for. No Android types, so the tests run them.
 */
object ReplyText {

    private val RULE = Regex("^(\\*\\s*){3,}$|^(-\\s*){3,}$|^(_\\s*){3,}$")

    /** The text as the model wrote it: line endings normalised, blank lines around it removed, nothing else changed. */
    fun markdown(text: String): String {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        return lines.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }.joinToString("\n").trimEnd()
    }

    /**
     * The same text without Markdown marks, the way it reads on screen: no #, no **, no backticks or fences; a link
     * `[text](url)` becomes `text (url)`; list dashes become bullets; code is kept exactly as written. Line breaks stay.
     */
    fun plain(text: String): String {
        val out = ArrayList<String>()
        var inCode = false
        var prevBlank = true // nothing yet counts as blank, so leading blank lines are dropped
        fun add(line: String) {
            out += line
            prevBlank = false
        }
        fun blank() {
            if (!prevBlank) out += ""
            prevBlank = true
        }
        for (raw in markdown(text).split('\n')) {
            val t = raw.trimStart()
            val indent = raw.substring(0, raw.length - t.length)
            when {
                t.startsWith("```") -> inCode = !inCode
                inCode -> add(raw)
                raw.isBlank() || RULE.matches(t.trim()) -> blank()
                t.startsWith("#") && t.dropWhile { it == '#' }.startsWith(" ") -> add(inline(t.dropWhile { it == '#' }.trim()))
                t.startsWith(">") -> add(inline(t.dropWhile { it == '>' || it == ' ' }))
                t.startsWith("- ") || t.startsWith("* ") || t.startsWith("+ ") -> add(indent + "• " + inline(t.drop(2)))
                else -> add(indent + inline(t))
            }
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.lastIndex)
        return out.joinToString("\n")
    }

    /** How many text pieces of an assistant message have something in them (a reply is split around its tool calls). */
    fun textBlocks(blocks: List<Block>): Int = blocks.count { it is TextBlock && it.text.isNotBlank() }

    /** All the text pieces of one assistant message, as Markdown, one blank line between them. Tool calls and thinking are left out. */
    fun whole(blocks: List<Block>): String =
        blocks.filterIsInstance<TextBlock>().map { markdown(it.text) }.filter { it.isNotEmpty() }.joinToString("\n\n")

    /** One line with its inline marks removed, using the parser the chat draws with so both agree on what is a mark. */
    private fun inline(s: String): String {
        val runs = InlineMarkdown.parse(s)
        val sb = StringBuilder()
        var i = 0
        while (i < runs.size) {
            val link = runs[i].link
            val seg = StringBuilder()
            var j = i
            // A link can hold bold or code, which are separate runs: the address is written once, after all of them.
            while (j < runs.size && runs[j].link == link) {
                seg.append(runs[j].text)
                j++
            }
            sb.append(seg)
            if (!link.isNullOrEmpty() && seg.toString() != link) sb.append(" (").append(link).append(')')
            i = j
        }
        return sb.toString()
    }
}
