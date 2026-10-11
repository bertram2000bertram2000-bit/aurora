package com.aurora.agent.tools

import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ErrorBlock
import com.aurora.agent.model.Role
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.model.ToolBlock
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Search over saved chats: the engine behind the search_chats tool. Pure Kotlin on the real message classes
 * (no Android types), so the host tests run it unchanged.
 *
 * A chat becomes a [ChatDoc]: a flat list of [SearchUnit]s, one per searchable piece of a message (the user's
 * text, a note from Aurora, a reply, reasoning, a tool call's arguments, a tool's result, an error, attachment
 * names), each knowing its message number and, where Aurora stamped one, its time.
 */

/** What a chat is, without its messages: enough to filter before loading anything. */
data class ChatRef(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val workspaceId: String? = null,
    val projectId: String? = null,
    val parentId: String? = null,
    val messageCount: Int = 0,
)

/** The searchable kinds of text in a chat. [key] is what the tool's `parts` argument uses. */
enum class ChatPart(val key: String, val weight: Double) {
    USER("user", 3.0),
    ASSISTANT("assistant", 2.0),
    THINKING("thinking", 1.0),
    TOOL_CALL("tool_call", 1.5),
    TOOL_RESULT("tool_result", 1.0),
    NOTE("note", 0.8),
    ATTACHMENT("attachment", 2.0),
    ERROR("error", 1.0);

    companion object {
        fun of(key: String): ChatPart? = entries.firstOrNull { it.key == key.trim().lowercase() }
        val DEFAULT: Set<ChatPart> = setOf(USER, ASSISTANT, TOOL_CALL, TOOL_RESULT, ATTACHMENT, ERROR)
    }
}

data class SearchUnit(
    val message: Int,
    val part: ChatPart,
    val text: String,
    /** Tool name for TOOL_CALL and TOOL_RESULT. */
    val tool: String? = null,
    /** done, error, denied, background, running for tool parts. */
    val toolStatus: String? = null,
    /** When it happened, if known (ms since epoch). */
    val time: Long? = null,
)

class ChatDoc(val ref: ChatRef, val units: List<SearchUnit>, val messageCount: Int) {
    /** Characters held, for the cache's memory budget. */
    val size: Long = units.sumOf { it.text.length.toLong() }
}

enum class MatchMode { ALL, ANY, PHRASE, REGEX }
enum class SearchSort { RELEVANCE, NEWEST, OLDEST }
enum class SearchOutput { MESSAGES, CHATS, COUNT }
enum class SearchScope { MESSAGE, CHAT }

/** Where a chat must live. */
sealed interface PlaceFilter {
    data object Any : PlaceFilter
    data object None : PlaceFilter
    data class Is(val id: String) : PlaceFilter
}

data class SearchQuery(
    val text: String = "",
    val mode: MatchMode = MatchMode.ALL,
    val caseSensitive: Boolean = false,
    val wholeWord: Boolean = false,
    /** Ignore accents and umlauts when not case-sensitive (ä matches a). */
    val foldAccents: Boolean = true,
    val parts: Set<ChatPart> = ChatPart.DEFAULT,
    /** Tool names; a trailing or leading * is a wildcard (device_*). Empty = any. Limits the search to tool parts. */
    val tools: Set<String> = emptySet(),
    val toolStatus: Set<String> = emptySet(),
    val chatIds: Set<String> = emptySet(),
    val excludeChatIds: Set<String> = emptySet(),
    val titleContains: String? = null,
    val workspace: PlaceFilter = PlaceFilter.Any,
    val project: PlaceFilter = PlaceFilter.Any,
    val after: Long? = null,
    val before: Long? = null,
    val includeSubagents: Boolean = false,
    val scope: SearchScope = SearchScope.MESSAGE,
    val sort: SearchSort = SearchSort.RELEVANCE,
    val output: SearchOutput = SearchOutput.MESSAGES,
    val limit: Int = 20,
    val offset: Int = 0,
    val snippetChars: Int = 220,
    val maxPerChat: Int = 5,
    /** Messages before and after each hit to show, shortened (0–3). */
    val contextMessages: Int = 0,
)

data class Hit(
    val chat: ChatRef,
    val unit: SearchUnit,
    val score: Double,
    /** Start and end of each match in [SearchUnit.text]. */
    val spans: List<IntRange>,
)

data class SearchResult(
    val hits: List<Hit>,
    /** Every hit before paging and the per-chat cap. */
    val totalHits: Int,
    val chatsWithHits: Int,
    val chatsSearched: Int,
    /** Hits per chat, for CHATS and COUNT output. */
    val perChat: List<Pair<ChatRef, List<Hit>>>,
    val perPart: Map<ChatPart, Int>,
    val nextOffset: Int?,
)

class SearchError(message: String) : Exception(message)

object ChatSearch {

    private const val MAX_UNIT_CHARS = 400_000
    private val STAMP = Regex("""it is now ([A-Za-z]+, \d{1,2} [A-Za-z]+ \d{4}, \d{1,2}:\d{2}) \(([^,()]+), UTC([+-]\d{2}:\d{2}|Z)\)""")

    // ------------------------------------------------------------------ building documents

    fun doc(ref: ChatRef, messages: List<ChatMessage>): ChatDoc {
        val units = ArrayList<SearchUnit>(messages.size * 2)
        var lastTime: Long? = null
        messages.forEachIndexed { i, m ->
            val stamp = m.note?.let { stampTime(it) }
            if (stamp != null) lastTime = stamp
            if (m.role == Role.USER) {
                val t = lastTime
                if (m.text.isNotBlank()) units += SearchUnit(i, ChatPart.USER, m.text.take(MAX_UNIT_CHARS), time = t)
                val note = m.note?.let { stripStamp(it) }
                if (!note.isNullOrBlank()) units += SearchUnit(i, ChatPart.NOTE, note.take(MAX_UNIT_CHARS), time = t)
                if (m.attachments.isNotEmpty()) {
                    units += SearchUnit(i, ChatPart.ATTACHMENT, m.attachments.joinToString("\n") { "${it.name} (${it.mime})" }, time = t)
                }
            } else {
                for (b in m.blocks) {
                    when (b) {
                        is TextBlock -> if (b.text.isNotBlank()) units += SearchUnit(i, ChatPart.ASSISTANT, b.text.take(MAX_UNIT_CHARS), time = lastTime)
                        is ThinkingBlock -> if (b.text.isNotBlank()) units += SearchUnit(i, ChatPart.THINKING, b.text.take(MAX_UNIT_CHARS), time = lastTime)
                        is ErrorBlock -> if (b.message.isNotBlank()) units += SearchUnit(i, ChatPart.ERROR, b.message.take(MAX_UNIT_CHARS), time = lastTime)
                        is ToolBlock -> {
                            val t = b.startedAt.takeIf { it > 0 } ?: lastTime
                            if (b.startedAt > 0) lastTime = b.startedAt
                            val status = b.status.name.lowercase()
                            units += SearchUnit(i, ChatPart.TOOL_CALL, b.name + " " + b.args.take(MAX_UNIT_CHARS), b.name, status, t)
                            val result = buildString {
                                append(b.output.ifBlank { b.summary })
                                b.jobOutput?.takeIf { it.isNotBlank() }?.let { append("\n").append(it) }
                                if (b.files.isNotEmpty()) append("\n").append(b.files.joinToString("\n") { it.name })
                            }
                            if (result.isNotBlank()) units += SearchUnit(i, ChatPart.TOOL_RESULT, result.take(MAX_UNIT_CHARS), b.name, status, t)
                        }
                    }
                }
            }
        }
        return ChatDoc(ref, units, messages.size)
    }

    /** The time in Aurora's "[Note from Aurora: it is now …]" stamp, or null. */
    fun stampTime(note: String): Long? {
        val m = STAMP.find(note) ?: return null
        return runCatching {
            val fmt = SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", Locale.ENGLISH)
            val off = m.groupValues[3]
            fmt.timeZone = TimeZone.getTimeZone(if (off == "Z") "GMT" else "GMT$off")
            fmt.parse(m.groupValues[1])?.time
        }.getOrNull()
    }

    private fun stripStamp(note: String): String =
        note.lineSequence().filterNot { it.startsWith("[Note from Aurora: it is now ") }.joinToString("\n").trim()

    // ------------------------------------------------------------------ dates

    /**
     * "2026-10-01", "2026-10-01 14:30", "2026-10-01T14:30", epoch milliseconds, or relative to [now]: "30m", "6h",
     * "7d", "2w", "3mo", "1y", "today", "yesterday". Null for blank input.
     */
    fun parseTime(s: String?, now: Long, zone: TimeZone = TimeZone.getDefault()): Long? {
        val t = s?.trim()?.lowercase() ?: return null
        if (t.isEmpty()) return null
        if (t == "now") return now
        if (t == "today" || t == "yesterday") {
            val cal = java.util.Calendar.getInstance(zone)
            cal.timeInMillis = now
            cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
            cal.set(java.util.Calendar.MINUTE, 0)
            cal.set(java.util.Calendar.SECOND, 0)
            cal.set(java.util.Calendar.MILLISECOND, 0)
            if (t == "yesterday") cal.add(java.util.Calendar.DAY_OF_MONTH, -1)
            return cal.timeInMillis
        }
        Regex("""^(\d+)\s*(m|min|h|d|w|mo|y)$""").find(t)?.let { r ->
            val n = r.groupValues[1].toLong()
            val unit = when (r.groupValues[2]) {
                "m", "min" -> 60_000L
                "h" -> 3_600_000L
                "d" -> 86_400_000L
                "w" -> 7 * 86_400_000L
                "mo" -> 30 * 86_400_000L
                else -> 365 * 86_400_000L
            }
            return now - n * unit
        }
        if (t.matches(Regex("""^\d{11,}$"""))) return t.toLong()
        for (p in listOf("yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm", "yyyy-MM-dd HH:mm", "yyyy-MM-dd")) {
            val fmt = SimpleDateFormat(p, Locale.ROOT)
            fmt.timeZone = zone
            fmt.isLenient = false
            val pos = java.text.ParsePosition(0)
            val d = fmt.parse(s.trim(), pos)
            if (d != null && pos.index == s.trim().length) return d.time
        }
        throw SearchError("couldn't read the date \"$s\". Use 2026-10-01, 2026-10-01 14:30, or a span like 30m, 6h, 7d, 2w, 3mo, 1y, today, yesterday.")
    }

    // ------------------------------------------------------------------ filtering chats

    /** Filters that need no messages. Call before loading, so a narrow search loads few chats. */
    fun refMatches(ref: ChatRef, q: SearchQuery): Boolean {
        if (q.chatIds.isNotEmpty() && ref.id !in q.chatIds && q.chatIds.none { it.length >= 6 && ref.id.startsWith(it) }) return false
        if (ref.id in q.excludeChatIds) return false
        if (!q.includeSubagents && ref.parentId != null && q.chatIds.isEmpty()) return false
        q.titleContains?.takeIf { it.isNotBlank() }?.let { if (!ref.title.contains(it, ignoreCase = true)) return false }
        if (!place(ref.workspaceId, q.workspace)) return false
        if (!place(ref.projectId, q.project)) return false
        // A chat last changed before the window opened has nothing inside it.
        q.after?.let { if (ref.updatedAt in 1 until it) return false }
        return true
    }

    private fun place(value: String?, f: PlaceFilter): Boolean = when (f) {
        PlaceFilter.Any -> true
        PlaceFilter.None -> value == null
        is PlaceFilter.Is -> value == f.id
    }

    private fun toolMatches(name: String?, patterns: Set<String>): Boolean {
        if (patterns.isEmpty()) return true
        if (name == null) return false
        return patterns.any { p ->
            val pat = p.trim()
            when {
                pat == "*" -> true
                pat.startsWith("*") && pat.endsWith("*") && pat.length > 2 -> name.contains(pat.substring(1, pat.length - 1), ignoreCase = true)
                pat.endsWith("*") -> name.startsWith(pat.dropLast(1), ignoreCase = true)
                pat.startsWith("*") -> name.endsWith(pat.drop(1), ignoreCase = true)
                else -> name.equals(pat, ignoreCase = true)
            }
        }
    }

    // ------------------------------------------------------------------ matching

    /** A compiled query: what to look for, already folded the way the text will be. */
    private class Matcher(q: SearchQuery) {
        val folding = !q.caseSensitive
        val accents = folding && q.foldAccents
        val whole = q.wholeWord
        val regex: Regex?
        val positive: List<String>
        val negative: List<String>
        val mode = q.mode

        init {
            if (q.mode == MatchMode.REGEX) {
                if (q.text.isBlank()) throw SearchError("regex mode needs a pattern in query.")
                regex = try {
                    Regex(q.text, if (q.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
                } catch (e: Exception) {
                    throw SearchError("the regular expression doesn't compile: ${e.message?.lineSequence()?.firstOrNull()}")
                }
                positive = emptyList()
                negative = emptyList()
            } else {
                regex = null
                if (q.mode == MatchMode.PHRASE) {
                    positive = listOf(q.text.trim()).filter { it.isNotEmpty() }.map { norm(it) }
                    negative = emptyList()
                } else {
                    val pos = ArrayList<String>()
                    val neg = ArrayList<String>()
                    for (tok in tokens(q.text)) {
                        if (tok.length > 1 && tok.startsWith("-")) neg += norm(tok.drop(1)) else pos += norm(tok)
                    }
                    positive = pos.filter { it.isNotEmpty() }
                    negative = neg.filter { it.isNotEmpty() }
                }
            }
        }

        val matchesEverything: Boolean get() = regex == null && positive.isEmpty()

        fun norm(s: String): String = if (!folding) s else buildString(s.length) { s.forEach { append(fold(it, accents)) } }

        /** Every match of every positive term; empty when a required term is missing or an excluded one is present. */
        fun find(raw: String, folded: String): List<IntRange>? {
            if (regex != null) {
                val out = ArrayList<IntRange>()
                for (m in regex.findAll(raw)) {
                    if (m.value.isEmpty()) continue
                    out += m.range
                    if (out.size >= 200) break
                }
                return out.ifEmpty { null }
            }
            for (n in negative) if (indexOf(folded, n, 0) >= 0) return null
            if (positive.isEmpty()) return emptyList()
            val spans = ArrayList<IntRange>()
            var found = 0
            for (term in positive) {
                var at = indexOf(folded, term, 0)
                if (at >= 0) found++
                var count = 0
                while (at >= 0 && count < 50) {
                    spans += at until at + term.length
                    count++
                    at = indexOf(folded, term, at + term.length)
                }
                if (at < 0 && count == 0 && mode != MatchMode.ANY) return null
            }
            if (found == 0) return null
            return spans.sortedBy { it.first }
        }

        /** Which positive terms occur (for chat-scope AND). */
        fun termsIn(folded: String): Set<Int> = positive.indices.filter { indexOf(folded, positive[it], 0) >= 0 }.toSet()

        fun hasNegative(folded: String): Boolean = negative.any { indexOf(folded, it, 0) >= 0 }

        private fun indexOf(hay: String, needle: String, from: Int): Int {
            var i = hay.indexOf(needle, from)
            if (!whole) return i
            while (i >= 0) {
                val before = i == 0 || !hay[i - 1].isLetterOrDigit()
                val end = i + needle.length
                val after = end >= hay.length || !hay[end].isLetterOrDigit()
                if (before && after) return i
                i = hay.indexOf(needle, i + 1)
            }
            return -1
        }
    }

    /** Words and "quoted phrases"; -word and -"phrase" exclude. */
    fun tokens(text: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.isWhitespace() -> i++
                c == '"' || (c == '-' && i + 1 < text.length && text[i + 1] == '"') -> {
                    val neg = c == '-'
                    val start = if (neg) i + 2 else i + 1
                    val end = text.indexOf('"', start).let { if (it < 0) text.length else it }
                    val phrase = text.substring(start, end).trim()
                    if (phrase.isNotEmpty()) out += (if (neg) "-" else "") + phrase
                    i = end + 1
                }
                else -> {
                    var end = i
                    while (end < text.length && !text[end].isWhitespace()) end++
                    out += text.substring(i, end)
                    i = end
                }
            }
        }
        return out
    }

    private val foldCache = java.util.concurrent.ConcurrentHashMap<Char, Char>()

    /** Lower case and, with [accents], the base letter (é → e, ü → u). Always one char for one, so positions line up. */
    fun fold(c: Char, accents: Boolean): Char {
        if (c.code < 128) return c.lowercaseChar()
        val lower = c.lowercaseChar()
        if (!accents) return lower
        return foldCache.getOrPut(lower) {
            Normalizer.normalize(lower.toString(), Normalizer.Form.NFD).firstOrNull()?.takeIf { it.isLetter() } ?: lower
        }
    }

    // ------------------------------------------------------------------ searching

    fun search(docs: Sequence<ChatDoc>, q: SearchQuery, now: Long = System.currentTimeMillis()): SearchResult {
        val matcher = Matcher(q)
        val parts = if (q.tools.isNotEmpty()) q.parts.intersect(setOf(ChatPart.TOOL_CALL, ChatPart.TOOL_RESULT)).ifEmpty { setOf(ChatPart.TOOL_CALL, ChatPart.TOOL_RESULT) } else q.parts
        val statuses = q.toolStatus.map { it.trim().lowercase() }.toSet()
        val all = ArrayList<Hit>()
        val perChat = ArrayList<Pair<ChatRef, List<Hit>>>()
        var searched = 0
        for (doc in docs) {
            if (!refMatches(doc.ref, q)) continue
            searched++
            val chatHits = ArrayList<Hit>()
            val candidates = doc.units.filter { u ->
                u.part in parts &&
                    toolMatches(u.tool, q.tools) &&
                    (statuses.isEmpty() || (u.toolStatus != null && u.toolStatus in statuses)) &&
                    inWindow(u.time ?: doc.ref.updatedAt, q)
            }
            if (q.scope == SearchScope.CHAT && q.mode != MatchMode.REGEX && matcher.positive.size > 1) {
                // Every term somewhere in the chat (not necessarily in one message), no excluded term anywhere.
                val folded = candidates.map { matcher.norm(it.text) }
                if (folded.any { matcher.hasNegative(it) }) continue
                val seen = HashSet<Int>()
                folded.forEach { seen += matcher.termsIn(it) }
                if (seen.size < matcher.positive.size) continue
                candidates.forEachIndexed { idx, u ->
                    val spans = anyTermSpans(matcher, folded[idx]) ?: return@forEachIndexed
                    chatHits += Hit(doc.ref, u, score(u, spans, doc.ref, now), spans)
                }
            } else {
                for (u in candidates) {
                    val folded = if (matcher.regex != null) u.text else matcher.norm(u.text)
                    val spans = matcher.find(u.text, folded) ?: continue
                    chatHits += Hit(doc.ref, u, score(u, spans, doc.ref, now), spans)
                }
            }
            if (chatHits.isNotEmpty()) {
                all += chatHits
                perChat += doc.ref to chatHits.sortedByDescending { it.score }
            }
        }
        val sorted = when (q.sort) {
            SearchSort.RELEVANCE -> all.sortedWith(compareByDescending<Hit> { it.score }.thenByDescending { it.unit.time ?: it.chat.updatedAt })
            SearchSort.NEWEST -> all.sortedWith(compareByDescending<Hit> { it.unit.time ?: it.chat.updatedAt }.thenByDescending { it.unit.message })
            SearchSort.OLDEST -> all.sortedWith(compareBy<Hit> { it.unit.time ?: it.chat.updatedAt }.thenBy { it.unit.message })
        }
        // At most maxPerChat hits from one chat, so one long chat can't fill every slot.
        val capped = ArrayList<Hit>()
        val taken = HashMap<String, Int>()
        for (h in sorted) {
            val n = taken.getOrDefault(h.chat.id, 0)
            if (q.maxPerChat > 0 && n >= q.maxPerChat) continue
            taken[h.chat.id] = n + 1
            capped += h
        }
        val limit = q.limit.coerceIn(1, 200)
        val offset = q.offset.coerceAtLeast(0)
        val page = capped.drop(offset).take(limit)
        val next = if (offset + page.size < capped.size) offset + page.size else null
        val perPart = all.groupingBy { it.unit.part }.eachCount()
        val chatOrder = when (q.sort) {
            SearchSort.RELEVANCE -> perChat.sortedByDescending { (_, hs) -> hs.sumOf { it.score } }
            SearchSort.NEWEST -> perChat.sortedByDescending { it.first.updatedAt }
            SearchSort.OLDEST -> perChat.sortedBy { it.first.updatedAt }
        }
        return SearchResult(page, all.size, perChat.size, searched, chatOrder, perPart, next)
    }

    private fun anyTermSpans(m: Matcher, folded: String): List<IntRange>? {
        val spans = ArrayList<IntRange>()
        for (t in m.positive) {
            var at = folded.indexOf(t)
            var n = 0
            while (at >= 0 && n < 50) { spans += at until at + t.length; n++; at = folded.indexOf(t, at + t.length) }
        }
        return spans.sortedBy { it.first }.ifEmpty { null }
    }

    private fun inWindow(t: Long, q: SearchQuery): Boolean {
        q.after?.let { if (t < it) return false }
        q.before?.let { if (t >= it) return false }
        return true
    }

    private fun score(u: SearchUnit, spans: List<IntRange>, ref: ChatRef, now: Long): Double {
        val hits = spans.size.coerceAtMost(12)
        val density = hits.toDouble() / (1.0 + kotlin.math.ln(1.0 + u.text.length / 400.0))
        val ageDays = ((now - (u.time ?: ref.updatedAt)).coerceAtLeast(0L)) / 86_400_000.0
        val recency = 1.0 / (1.0 + ageDays / 30.0)
        return u.part.weight * (1.0 + density) + recency
    }

    // ------------------------------------------------------------------ rendering

    private val dateFmt = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT) }

    fun date(t: Long?): String = if (t == null || t <= 0) "?" else dateFmt.get()!!.format(java.util.Date(t))

    /** "…text with «match» around it…" on one line. */
    fun snippet(text: String, spans: List<IntRange>, width: Int): String {
        val w = width.coerceIn(40, 4000)
        if (text.length <= w || spans.isEmpty()) {
            val start = 0
            val end = minOf(text.length, w)
            return mark(text, start, end, spans) + (if (end < text.length) "…" else "")
        }
        val first = spans.first().first
        var start = (first - w / 3).coerceAtLeast(0)
        val end = (start + w).coerceAtMost(text.length)
        if (end - start < w) start = (end - w).coerceAtLeast(0)
        return (if (start > 0) "…" else "") + mark(text, start, end, spans) + (if (end < text.length) "…" else "")
    }

    private fun mark(text: String, start: Int, end: Int, spans: List<IntRange>): String {
        val sb = StringBuilder()
        var i = start
        for (s in spans) {
            if (s.last < i || s.first >= end) continue
            val a = s.first.coerceAtLeast(i)
            val b = (s.last + 1).coerceAtMost(end)
            sb.append(oneLine(text.substring(i, a))).append('«').append(oneLine(text.substring(a, b))).append('»')
            i = b
        }
        if (i < end) sb.append(oneLine(text.substring(i, end)))
        return sb.toString()
    }

    private fun oneLine(s: String): String = s.replace("\r\n", "\n").replace('\n', '⏎').replace('\t', ' ')

    private fun partLabel(u: SearchUnit): String = when (u.part) {
        ChatPart.TOOL_CALL -> "tool_call ${u.tool}"
        ChatPart.TOOL_RESULT -> "tool_result ${u.tool}" + (u.toolStatus?.takeIf { it != "done" }?.let { " ($it)" } ?: "")
        else -> u.part.key
    }

    fun chatLine(ref: ChatRef, places: (ChatRef) -> String?): String {
        val where = places(ref)?.let { " · $it" } ?: ""
        val sub = if (ref.parentId != null) " · subagent of ${ref.parentId}" else ""
        return "[chat ${ref.id} · \"${ref.title}\" · updated ${date(ref.updatedAt)} · ${ref.messageCount} messages$where$sub]"
    }

    /**
     * The result as text for the model. [docOf] gives the loaded chat for context lines; [places] names a chat's
     * folder and project.
     */
    fun render(
        r: SearchResult,
        q: SearchQuery,
        docOf: (String) -> ChatDoc?,
        places: (ChatRef) -> String?,
    ): String = buildString {
        val what = when {
            q.text.isBlank() -> "everything matching the filters"
            q.mode == MatchMode.REGEX -> "/${q.text}/"
            else -> "\"${q.text}\" (${q.mode.name.lowercase()})"
        }
        append("Searched ${r.chatsSearched} chat(s) for $what: ${r.totalHits} hit(s) in ${r.chatsWithHits} chat(s).")
        if (r.totalHits == 0) {
            append("\nNo matches. Try match \"any\", fewer words, other parts (parts: [\"thinking\",\"note\"]), a wider date range, or include_subagents.")
            return@buildString
        }
        if (r.perPart.isNotEmpty()) {
            append(" By part: ").append(r.perPart.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key.key} ${it.value}" }).append('.')
        }
        append('\n')
        when (q.output) {
            SearchOutput.COUNT -> {
                append('\n')
                r.perChat.take(q.limit.coerceIn(1, 200)).forEach { (ref, hs) ->
                    append(hs.size).append(" × ").append(chatLine(ref, places)).append('\n')
                }
            }
            SearchOutput.CHATS -> {
                val page = r.perChat.drop(q.offset.coerceAtLeast(0)).take(q.limit.coerceIn(1, 200))
                append('\n')
                page.forEach { (ref, hs) ->
                    append(chatLine(ref, places)).append("  ").append(hs.size).append(" hit(s)\n")
                    hs.take(q.maxPerChat.coerceIn(1, 10).coerceAtMost(3)).forEach { h -> append(hitLine(h, q)).append('\n') }
                }
                val nextChats = q.offset + page.size
                if (nextChats < r.perChat.size) append("\nMore chats: call again with offset $nextChats.")
            }
            SearchOutput.MESSAGES -> {
                var current: String? = null
                for (h in r.hits) {
                    if (h.chat.id != current) {
                        append('\n').append(chatLine(h.chat, places)).append('\n')
                        current = h.chat.id
                    }
                    val ctx = q.contextMessages.coerceIn(0, 3)
                    val doc = if (ctx > 0) docOf(h.chat.id) else null
                    if (doc != null) contextLines(doc, h.unit.message - ctx, h.unit.message - 1).forEach { append("    ").append(it).append('\n') }
                    append(hitLine(h, q)).append('\n')
                    if (doc != null) contextLines(doc, h.unit.message + 1, h.unit.message + ctx).forEach { append("    ").append(it).append('\n') }
                }
                r.nextOffset?.let { append("\nMore hits: call again with offset $it.") }
            }
        }
        append("\nRead a chat around a hit with action \"read\", chat_id and around (the # number).")
    }

    private fun hitLine(h: Hit, q: SearchQuery): String =
        "  #${h.unit.message} ${partLabel(h.unit)} · ${date(h.unit.time ?: h.chat.updatedAt)}: " + snippet(h.unit.text, h.spans, q.snippetChars)

    private fun contextLines(doc: ChatDoc, from: Int, to: Int): List<String> {
        if (to < from) return emptyList()
        return (from.coerceAtLeast(0)..to.coerceAtMost(doc.messageCount - 1)).mapNotNull { i ->
            val u = doc.units.firstOrNull { it.message == i && it.part in setOf(ChatPart.USER, ChatPart.ASSISTANT, ChatPart.TOOL_CALL) }
                ?: return@mapNotNull null
            "#$i ${partLabel(u)}: " + snippet(u.text, emptyList(), 140)
        }
    }

    /**
     * A chat as a transcript, [count] messages from [from] (or centred on [around]). [maxChars] caps each piece.
     * Returns the text and the next message number, if any.
     */
    fun transcript(
        doc: ChatDoc,
        from: Int?,
        around: Int?,
        count: Int,
        parts: Set<ChatPart>,
        maxChars: Int,
        places: (ChatRef) -> String?,
    ): String = buildString {
        val n = count.coerceIn(1, 200)
        val start = when {
            around != null -> (around - n / 2).coerceAtLeast(0)
            from != null -> from.coerceAtLeast(0)
            else -> 0
        }
        val end = (start + n - 1).coerceAtMost(doc.messageCount - 1)
        append(chatLine(doc.ref, places)).append('\n')
        if (start > end) {
            append("No messages at #$start (the chat has ${doc.messageCount}).")
            return@buildString
        }
        append("Messages #$start–#$end of ${doc.messageCount}.\n")
        val cap = maxChars.coerceIn(100, 50_000)
        for (i in start..end) {
            val units = doc.units.filter { it.message == i && it.part in parts }
            if (units.isEmpty()) continue
            append('\n')
            for (u in units) {
                append("#$i ${partLabel(u)}")
                u.time?.let { append(" · ").append(date(it)) }
                append(": ")
                val t = u.text
                if (t.length > cap) append(t.take(cap)).append(" … [${t.length - cap} more characters]") else append(t)
                append('\n')
            }
        }
        if (end < doc.messageCount - 1) append("\nMore: call again with from ${end + 1}.")
    }

    /** Chats newest first (or as sorted), one line each. */
    fun listing(refs: List<ChatRef>, q: SearchQuery, places: (ChatRef) -> String?): String = buildString {
        val matching = refs.filter { refMatches(it, q) && (q.before == null || it.updatedAt < (q.before)) }
            .let { l -> if (q.sort == SearchSort.OLDEST) l.sortedBy { it.updatedAt } else l.sortedByDescending { it.updatedAt } }
        val offset = q.offset.coerceAtLeast(0)
        val page = matching.drop(offset).take(q.limit.coerceIn(1, 200))
        append("${matching.size} chat(s) match.")
        if (page.isEmpty()) return@buildString
        append('\n')
        page.forEach { append(chatLine(it, places)).append('\n') }
        if (offset + page.size < matching.size) append("More: call again with offset ${offset + page.size}.")
    }
}
