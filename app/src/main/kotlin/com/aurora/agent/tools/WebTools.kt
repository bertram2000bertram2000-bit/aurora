package com.aurora.agent.tools

import com.aurora.agent.connectors.ConnectorHub
import com.aurora.agent.connectors.Net
import com.aurora.agent.connectors.NetResponse
import com.aurora.agent.connectors.RestRequest
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ToolResult
import com.aurora.agent.model.formatBytes
import com.aurora.agent.provider.DebugLog
import com.aurora.agent.service.Searxng
import com.aurora.agent.service.Tor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/**
 * web_search for models without a search of their own, and web_fetch for chats without a
 * workspace (workspace chats have their own). Search asks SearXNG on the phone first and falls
 * back to Startpage, DuckDuckGo, Bing and Mojeek; none of them needs a key or costs anything.
 */
class WebTools(
    private val hub: ConnectorHub,
    private val includeFetch: Boolean,
    /** False when the model searches with its provider's own search (see NativeSearch). */
    private val includeSearch: Boolean = true,
    private val appContext: android.content.Context,
    private val settings: () -> com.aurora.agent.data.Settings,
) : ToolRuntime {

    override val specs: List<ToolSpec> = buildList {
        if (includeSearch) add(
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
            // Tools start on the screen's thread; reading a result page (regular expressions over up to 3 MB of
            // HTML or JSON) must not happen there, or scrolling stutters while a search is being read.
            withContext(Dispatchers.Default) {
                when (call.name) {
                    "web_search" -> search(a)
                    "web_fetch" -> fetch(a)
                    else -> throw ToolError("Unknown tool \"${call.name}\".")
                }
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

    /**
     * SearXNG on the phone first (many engines at once, no quota), then the free engines: Startpage,
     * DuckDuckGo, DuckDuckGo Lite, Bing (RSS) and Mojeek. They are tried in that order, but an engine that hasn't
     * answered after [HEDGE_MS] no longer holds the rest up: the next one starts alongside it and the first
     * real answer wins (see [Hedge]). A SearXNG that is asleep is started in the background for the next
     * search and never waited for. What each engine answered is kept, so an empty result says why instead of
     * just "no results".
     */
    private suspend fun search(a: JSONObject): ToolResult {
        val query = a.optString("query").trim()
        if (query.isEmpty()) throw ToolError("Missing \"query\".")
        val n = a.optInt("max_results", 8).coerceIn(1, 20)
        val freshness = a.optString("freshness").lowercase().takeIf { it in setOf("day", "week", "month", "year") }

        val tried = ArrayList<String>()
        val base = settings().searxngUrl
        val tor = Net.torAvailable()
        // No Tor on 9050? Ask Termux to start it (detached) so a later search goes through Tor.
        if (!tor) Tor.warmUp(appContext)
        // With Tor on, SearXNG isn't woken: it would query the internet directly with the phone's IP.
        val sx = if (tor) Searxng.Status(false, "skipped: Tor is on") else Searxng.available(appContext, base)

        val attempts = ArrayList<Attempt<Hit>>()
        if (tor) {
            // Tor is up on the phone: Startpage CAPTCHA-blocks Tor exits, so the engines that already
            // answer through Tor go first.
            tried += "SearXNG: skipped because Tor is on"
            attempts += Attempt("DuckDuckGo (Tor)") { duckDuckGo(query, freshness, viaTor = true) }
            attempts += Attempt("Bing (Tor)") { bing(query, n, freshness, viaTor = true) }
            attempts += Attempt("DuckDuckGo Lite (Tor)") { duckDuckGoLite(query, freshness, viaTor = true) }
        } else {
            if (sx.ok) attempts += Attempt("SearXNG") { searxng(base, query, n, freshness) } else tried += "SearXNG: " + sx.message
            attempts += Attempt("Startpage") { startpage(query, n) }
            attempts += Attempt("DuckDuckGo") { duckDuckGo(query, freshness) }
            attempts += Attempt("DuckDuckGo Lite") { duckDuckGoLite(query, freshness) }
            attempts += Attempt("Bing") { bing(query, n, freshness) }
            attempts += Attempt("Mojeek") { mojeek(query) }
        }

        val found = Hedge.firstNonEmpty(attempts, HEDGE_MS)
        tried += found.notes
        val hits: List<Hit> = found.items
        val source = found.winner.orEmpty()

        val list = hits.take(n)
        val sb = StringBuilder()
        if (list.isEmpty()) {
            DebugLog.warn("web_search", "No engine returned results", listOf("query" to query), tried.joinToString("\n"))
            sb.append("No results for \"").append(query).append("\". What each search engine answered:\n")
            tried.forEach { sb.append("- ").append(it).append('\n') }
            sb.append("Try other or fewer words.")
            return ToolResult(output = sb.toString().trim(), isError = true, summary = "No results · ${query.take(50)}")
        }
        sb.append("Results for \"").append(query).append("\" (").append(source).append("):\n")
        if (source != "SearXNG" && tried.isNotEmpty()) sb.append("(Before that: ").append(tried.joinToString("; ") { it.take(160) }).append(")\n")
        list.forEachIndexed { i, h ->
            sb.append('\n').append(i + 1).append(". ").append(h.title).append('\n').append("   ").append(h.url).append('\n')
            if (h.snippet.isNotBlank()) sb.append("   ").append(h.snippet.take(400)).append('\n')
        }
        return ToolResult(output = sb.toString().trim(), summary = "${list.size} results · $source · ${query.take(40)}")
    }

    /** SearXNG's JSON API: /search?format=json, with time_range for freshness. */
    private suspend fun searxng(base: String, q: String, n: Int, fresh: String?): List<Hit> {
        val url = base.trimEnd('/') + "/search?format=json&q=" + Net.enc(q) + (fresh?.let { "&time_range=$it" } ?: "")
        val r = Net.request("GET", url, mapOf("Accept" to "application/json"), timeoutMs = 25_000, maxBytes = 3_000_000)
        if (r.code == 403) throw ToolError("SearXNG refused JSON (HTTP 403): run the setup command again so its settings allow format=json")
        if (r.code !in 200..299) throw ToolError("SearXNG answered HTTP ${r.code}")
        val arr: JSONArray = JSONObject(r.text()).optJSONArray("results") ?: JSONArray()
        val out = ArrayList<Hit>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val link = o.optString("url")
            if (link.isBlank() || out.any { it.url == link }) continue
            out += Hit(o.optString("title").ifBlank { link }, link, o.optString("content").replace(Regex("\\s+"), " ").trim())
            if (out.size >= n) break
        }
        return out
    }

    private fun browserHeaders(referer: String?): Map<String, String> = buildMap {
        put("User-Agent", BROWSER_UA)
        put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        put("Accept-Language", "en-US,en;q=0.9,de;q=0.8")
        if (referer != null) put("Referer", referer)
    }

    /** One page, following redirects (a POST answered with 301/302/303 continues as GET, like browsers do). */
    private suspend fun page(method: String, url: String, headers: Map<String, String>, form: List<Pair<String, String>>? = null, viaTor: Boolean = false): NetResponse {
        var u = url
        var m = method
        var body: ByteArray? = form?.let { Net.form(it).toByteArray() }
        var h = if (body != null) headers + ("Content-Type" to "application/x-www-form-urlencoded") else headers
        for (hop in 0..5) {
            val r = Net.request(m, u, h, body, timeoutMs = 15_000, maxBytes = 3_000_000, viaTor = viaTor)
            if (!Net.isRedirect(r.code)) return r
            val loc = r.header("location") ?: return r
            u = java.net.URI(u).resolve(loc).toString()
            if (r.code == 303 || (m == "POST" && (r.code == 301 || r.code == 302))) {
                m = "GET"
                body = null
                h = headers
            }
        }
        throw ToolError("too many redirects")
    }

    /** Null when the page is a normal answer; otherwise why it isn't. */
    private fun ddgProblem(r: NetResponse, html: String): String? = when {
        r.code == 202 || html.contains("anomaly-modal") || html.contains("anomaly.js") || html.contains("challenge-form") ->
            "showed its bot check instead of results (HTTP ${r.code})"
        r.code >= 400 -> "HTTP ${r.code}"
        else -> null
    }

    private suspend fun duckDuckGo(q: String, fresh: String?, viaTor: Boolean = false): List<Hit> {
        val params = mutableListOf("q" to q, "b" to "")
        fresh?.let { params += "df" to it.first().toString() }
        val r = page("POST", "https://html.duckduckgo.com/html/", browserHeaders("https://html.duckduckgo.com/"), params, viaTor)
        val html = r.text()
        ddgProblem(r, html)?.let { throw ToolError(it) }
        return parseResults(html, "result__a", "result__snippet")
    }

    private suspend fun duckDuckGoLite(q: String, fresh: String?, viaTor: Boolean = false): List<Hit> {
        val params = mutableListOf("q" to q)
        fresh?.let { params += "df" to it.first().toString() }
        val r = page("POST", "https://lite.duckduckgo.com/lite/", browserHeaders("https://lite.duckduckgo.com/"), params, viaTor)
        val html = r.text()
        ddgProblem(r, html)?.let { throw ToolError(it) }
        return parseResults(html, "result-link", "result-snippet")
    }

    /**
     * Startpage over plain HTTPS GET. It answers phone connections where Google, DuckDuckGo and
     * Brave refuse (access denied, CAPTCHA, 429), adult queries included, and needs no account or
     * cookie. Every result block carries its real link in a "display-url" anchor, an <h2> title
     * and a <p> snippet.
     */
    private suspend fun startpage(q: String, n: Int): List<Hit> {
        val r = page("GET", "https://www.startpage.com/sp/search?query=" + Net.enc(q), browserHeaders("https://www.startpage.com/"))
        if (r.code == 403 || r.code == 429) throw ToolError("refused the request (HTTP ${r.code})")
        if (r.code >= 400) throw ToolError("HTTP ${r.code}")
        val out = ArrayList<Hit>()
        for (block in r.text().split("<div class=\"result ", "<div class=\"result\">").drop(1)) {
            val href = Regex("class=\"display-url[^\"]*\"\\s+href=\"(https?://[^\"]+)\"").find(block)?.groupValues?.get(1)
                ?: Regex("class=\"[^\"]*result-title[^\"]*result-link[^\"]*\"[^>]*href=\"(https?://[^\"]+)\"").find(block)?.groupValues?.get(1)
                ?: continue
            val link = href.replace("&amp;", "&")
            if (out.any { it.url == link }) continue
            val title = Regex("(?s)<h2[^>]*>(.*?)</h2>").find(block)?.groupValues?.get(1)?.let { clean(it) }.orEmpty().ifBlank { link }
            val snippet = Regex("(?s)<p[^>]*>(.*?)</p>").find(block)?.groupValues?.get(1)?.let { clean(it) }.orEmpty()
            out += Hit(title, link, snippet)
            if (out.size >= n) break
        }
        return out
    }

    /** Bing's RSS output: plain XML items, no scraping of the result page. */
    private suspend fun bing(q: String, n: Int, fresh: String?, viaTor: Boolean = false): List<Hit> {
        val filter = when (fresh) {
            "day" -> "&filters=" + Net.enc("ex1:\"ez1\"")
            "week" -> "&filters=" + Net.enc("ex1:\"ez2\"")
            "month" -> "&filters=" + Net.enc("ex1:\"ez3\"")
            else -> ""
        }
        val url = "https://www.bing.com/search?format=rss&count=${n.coerceAtLeast(10)}&q=" + Net.enc(q) + filter
        val r = page("GET", url, browserHeaders(null) + ("Accept" to "application/rss+xml,application/xml;q=0.9,*/*;q=0.5"), viaTor = viaTor)
        if (r.code >= 400) throw ToolError("HTTP ${r.code}")
        val xml = r.text()
        val out = ArrayList<Hit>()
        for (m in Regex("(?is)<item\\b[^>]*>(.*?)</item>").findAll(xml)) {
            val item = m.groupValues[1]
            val link = xmlText(item, "link").trim()
            if (!link.startsWith("http") || isAd(link) || out.any { it.url == link }) continue
            out += Hit(clean(xmlText(item, "title")).ifBlank { link }, link, clean(xmlText(item, "description")))
        }
        return out
    }

    private suspend fun mojeek(q: String): List<Hit> {
        val r = page("GET", "https://www.mojeek.com/search?q=" + Net.enc(q), browserHeaders("https://www.mojeek.com/"))
        if (r.code == 403 || r.code == 429) throw ToolError("refused the request (HTTP ${r.code})")
        if (r.code >= 400) throw ToolError("HTTP ${r.code}")
        return parseResults(r.text(), "title", "s").filter { !it.url.contains("mojeek.com") }
    }

    private fun xmlText(block: String, tag: String): String {
        val raw = Regex("(?is)<$tag\\b[^>]*>(.*?)</$tag>").find(block)?.groupValues?.get(1).orEmpty()
        return raw.replace(Regex("(?s)<!\\[CDATA\\[(.*?)]]>"), "$1")
    }

    /**
     * Result links are the anchors carrying [linkClass] (in any attribute order, either quote
     * style); each one's snippet is the first element with [snippetClass] before the next link.
     */
    private fun parseResults(html: String, linkClass: String, snippetClass: String): List<Hit> {
        val links = ANCHOR.findAll(html).filter { hasClass(it.groupValues[1], linkClass) }.toList()
        val snippetRe = Regex(
            "(?is)<(\\w+)\\s[^>]*class\\s*=\\s*[\"'](?:[^\"']*\\s)?" + Regex.escape(snippetClass) + "(?:\\s[^\"']*)?[\"'][^>]*>(.*?)</\\1>",
        )
        val out = ArrayList<Hit>()
        links.forEachIndexed { i, m ->
            val href = attr(m.groupValues[1], "href") ?: return@forEachIndexed
            val url = realUrl(href)
            if (!url.startsWith("http") || isAd(url) || out.any { it.url == url }) return@forEachIndexed
            val from = m.range.last + 1
            val to = if (i + 1 < links.size) links[i + 1].range.first else minOf(html.length, from + 6000)
            val snippet = if (to > from) snippetRe.find(html.substring(from, to))?.groupValues?.get(2)?.let { clean(it) }.orEmpty() else ""
            out += Hit(clean(m.groupValues[2]).ifBlank { url }, url, snippet)
        }
        return out
    }

    private fun attr(attrs: String, name: String): String? {
        val m = Regex("(?is)(?:^|\\s)" + name + "\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))").find(attrs) ?: return null
        return m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] }
    }

    private fun hasClass(attrs: String, cls: String): Boolean =
        attr(attrs, "class")?.split(Regex("\\s+"))?.contains(cls) == true

    private fun isAd(url: String): Boolean =
        url.contains("duckduckgo.com/y.js") || url.contains("ad_domain=") || url.contains("bing.com/aclick")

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
        /** An engine that hasn't answered after this long is joined by the next one (see Hedge). */
        const val HEDGE_MS = 3_000L
        val ANCHOR = Regex("(?is)<a\\s([^>]*)>(.*?)</a>")
        const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 16; SM-N960F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"
    }
}
