package com.aurora.agent.tools

import com.aurora.agent.connectors.ConnectorHub
import com.aurora.agent.connectors.Net
import com.aurora.agent.connectors.RestRequest
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import com.aurora.agent.model.formatBytes
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/**
 * web_search in every chat, and web_fetch for chats without a workspace (workspace chats have
 * their own). Search uses a search connector when one is set up (Brave, Tavily, Exa, SerpApi),
 * otherwise DuckDuckGo, which needs no key.
 */
class WebTools(
    private val hub: ConnectorHub,
    private val includeFetch: Boolean,
) : ToolRuntime {

    override val specs: List<ToolSpec> = buildList {
        add(
            ToolSpec(
                "web_search",
                "Search the web. Returns titles, URLs and snippets; read promising pages with web_fetch. Use it for current " +
                    "events, prices, opening hours, documentation, anything that may have changed or that you don't know. " +
                    "Run several searches in parallel with different phrasings for broad questions. Always allowed.",
                schema(
                    "query" to prop("string", "Search terms. Operators like site:example.com and \"exact phrase\" work."),
                    "max_results" to prop("integer", "Number of results, 1-20. Default 8."),
                    "freshness" to prop("string", "Optional: day, week, month or year to prefer recent results."),
                    "run_in_background" to prop("boolean", "Return a job id at once and keep working."),
                    required = listOf("query"),
                ),
            ),
        )
        if (includeFetch) {
            add(
                ToolSpec(
                    "web_fetch",
                    "Download a web page or text file over HTTP(S) and return its text (HTML is converted to readable text, " +
                        "up to 60,000 characters). Never put private data into the URL.",
                    schema(
                        "url" to prop("string", "Full http:// or https:// URL."),
                        "run_in_background" to prop("boolean", "Return a job id at once and keep working."),
                        required = listOf("url"),
                    ),
                ),
            )
        }
    }

    /** Searching sends only the query; it never needs approval. Fetching follows the mode like in workspaces. */
    override fun gate(call: ModelEvent.ToolCall, mode: PermissionMode): GateDecision? =
        if (call.name == "web_search") GateDecision(Gate.ALLOW) else null

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val a = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        return when (call.name) {
            "web_search" -> "Searching: " + a.optString("query").take(70)
            "web_fetch" -> "Fetching " + a.optString("url").take(80)
            else -> call.name
        }
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> {
        val a = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        return if (call.name == "web_fetch") listOf(DiffLine(DiffLine.Kind.GAP, "GET " + a.optString("url"))) else emptyList()
    }

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult {
        val a = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        return try {
            when (call.name) {
                "web_search" -> search(a)
                "web_fetch" -> fetch(a)
                else -> throw ToolError("Unknown tool \"${call.name}\".")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(output = "Error: ${e.message ?: e.javaClass.simpleName}", isError = true, summary = (e.message ?: "Failed").take(80))
        }
    }

    override suspend fun undo(undoId: String): String = "Nothing to undo."

    // ---------------------------------------------------------------- search

    private class Hit(val title: String, val url: String, val snippet: String)

    private suspend fun search(a: JSONObject): ToolResult {
        val query = a.optString("query").trim()
        if (query.isEmpty()) throw ToolError("Missing \"query\".")
        val n = a.optInt("max_results", 8).coerceIn(1, 20)
        val freshness = a.optString("freshness").lowercase().takeIf { it in setOf("day", "week", "month", "year") }

        var source = "DuckDuckGo"
        var hits: List<Hit>? = null
        var connectorError: String? = null
        // A search connector the user set up gives better, quota-backed results.
        for (id in listOf("brave-search", "tavily", "exa", "serpapi")) {
            val inst = hub.store.state.value.installed.firstOrNull { it.defId == id && it.enabled } ?: continue
            if (!hub.store.isReady(inst)) continue
            try {
                hits = viaConnector(inst.id, id, query, n, freshness)
                source = inst.label
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                connectorError = "${inst.label} failed (${e.message?.take(120)}); used DuckDuckGo instead."
            }
        }
        if (hits == null) hits = duckDuckGo(query, n, freshness)

        val list = hits.orEmpty().take(n)
        val sb = StringBuilder()
        sb.append("Results for \"").append(query).append("\" (").append(source).append("):\n")
        connectorError?.let { sb.append(it).append('\n') }
        if (list.isEmpty()) {
            sb.append("\nNo results. Try other words, or fewer of them.")
            if (source == "DuckDuckGo") sb.append(" If searches keep coming back empty, DuckDuckGo may be limiting requests: a search connector (Brave Search, Tavily or Exa have free tiers) avoids that.")
        }
        list.forEachIndexed { i, h ->
            sb.append('\n').append(i + 1).append(". ").append(h.title).append('\n').append("   ").append(h.url).append('\n')
            if (h.snippet.isNotBlank()) sb.append("   ").append(h.snippet.take(400)).append('\n')
        }
        return ToolResult(output = sb.toString().trim(), summary = "${list.size} results · ${query.take(50)}")
    }

    private suspend fun viaConnector(instanceId: String, defId: String, q: String, n: Int, fresh: String?): List<Hit> {
        val out = ArrayList<Hit>()
        when (defId) {
            "brave-search" -> {
                val query = mutableListOf("q" to q, "count" to n.toString())
                fresh?.let { query += "freshness" to mapOf("day" to "pd", "week" to "pw", "month" to "pm", "year" to "py").getValue(it) }
                val j = json(hub.rest(instanceId, RestRequest("GET", "/web/search", query, maxChars = 200_000)).let { bodyOf(it) })
                val arr = j.optJSONObject("web")?.optJSONArray("results") ?: JSONArray()
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { r ->
                    out += Hit(clean(r.optString("title")), r.optString("url"), clean(r.optString("description")))
                }
            }
            "tavily" -> {
                val body = JSONObject().put("query", q).put("max_results", n)
                fresh?.let { body.put("time_range", it) }
                val j = json(bodyOf(hub.rest(instanceId, RestRequest("POST", "/search", body = body.toString().toByteArray(), contentType = "application/json", maxChars = 200_000))))
                val arr = j.optJSONArray("results") ?: JSONArray()
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { r ->
                    out += Hit(r.optString("title"), r.optString("url"), r.optString("content"))
                }
            }
            "exa" -> {
                val body = JSONObject().put("query", q).put("numResults", n).put("contents", JSONObject().put("highlights", true))
                val j = json(bodyOf(hub.rest(instanceId, RestRequest("POST", "/search", body = body.toString().toByteArray(), contentType = "application/json", maxChars = 200_000))))
                val arr = j.optJSONArray("results") ?: JSONArray()
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { r ->
                    val hl = r.optJSONArray("highlights")?.let { h -> List(h.length()) { h.optString(it) }.joinToString(" … ") }.orEmpty()
                    out += Hit(r.optString("title"), r.optString("url"), hl.ifBlank { r.optString("text").take(300) })
                }
            }
            "serpapi" -> {
                val query = mutableListOf("engine" to "google", "q" to q, "num" to n.toString())
                fresh?.let { query += "tbs" to "qdr:" + it.first() }
                val j = json(bodyOf(hub.rest(instanceId, RestRequest("GET", "/search.json", query, maxChars = 200_000))))
                val arr = j.optJSONArray("organic_results") ?: JSONArray()
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { r ->
                    out += Hit(r.optString("title"), r.optString("link"), r.optString("snippet"))
                }
            }
        }
        return out
    }

    /** The JSON body of a connector result (after its "HTTP 200 · …" header lines). */
    private fun bodyOf(r: com.aurora.agent.connectors.CallResult): String {
        if (r.isError) throw ToolError(r.output.lineSequence().firstOrNull().orEmpty())
        val i = r.output.indexOf("\n\n")
        return if (i >= 0) r.output.substring(i + 2) else r.output
    }

    private fun json(s: String): JSONObject = runCatching { JSONObject(s) }.getOrElse { throw ToolError("Unexpected search response.") }

    private suspend fun duckDuckGo(q: String, n: Int, fresh: String?): List<Hit> {
        val params = mutableListOf("q" to q)
        fresh?.let { params += "df" to it.first().toString() }
        val headers = mapOf(
            "Content-Type" to "application/x-www-form-urlencoded",
            "Accept" to "text/html",
            "Accept-Language" to "en-US,en;q=0.8,de;q=0.6",
            "User-Agent" to BROWSER_UA,
        )
        val r = Net.request("POST", "https://html.duckduckgo.com/html/", headers, Net.form(params).toByteArray(), timeoutMs = 25_000, maxBytes = 2_000_000)
        val hits = parseDdg(r.text())
        if (hits.isNotEmpty() || r.code >= 400) return hits.take(n)
        // The lite page is plainer and sometimes answers when the html one doesn't.
        val lite = Net.request("POST", "https://lite.duckduckgo.com/lite/", headers, Net.form(params).toByteArray(), timeoutMs = 25_000, maxBytes = 2_000_000)
        return parseDdgLite(lite.text()).take(n)
    }

    private fun parseDdg(html: String): List<Hit> {
        val out = ArrayList<Hit>()
        val blocks = html.split("class=\"result__body").drop(1)
        for (b in blocks) {
            val a = Regex("(?s)<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>").find(b)
                ?: Regex("(?s)<a[^>]*href=\"([^\"]+)\"[^>]*class=\"result__a\"[^>]*>(.*?)</a>").find(b) ?: continue
            val url = realUrl(a.groupValues[1])
            if (url.contains("duckduckgo.com/y.js")) continue // ads
            val snippet = Regex("(?s)class=\"result__snippet\"[^>]*>(.*?)</a>").find(b)?.groupValues?.get(1).orEmpty()
            out += Hit(clean(a.groupValues[2]), url, clean(snippet))
        }
        return out
    }

    private fun parseDdgLite(html: String): List<Hit> {
        val out = ArrayList<Hit>()
        val links = Regex("(?s)<a[^>]*rel=\"nofollow\"[^>]*href=\"([^\"]+)\"[^>]*class=['\"]result-link['\"][^>]*>(.*?)</a>").findAll(html).toList()
            .ifEmpty { Regex("(?s)<a[^>]*class=['\"]result-link['\"][^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>").findAll(html).toList() }
        val snippets = Regex("(?s)<td[^>]*class=['\"]result-snippet['\"][^>]*>(.*?)</td>").findAll(html).map { it.groupValues[1] }.toList()
        links.forEachIndexed { i, m ->
            out += Hit(clean(m.groupValues[2]), realUrl(m.groupValues[1]), clean(snippets.getOrNull(i).orEmpty()))
        }
        return out
    }

    /** DuckDuckGo wraps links as //duckduckgo.com/l/?uddg=<url>. */
    private fun realUrl(href: String): String {
        val h = href.replace("&amp;", "&")
        val uddg = Regex("[?&]uddg=([^&]+)").find(h)?.groupValues?.get(1)
        val u = if (uddg != null) URLDecoder.decode(uddg, "UTF-8") else h
        return if (u.startsWith("//")) "https:$u" else u
    }

    private fun clean(s: String): String = WorkspaceTools.htmlToText("<p>$s</p>").replace('\n', ' ').replace(Regex("\\s+"), " ").trim()

    // ---------------------------------------------------------------- fetch

    private suspend fun fetch(a: JSONObject): ToolResult {
        var url = a.optString("url").trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) throw ToolError("Only http:// and https:// URLs are supported.")
        var r = Net.request("GET", url, mapOf("Accept" to "text/html,application/json,text/plain,*/*;q=0.8", "User-Agent" to BROWSER_UA), timeoutMs = 30_000, maxBytes = 3_000_000)
        var hops = 0
        while (Net.isRedirect(r.code) && hops++ < 5) {
            val loc = r.header("location") ?: break
            url = java.net.URI(url).resolve(loc).toString()
            r = Net.request("GET", url, mapOf("Accept" to "text/html,application/json,text/plain,*/*;q=0.8", "User-Agent" to BROWSER_UA), timeoutMs = 30_000, maxBytes = 3_000_000)
        }
        if (r.code >= 400) throw ToolError("HTTP ${r.code} from $url")
        val type = r.contentType
        if (type.startsWith("image/") || type.startsWith("video/") || type.startsWith("audio/") || type.contains("octet-stream")) {
            throw ToolError("That URL is binary ($type), not text.")
        }
        val raw = r.text()
        val text = if (type.contains("html") || raw.trimStart().startsWith("<")) WorkspaceTools.htmlToText(raw) else raw
        val clipped = if (text.length > 60_000) text.take(60_000) + "\n… truncated (${text.length} characters total)" else text
        return ToolResult(output = "URL: $url\n\n$clipped", summary = "Fetched ${url.take(60)} (${formatBytes(r.body.size.toLong())})")
    }

    private companion object {
        const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 16; SM-N960F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"
    }
}
