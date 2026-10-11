import com.aurora.agent.model.Attachment
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.Role
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.ToolStatus
import com.aurora.agent.tools.ChatDoc
import com.aurora.agent.tools.ChatPart
import com.aurora.agent.tools.ChatRef
import com.aurora.agent.tools.ChatSearch
import com.aurora.agent.tools.MatchMode
import com.aurora.agent.tools.PlaceFilter
import com.aurora.agent.tools.SearchError
import com.aurora.agent.tools.SearchOutput
import com.aurora.agent.tools.SearchQuery
import com.aurora.agent.tools.SearchScope
import com.aurora.agent.tools.SearchSort
import java.util.TimeZone

/* search_chats: the engine on the real message classes. Documents, matching modes, filters, paging, rendering, transcripts. */
private var failures = 0
private fun ok(name: String, cond: Boolean, detail: Any? = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private const val DAY = 86_400_000L
private val NOW = 1_791_000_000_000L // 2026-10-03

private fun stamp(t: Long): String {
    val f = java.text.SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", java.util.Locale.ENGLISH)
    f.timeZone = TimeZone.getTimeZone("GMT+02:00")
    return "[Note from Aurora: it is now ${f.format(java.util.Date(t))} (Europe/Berlin, UTC+02:00).]"
}
private fun u(text: String, t: Long, extra: String? = null, atts: List<Attachment> = emptyList()) =
    ChatMessage(com.aurora.agent.model.newId(), Role.USER, text = text, note = stamp(t) + (extra?.let { "\n$it" } ?: ""), attachments = atts)
private fun a(text: String, vararg tools: ToolBlock, thinking: String? = null) = ChatMessage(
    com.aurora.agent.model.newId(), Role.ASSISTANT,
    blocks = listOfNotNull(thinking?.let { ThinkingBlock("k", it, false, 0) }, if (text.isEmpty()) null else TextBlock("t", text)) + tools,
)
private fun tool(name: String, args: String, out: String, t: Long, status: ToolStatus = ToolStatus.DONE) =
    ToolBlock(com.aurora.agent.model.newId(), name, args, 1, status, summary = "s", output = out, startedAt = t)

fun main() {
    val t1 = NOW - 10 * DAY
    val t2 = NOW - 2 * DAY
    val t3 = NOW - 3_600_000L
    val chatA = ChatSearch.doc(
        ChatRef("aaaa111111", "Fix the Gradle build", t1 + 600_000, workspaceId = "ws-aurora", messageCount = 4),
        listOf(
            u("The gradle build fails with Unresolved reference: ContextRing", t1),
            a("Found it: a nested comment in InputBar.kt swallowed the file.", tool("edit_file", "{\"path\":\"InputBar.kt\"}", "Edited InputBar.kt (+1 -1)", t1 + 60_000), thinking = "maybe the /* inside a comment"),
            u("Great, and the München test?", t1 + 300_000, atts = listOf(Attachment("x", "content://x", "build-log.txt", "text/plain", 10, AttachmentKind.TEXT))),
            a("", tool("run_command", "{\"command\":\"./gradlew test\"}", "BUILD FAILED: 3 tests", t1 + 400_000, ToolStatus.ERROR)),
        ),
    )
    val chatB = ChatSearch.doc(
        ChatRef("bbbb222222", "EMHQ offline mod", t2 + 3_600_000, workspaceId = "ws-game", projectId = "p-game", messageCount = 3),
        listOf(
            u("capture the game api endpoints", t2),
            a("Captured /v1/do/batch and /v1/user/nw_start.", tool("background_display", "{\"action\":\"start\"}", "Display 7 started", t2 + 60_000)),
            u("now edit the gradle file for the mod", t2 + 120_000),
        ),
    )
    val chatC = ChatSearch.doc(ChatRef("cccc333333", "Subagent: scan", t3, parentId = "bbbb222222", messageCount = 1), listOf(u("scan the gradle cache", t3)))
    val current = ChatSearch.doc(ChatRef("dddd444444", "Current", NOW, messageCount = 1), listOf(u("search my old chats for gradle", NOW)))
    val docs = listOf(chatA, chatB, chatC, current)
    fun run(q: SearchQuery) = ChatSearch.search(docs.asSequence(), q, NOW)

    // ---- documents
    ok("stamps give message times", chatA.units.first().time == t1 / 60_000 * 60_000, chatA.units.first().time)
    ok("tool calls carry their start time", chatA.units.first { it.part == ChatPart.TOOL_CALL }.time == t1 + 60_000)
    ok("the time stamp line is not a note", chatA.units.none { it.part == ChatPart.NOTE })
    ok("attachment names are searchable", chatA.units.any { it.part == ChatPart.ATTACHMENT && it.text.contains("build-log.txt") })
    ok("thinking is kept as its own part", chatA.units.any { it.part == ChatPart.THINKING })

    // ---- matching
    var r = run(SearchQuery("gradle", excludeChatIds = setOf("dddd444444")))
    ok("plain word: finds both top-level chats, not the subagent or the excluded current chat", r.chatsWithHits == 2 && r.hits.none { it.chat.id == "cccc333333" || it.chat.id == "dddd444444" }, r.perChat.map { it.first.id })
    r = run(SearchQuery("gradle", includeSubagents = true, excludeChatIds = setOf("dddd444444")))
    ok("include_subagents adds the subagent's chat", r.chatsWithHits == 3)
    r = run(SearchQuery("GRADLE build"))
    ok("all words in one message, case ignored", r.hits.isNotEmpty() && r.hits.all { it.unit.text.lowercase().let { t -> "gradle" in t && "build" in t } })
    r = run(SearchQuery("gradle -edit", excludeChatIds = setOf("dddd444444")))
    ok("-word excludes", r.hits.none { it.unit.text.contains("edit", true) } && r.totalHits > 0)
    r = run(SearchQuery("\"nested comment\""))
    ok("quoted phrase", r.totalHits == 1 && r.hits[0].unit.part == ChatPart.ASSISTANT)
    r = run(SearchQuery("munchen"))
    ok("accents folded: munchen finds München", r.totalHits == 1)
    r = run(SearchQuery("munchen", caseSensitive = true))
    ok("case-sensitive keeps accents", r.totalHits == 0)
    r = run(SearchQuery("batch nw_start", mode = MatchMode.ANY))
    ok("any", r.totalHits >= 1)
    r = run(SearchQuery("""/v1/\w+/(batch|nw_start)""", mode = MatchMode.REGEX))
    ok("regex finds both endpoints with two spans", r.totalHits == 1 && r.hits[0].spans.size == 2, r.hits.map { it.spans })
    ok("a bad regex is a clear error", runCatching { run(SearchQuery("(", mode = MatchMode.REGEX)) }.exceptionOrNull() is SearchError)
    r = run(SearchQuery("test", wholeWord = true))
    ok("whole word: test matches 'test' and 'tests', not 'tested'", r.hits.all { Regex("\\btest\\b", RegexOption.IGNORE_CASE).containsMatchIn(it.unit.text) })

    // ---- parts and tools
    r = run(SearchQuery("comment"))
    ok("thinking is opt-in", r.hits.none { it.unit.part == ChatPart.THINKING })
    r = run(SearchQuery("comment", parts = setOf(ChatPart.THINKING)))
    ok("parts thinking finds it", r.totalHits == 1 && r.hits[0].unit.part == ChatPart.THINKING)
    r = run(SearchQuery("", tools = setOf("edit_file")))
    ok("empty query + tool filter lists every edit_file call and result", r.totalHits == 2 && r.hits.all { it.unit.tool == "edit_file" })
    r = run(SearchQuery("", tools = setOf("background_*")))
    ok("tool wildcard", r.totalHits == 2)
    r = run(SearchQuery("", tools = setOf("*"), toolStatus = setOf("error")))
    ok("tool_status error finds the failed command", r.totalHits == 2 && r.hits.all { it.unit.tool == "run_command" })

    // ---- places and dates
    r = run(SearchQuery("gradle", workspace = PlaceFilter.Is("ws-game")))
    ok("workspace filter", r.chatsWithHits == 1 && r.hits[0].chat.id == "bbbb222222")
    r = run(SearchQuery("gradle", workspace = PlaceFilter.None, includeSubagents = true))
    ok("workspace none", r.hits.all { it.chat.workspaceId == null })
    r = run(SearchQuery("gradle", project = PlaceFilter.Is("p-game")))
    ok("project filter", r.chatsWithHits == 1)
    r = run(SearchQuery("gradle", after = ChatSearch.parseTime("7d", NOW), excludeChatIds = setOf("dddd444444")))
    ok("after 7d drops the 10-day-old chat", r.hits.none { it.chat.id == "aaaa111111" } && r.totalHits > 0)
    r = run(SearchQuery("gradle", before = ChatSearch.parseTime("7d", NOW)))
    ok("before 7d keeps only it", r.hits.all { it.chat.id == "aaaa111111" } && r.totalHits > 0)
    ok("dates: 2026-10-01", ChatSearch.parseTime("2026-10-01", NOW, TimeZone.getTimeZone("UTC")) == 1_790_812_800_000L)
    ok("dates: 2026-10-01 14:30", ChatSearch.parseTime("2026-10-01 14:30", NOW, TimeZone.getTimeZone("UTC")) == 1_790_812_800_000L + 14 * 3_600_000L + 30 * 60_000L)
    ok("dates: 6h, 2w, 3mo", ChatSearch.parseTime("6h", NOW) == NOW - 6 * 3_600_000L && ChatSearch.parseTime("2w", NOW) == NOW - 14 * DAY && ChatSearch.parseTime("3mo", NOW) == NOW - 90 * DAY)
    ok("dates: yesterday is midnight", ChatSearch.parseTime("yesterday", NOW, TimeZone.getTimeZone("UTC"))!! % DAY == 0L)
    ok("dates: nonsense is an error", runCatching { ChatSearch.parseTime("last tuesday-ish", NOW) }.exceptionOrNull() is SearchError)
    r = run(SearchQuery("gradle", titleContains = "emhq"))
    ok("title filter", r.chatsWithHits == 1)
    r = run(SearchQuery("gradle", chatIds = setOf("aaaa11")))
    ok("chat id prefix", r.chatsWithHits == 1 && r.hits[0].chat.id == "aaaa111111")

    // ---- chat scope
    r = run(SearchQuery("endpoints gradle", scope = SearchScope.MESSAGE))
    ok("message scope: no single message has both", r.totalHits == 0)
    r = run(SearchQuery("endpoints gradle", scope = SearchScope.CHAT))
    ok("chat scope: the chat that has both", r.chatsWithHits == 1 && r.hits.all { it.chat.id == "bbbb222222" })

    // ---- sorting and paging
    r = run(SearchQuery("gradle", sort = SearchSort.NEWEST, includeSubagents = true))
    ok("newest first", r.hits.zipWithNext().all { (x, y) -> (x.unit.time ?: 0) >= (y.unit.time ?: 0) })
    r = run(SearchQuery("gradle", sort = SearchSort.OLDEST, includeSubagents = true))
    ok("oldest first", r.hits.first().chat.id == "aaaa111111")
    val big = (1..60).map { i -> ChatSearch.doc(ChatRef("big$i", "Big $i", NOW - i * 1000L, messageCount = 1), listOf(u("needle number $i", NOW - i * 1000L))) }
    val bigLong = ChatSearch.doc(ChatRef("long", "Long", NOW, messageCount = 40), (1..40).map { u("needle again $it", NOW) })
    var page = ChatSearch.search((big + bigLong).asSequence(), SearchQuery("needle", limit = 25), NOW)
    ok("limit and next offset", page.hits.size == 25 && page.nextOffset == 25 && page.totalHits == 100)
    ok("max 5 hits per chat by default", page.hits.count { it.chat.id == "long" } <= 5)
    page = ChatSearch.search((big + bigLong).asSequence(), SearchQuery("needle", limit = 25, offset = 50), NOW)
    ok("offset pages on", page.hits.size == 15 && page.nextOffset == null, page.hits.size to page.nextOffset)
    page = ChatSearch.search((big + bigLong).asSequence(), SearchQuery("needle", maxPerChat = 0, limit = 200), NOW)
    ok("max_per_chat 0 lifts the cap", page.hits.size == 100)

    // ---- rendering
    r = run(SearchQuery("nested comment", contextMessages = 1))
    val text = ChatSearch.render(r, SearchQuery("nested comment", contextMessages = 1), { id -> docs.firstOrNull { it.ref.id == id } }, { if (it.workspaceId != null) "folder X" else null })
    ok("render names the chat, folder, message number and marks matches", text.contains("[chat aaaa111111 · \"Fix the Gradle build\"") && text.contains("folder X") && text.contains("#1 assistant") && text.contains("«nested»"), text)
    ok("render shows context lines", text.contains("#0 user:") && text.contains("#2 user:"), text)
    val none = ChatSearch.render(run(SearchQuery("zebra")), SearchQuery("zebra"), { null }, { null })
    ok("no hits: a helpful line", none.contains("No matches") && none.contains("match \"any\""))
    val chats = ChatSearch.render(run(SearchQuery("gradle", output = SearchOutput.CHATS)), SearchQuery("gradle", output = SearchOutput.CHATS), { null }, { null })
    ok("chats output: one line per chat with hit count", chats.contains("hit(s)") && chats.lines().count { it.startsWith("[chat ") } == 3, chats)
    val count = ChatSearch.render(run(SearchQuery("gradle", output = SearchOutput.COUNT)), SearchQuery("gradle", output = SearchOutput.COUNT), { null }, { null })
    ok("count output", count.lines().any { it.matches(Regex("\\d+ × \\[chat .*")) }, count)
    val snip = ChatSearch.snippet("x".repeat(1000) + "TARGET" + "y".repeat(1000), listOf(1000 until 1006), 100)
    ok("snippet is centred on the match and marked", snip.startsWith("…") && snip.endsWith("…") && snip.contains("«TARGET»") && snip.length < 120, snip)
    ok("snippet keeps one line", !ChatSearch.snippet("a\nb\nc", emptyList(), 100).contains('\n'))

    // ---- transcript and listing
    val tr = ChatSearch.transcript(chatA, from = null, around = 2, count = 2, parts = ChatPart.entries.toSet() - ChatPart.THINKING, maxChars = 30, places = { null })
    ok("transcript around a hit", tr.contains("Messages #1–#2 of 4") && tr.contains("#2 user") && tr.contains("call again with from 3"), tr)
    val longDoc = ChatSearch.doc(ChatRef("l", "L", NOW, messageCount = 1), listOf(u("z".repeat(500), NOW)))
    val cut = ChatSearch.transcript(longDoc, from = 0, around = null, count = 5, parts = setOf(ChatPart.USER), maxChars = 100, places = { null })
    ok("transcript cuts long parts and says how much", cut.contains("[400 more characters]"), cut)
    val past = ChatSearch.transcript(chatA, from = 99, around = null, count = 5, parts = ChatPart.entries.toSet(), maxChars = 100, places = { null })
    ok("transcript past the end says so", past.contains("No messages at #99"))
    val list = ChatSearch.listing(docs.map { it.ref }, SearchQuery(limit = 2), { null })
    ok("listing: newest first, paged, subagents hidden", list.startsWith("3 chat(s) match") && list.contains("dddd444444") && list.contains("offset 2"), list)

    // ---- speed: 300 chats × 200 messages
    val many = (1..300).map { c ->
        ChatSearch.doc(ChatRef("c$c", "Chat $c", NOW - c * 60_000L, messageCount = 200), (1..100).flatMap { m ->
            listOf(u("message $m about kotlin coroutines and compose ${if (m == 50 && c == 150) "zeppelin" else ""}", NOW - c * 60_000L),
                a("reply $m with some code fun x() = $m", tool("read_file", "{\"path\":\"f$m.kt\"}", "line\n".repeat(40), NOW - c * 60_000L)))
        })
    }
    val t0 = System.nanoTime()
    r = ChatSearch.search(many.asSequence(), SearchQuery("zeppelin"), NOW)
    val ms1 = (System.nanoTime() - t0) / 1_000_000
    val t1b = System.nanoTime()
    val r2 = ChatSearch.search(many.asSequence(), SearchQuery("coroutines compose", limit = 50), NOW)
    val ms2 = (System.nanoTime() - t1b) / 1_000_000
    println("info 60,000 messages: rare word ${ms1} ms, common words ${ms2} ms (${r2.totalHits} hits)")
    ok("finds the one rare word among 60,000 messages", r.totalHits == 1 && r.hits[0].chat.id == "c150")
    ok("searching 60,000 messages takes under 3 s here", ms1 < 3000 && ms2 < 3000)

    println(if (failures == 0) "ALL OK" else "$failures FAILED")
    if (failures > 0) kotlin.system.exitProcess(1)
}
