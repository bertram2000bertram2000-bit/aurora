package com.aurora.agent.tools

import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Where the saved chats come from. The app reads ChatStore (and open chats from memory); the tests use a list. */
interface ChatSource {
    /** Every chat, cheap: no messages. */
    fun refs(): List<ChatRef>

    /** The chat as a search document, or null if it can't be read. May be called from several threads at once. */
    fun doc(ref: ChatRef): ChatDoc?

    /** "folder Aurora · project Game" for a chat, or null. */
    fun place(ref: ChatRef): String? = null

    /** Folder id for a name the model gave ("Aurora"), or the id itself. */
    fun workspaceIdFor(nameOrId: String): String? = nameOrId

    /** Project id for a name the model gave, or the id itself. */
    fun projectIdFor(nameOrId: String): String? = nameOrId
}

/**
 * search_chats: the agent searches, lists and reads the user's earlier chats. Read-only, no approval needed,
 * available in every chat. The current chat is left out unless asked for (its messages are already in context).
 */
class ChatSearchTool(
    private val source: ChatSource,
    private val currentChatId: String,
    private val currentWorkspaceId: () -> String?,
    private val currentProjectId: () -> String?,
    private val now: () -> Long = { System.currentTimeMillis() },
) : ToolRuntime {

    companion object {
        const val NAME = "search_chats"
        private val PARTS_DOC = ChatPart.entries.joinToString(", ") { it.key }
    }

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            NAME,
            "Search, list and read the user's earlier chats with Aurora (this phone's saved conversations). Use it when the user " +
                "refers to something from another chat (\"what did we decide about…\", \"the script you wrote last week\", " +
                "\"find where the build failed\"), to recover a command, path, decision or file content from past work, or to " +
                "see what was already tried. Read-only and free; the current chat is left out unless include_current is true.\n\n" +
                "Actions:\n" +
                "- search (default): finds messages. query is words that must all appear in one message (match \"all\"); " +
                "\"quoted phrases\" stay together and -word excludes. match \"any\" needs one word, \"phrase\" the exact text, " +
                "\"regex\" a regular expression. Case and accents are ignored unless case_sensitive. An empty query with filters " +
                "lists everything the filters allow (e.g. every edit_file call yesterday: tools [\"edit_file\"], after \"yesterday\").\n" +
                "- list: chats newest first, with id, title, date, size, folder and project (same filters, no query).\n" +
                "- read: a chat as a transcript, by chat_id (a prefix of 6+ characters is enough), from a message number, or " +
                "around one from a search hit; count messages per call; paged.\n\n" +
                "Results name each chat [chat ID · \"title\" · date · …] and each hit #N (its message number) with the part it came " +
                "from and a snippet where «matches» are marked and ⏎ is a line break. Narrow broad searches with parts, tools, dates, " +
                "workspace or title before paging through many hits.",
            schema(
                "action" to enumProp("search, list or read. Default search.", "search", "list", "read"),
                "query" to prop("string", "What to look for. Words, \"quoted phrases\", -excluded words; or a pattern with match regex."),
                "match" to enumProp("all (default): every word in one message. any: at least one. phrase: the exact text. regex: a regular expression.", "all", "any", "phrase", "regex"),
                "scope" to enumProp("message (default): all words in one message. chat: all words anywhere in the same chat (finds the chat where both X and Y came up).", "message", "chat"),
                "case_sensitive" to prop("boolean", "Match case (and accents). Default false."),
                "whole_word" to prop("boolean", "Only whole words: \"log\" won't match \"logger\". Default false."),
                "parts" to arrayProp(
                    "Which parts of messages to search: $PARTS_DOC. Default: user, assistant, tool_call, tool_result, attachment, error " +
                        "(thinking and note are opt-in).",
                ),
                "tools" to arrayProp("Only these tools' calls and results, e.g. [\"edit_file\",\"run_command\"]; * is a wildcard (\"device_*\")."),
                "tool_status" to arrayProp("Only tool calls that ended like this: done, error, denied, background."),
                "chat_id" to prop("string", "A chat id (or a prefix of 6+ characters) to read or search; several ids separated by commas for search."),
                "title" to prop("string", "Only chats whose title contains this text."),
                "workspace" to prop("string", "Only chats in this folder: its name or id, \"current\" (this chat's folder) or \"none\" (chats without a folder). Default: any."),
                "project" to prop("string", "Only chats in this project: its name or id, \"current\" or \"none\". Default: any."),
                "after" to prop("string", "Only messages from this time on: 2026-10-01, 2026-10-01 14:30, or a span back from now: 30m, 6h, 7d, 2w, 3mo, 1y, today, yesterday."),
                "before" to prop("string", "Only messages before this time (same formats as after)."),
                "include_current" to prop("boolean", "Also search this chat. Default false."),
                "include_subagents" to prop("boolean", "Also search subagents' chats. Default false."),
                "sort" to enumProp("relevance (default), newest or oldest.", "relevance", "newest", "oldest"),
                "output" to enumProp("messages (default): each hit with a snippet. chats: one entry per chat with its best hits. count: hits per chat only.", "messages", "chats", "count"),
                "limit" to prop("integer", "Hits (or chats) per page, 1–200. Default 20."),
                "offset" to prop("integer", "Skip this many hits (or chats) to page on. Default 0."),
                "max_per_chat" to prop("integer", "At most this many hits from one chat per page (0 = no cap). Default 5."),
                "snippet_chars" to prop("integer", "Snippet length around a hit, 40–4000. Default 220."),
                "context" to prop("integer", "search: also show this many messages before and after each hit, shortened (0–3). Default 0."),
                "from" to prop("integer", "read: first message number."),
                "around" to prop("integer", "read: centre the page on this message number (from a search hit's #)."),
                "count" to prop("integer", "read: messages per page, 1–200. Default 30."),
                "max_chars" to prop("integer", "read: characters per message part before it is cut, 100–50000. Default 4000."),
                required = emptyList(),
            ),
        ),
    )

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val a = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrElse { JSONObject() }
        return when (a.optString("action", "search")) {
            "list" -> "Listing chats"
            "read" -> "Reading chat ${a.optString("chat_id").take(10)}"
            else -> a.optString("query").takeIf { it.isNotBlank() }?.let { "Searching chats for \"${it.take(40)}\"" } ?: "Searching chats"
        }
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> = emptyList()

    override suspend fun undo(undoId: String): String = "Nothing to undo."

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val a = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrElse {
            return@withContext ToolResult("Error: the arguments aren't a JSON object.", isError = true, summary = "Bad arguments")
        }
        try {
            when (val action = a.optString("action", "search").ifBlank { "search" }) {
                "search" -> search(a)
                "list" -> list(a)
                "read" -> read(a)
                else -> throw SearchError("unknown action \"$action\". Use search, list or read.")
            }
        } catch (e: SearchError) {
            ToolResult("Error: ${e.message}", isError = true, summary = "Search failed")
        }
    }

    // ------------------------------------------------------------------ actions

    private suspend fun search(a: JSONObject): ToolResult {
        val q = query(a)
        val refs = source.refs().filter { ChatSearch.refMatches(it, q) }
        val docs = load(refs)
        val r = ChatSearch.search(docs.asSequence(), q, now())
        val byId = docs.associateBy { it.ref.id }
        val text = ChatSearch.render(r, q, { byId[it] }, { source.place(it) })
        val summary = if (r.totalHits == 0) "No matches in ${r.chatsSearched} chats" else "${r.totalHits} hits in ${r.chatsWithHits} of ${r.chatsSearched} chats"
        return ToolResult(text, summary = summary)
    }

    private fun list(a: JSONObject): ToolResult {
        val q = query(a).copy(text = "")
        val text = ChatSearch.listing(source.refs(), q) { source.place(it) }
        return ToolResult(text, summary = text.lineSequence().first())
    }

    private fun read(a: JSONObject): ToolResult {
        val ids = ids(a)
        if (ids.size != 1) throw SearchError("read needs exactly one chat_id (from a search or list result).")
        val want = ids.first()
        val refs = source.refs()
        val ref = refs.firstOrNull { it.id == want }
            ?: refs.filter { want.length >= 6 && it.id.startsWith(want) }.let { m ->
                if (m.size > 1) throw SearchError("chat_id \"$want\" matches ${m.size} chats; give more of the id.")
                m.firstOrNull()
            }
            ?: throw SearchError("no chat with id \"$want\". Use action list or search to find its id.")
        val doc = source.doc(ref) ?: throw SearchError("chat ${ref.id} couldn't be read.")
        val parts = parts(a) ?: ChatPart.entries.toSet() - ChatPart.THINKING
        val text = ChatSearch.transcript(
            doc,
            from = if (a.has("from")) a.optInt("from") else null,
            around = if (a.has("around")) a.optInt("around") else null,
            count = a.optInt("count", 30),
            parts = parts,
            maxChars = a.optInt("max_chars", 4000),
            places = { source.place(it) },
        )
        return ToolResult(text, summary = "\"${ref.title.take(40)}\" · ${doc.messageCount} messages")
    }

    /** Loads chat documents in parallel (four at a time: file reads and JSON parsing). */
    private suspend fun load(refs: List<ChatRef>): List<ChatDoc> = coroutineScope {
        val gate = Semaphore(4)
        refs.map { ref -> async { gate.withPermit { runCatching { source.doc(ref) }.getOrNull() } } }.awaitAll().filterNotNull()
    }

    // ------------------------------------------------------------------ arguments

    internal fun query(a: JSONObject): SearchQuery {
        val t = now()
        val match = when (a.optString("match", "all").lowercase()) {
            "", "all" -> MatchMode.ALL
            "any" -> MatchMode.ANY
            "phrase" -> MatchMode.PHRASE
            "regex", "regexp" -> MatchMode.REGEX
            else -> throw SearchError("match must be all, any, phrase or regex.")
        }
        val includeCurrent = a.optBoolean("include_current", false)
        val ids = ids(a).toSet()
        return SearchQuery(
            text = a.optString("query", ""),
            mode = match,
            caseSensitive = a.optBoolean("case_sensitive", false),
            wholeWord = a.optBoolean("whole_word", false),
            parts = parts(a) ?: ChatPart.DEFAULT,
            tools = strings(a, "tools").toSet(),
            toolStatus = strings(a, "tool_status").toSet(),
            chatIds = ids,
            excludeChatIds = if (includeCurrent || currentChatId in ids) emptySet() else setOf(currentChatId),
            titleContains = a.optString("title", "").ifBlank { null },
            workspace = place(a.optString("workspace", ""), currentWorkspaceId(), source::workspaceIdFor, "workspace"),
            project = place(a.optString("project", ""), currentProjectId(), source::projectIdFor, "project"),
            after = ChatSearch.parseTime(a.optString("after", ""), t),
            before = ChatSearch.parseTime(a.optString("before", ""), t),
            includeSubagents = a.optBoolean("include_subagents", false),
            scope = if (a.optString("scope", "message").lowercase() == "chat") SearchScope.CHAT else SearchScope.MESSAGE,
            sort = when (a.optString("sort", "relevance").lowercase()) {
                "newest" -> SearchSort.NEWEST
                "oldest" -> SearchSort.OLDEST
                else -> SearchSort.RELEVANCE
            },
            output = when (a.optString("output", "messages").lowercase()) {
                "chats" -> SearchOutput.CHATS
                "count" -> SearchOutput.COUNT
                else -> SearchOutput.MESSAGES
            },
            limit = a.optInt("limit", 20).coerceIn(1, 200),
            offset = a.optInt("offset", 0).coerceAtLeast(0),
            snippetChars = a.optInt("snippet_chars", 220).coerceIn(40, 4000),
            maxPerChat = a.optInt("max_per_chat", 5).coerceIn(0, 200),
            contextMessages = a.optInt("context", 0).coerceIn(0, 3),
        )
    }

    private fun place(v: String, current: String?, resolve: (String) -> String?, what: String): PlaceFilter {
        val s = v.trim()
        return when {
            s.isEmpty() || s.equals("any", true) || s == "*" -> PlaceFilter.Any
            s.equals("none", true) -> PlaceFilter.None
            s.equals("current", true) -> current?.let { PlaceFilter.Is(it) } ?: PlaceFilter.None
            else -> PlaceFilter.Is(resolve(s) ?: throw SearchError("no $what named \"$s\"."))
        }
    }

    private fun parts(a: JSONObject): Set<ChatPart>? {
        val raw = strings(a, "parts")
        if (raw.isEmpty()) return null
        if (raw.any { it.equals("all", true) }) return ChatPart.entries.toSet()
        return raw.map { ChatPart.of(it) ?: throw SearchError("unknown part \"$it\". Parts: $PARTS_DOC, or all.") }.toSet()
    }

    private fun ids(a: JSONObject): List<String> = strings(a, "chat_id")

    /** A string or an array of strings (models send both). */
    private fun strings(a: JSONObject, key: String): List<String> {
        if (!a.has(key) || a.isNull(key)) return emptyList()
        val arr = a.optJSONArray(key)
        if (arr != null) return (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { s -> s.isNotEmpty() } }
        return a.optString(key).split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun enumProp(description: String, vararg values: String): JSONObject {
        val e = JSONArray()
        values.forEach { e.put(it) }
        return JSONObject().put("type", "string").put("enum", e).put("description", description)
    }

    private fun arrayProp(description: String): JSONObject =
        JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", description)
}
