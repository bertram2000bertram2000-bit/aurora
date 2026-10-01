package com.aurora.agent.connectors

import android.content.Context
import android.util.Base64
import com.aurora.agent.model.formatBytes
import com.aurora.agent.provider.DebugLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/** What one connector call produced, ready for a tool result. */
class CallResult(val output: String, val isError: Boolean, val summary: String)

/** A raw REST request, after the agent's arguments were parsed. */
class RestRequest(
    val method: String,
    val path: String,
    val query: List<Pair<String, String>> = emptyList(),
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val contentType: String? = null,
    val maxChars: Int = DEFAULT_MAX_CHARS,
    val label: String = "",
) {
    companion object {
        const val DEFAULT_MAX_CHARS = 40_000
        const val MAX_CHARS = 200_000
    }
}

/**
 * Runs connectors: REST requests (credentials added, locked to the connector's hosts, manual
 * redirects, OAuth refresh), curated REST actions, and MCP tools through cached clients.
 */
class ConnectorHub(private val app: Context, val store: ConnectorStore) {
    private val clients = ConcurrentHashMap<String, McpClient>()

    /** Outlives screens: a browser sign-in keeps waiting while the user is in the browser. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    /** Connectors with a test or sign-in in progress. */
    val busy: StateFlow<Set<String>> = _busy.asStateFlow()

    /** Runs setup work for one connector in the background, marking it busy meanwhile. */
    fun launch(instanceId: String, block: suspend () -> Unit) {
        if (instanceId in _busy.value) return
        _busy.update { it + instanceId }
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                store.update(instanceId) { it.copy(status = "Failed: " + (e.message ?: e.javaClass.simpleName).take(160), statusOk = false) }
            } finally {
                _busy.update { it - instanceId }
            }
        }
    }

    // ---------------------------------------------------------------- what a connector offers

    /** Every action with a permission of its own: MCP tools, or curated REST actions plus raw requests. */
    fun actions(inst: Installed): List<ConnectorAction> {
        val def = store.def(inst) ?: return emptyList()
        return if (def.isMcp) {
            inst.tools.map { ConnectorAction(it.name, it.title.ifBlank { humanize(it.name) }, it.description, it.kind, it.schema) }
        } else {
            RestActions.forDef(def.id).map { ConnectorAction(it.name, it.title, it.description, it.actionKind, it.schema().toString()) } +
                RawRequest.actions
        }
    }

    fun policyFor(inst: Installed, action: String, kind: ActionKind): Policy = inst.toolPolicies[action] ?: inst.policyFor(kind)

    // ---------------------------------------------------------------- credentials and URLs

    private suspend fun freshValues(id: String): Pair<Installed, Map<String, String>> {
        var inst = store.get(id) ?: throw NetException("The connector was removed.")
        if (store.auth(inst).oauth != null && OAuthFlow.expiringSoon(store, id)) {
            OAuthFlow.refresh(store, id)
            inst = store.get(id) ?: inst
        }
        return inst to store.values(inst)
    }

    private fun authHeaders(inst: Installed, values: Map<String, String>): Map<String, String> {
        val a = store.auth(inst)
        return a.headers.mapNotNull { (k, v) -> fillTemplate(v, values, a)?.let { k to it } }.toMap()
    }

    private fun authQuery(inst: Installed, values: Map<String, String>): List<Pair<String, String>> {
        val a = store.auth(inst)
        return a.query.mapNotNull { (k, v) -> fillTemplate(v, values, a)?.let { k to it } }
    }

    /** The connector's base or server URL with its settings filled in, or null when one is missing. */
    fun baseUrl(inst: Installed, values: Map<String, String> = store.values(inst)): String? {
        val def = store.def(inst) ?: return null
        val raw = inst.urlOverride.trim().ifBlank { def.baseUrl }
        val filled = fillTemplate(raw, values) ?: return null
        val withScheme = if (filled.startsWith("http://") || filled.startsWith("https://")) filled else "https://$filled"
        return withScheme.trimEnd('/')
    }

    /** Host shown to the user: where this connector sends data. */
    fun hostLabel(inst: Installed): String {
        val def = store.def(inst) ?: return "?"
        val url = baseUrl(inst)
        val secretInBase = store.auth(inst).fields.any { it.secret && "{${it.key}}" in (inst.urlOverride.ifBlank { def.baseUrl }) }
        return url?.let { Net.hostOf(it) }?.let { if (secretInBase && def.baseUrl.startsWith("{")) "$it (from your URL)" else it } ?: "set up needed"
    }

    private fun allowedHosts(def: ConnectorDef, base: String): Set<String> =
        (listOfNotNull(Net.hostOf(base)) + def.extraHosts).map { it.lowercase() }.toSet()

    // ---------------------------------------------------------------- classification

    /** Read, write or delete, for a raw request. */
    fun classify(def: ConnectorDef, method: String, path: String, body: String?): ActionKind {
        val m = method.uppercase()
        if (m == "GET" || m == "HEAD" || m == "OPTIONS") return ActionKind.READ
        if (m == "DELETE") return ActionKind.DELETE
        if (m == "POST") {
            val p = relativePath(def, path)
            if (def.readPost.any { r -> runCatching { Regex(r).containsMatchIn(p) }.getOrDefault(false) }) return ActionKind.READ
            if (def.graphql.any { r -> runCatching { Regex(r).containsMatchIn(p) }.getOrDefault(false) }) {
                val query = body?.let { b -> runCatching { JSONObject(b).optString("query") }.getOrNull() ?: b }.orEmpty()
                return if (MUTATION.containsMatchIn(query)) ActionKind.WRITE else ActionKind.READ
            }
        }
        return ActionKind.WRITE
    }

    private fun relativePath(def: ConnectorDef, path: String): String {
        val noQuery = path.substringBefore('?')
        if (!noQuery.startsWith("http")) return if (noQuery.startsWith("/") || noQuery.isEmpty()) noQuery else "/$noQuery"
        val full = runCatching { URI(noQuery).path.orEmpty() }.getOrDefault(noQuery)
        val basePath = runCatching { URI(def.baseUrl.replace(Regex("\\{[^}]+\\}"), "x")).path.orEmpty() }.getOrDefault("").trimEnd('/')
        return if (basePath.isNotEmpty() && full.startsWith(basePath)) full.removePrefix(basePath) else full
    }

    // ---------------------------------------------------------------- REST

    suspend fun rest(instanceId: String, req: RestRequest): CallResult {
        val (inst, values) = freshValues(instanceId)
        val def = store.def(inst) ?: throw NetException("Unknown connector.")
        if (def.isMcp) throw NetException("${inst.label} is an MCP server: use connector_call with one of its tools.")
        val base = baseUrl(inst, values) ?: throw NetException("${inst.label} isn't set up yet (missing: ${store.missing(inst).joinToString()}).")
        val allowed = allowedHosts(def, base)

        val path = req.path.trim()
        if (path.startsWith("//")) throw NetException("The path must be relative to the API, or a full URL on ${allowed.joinToString()}.")
        val target = when {
            path.startsWith("http://") || path.startsWith("https://") -> path
            path.isEmpty() || path == "/" -> base
            else -> base + (if (path.startsWith("/")) path else "/$path")
        }
        val host = Net.hostOf(target) ?: throw NetException("Bad URL.")
        if (!Net.hostAllowed(host, allowed)) {
            throw NetException("$host isn't one of ${inst.label}'s hosts (${allowed.joinToString()}). Credentials are only sent there; use web_fetch for other sites.")
        }
        val query = req.query + authQuery(inst, values)
        val url = if (query.isEmpty()) target else target + (if (target.contains('?')) "&" else "?") + Net.form(query)

        val auth = authHeaders(inst, values)
        val blocked = (auth.keys + listOf("Authorization", "Cookie", "Host", "Proxy-Authorization")).map { it.lowercase() }.toSet()
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json, text/plain;q=0.9, */*;q=0.8"
        def.headers.forEach { (k, v) -> headers[k] = v }
        req.headers.forEach { (k, v) -> if (k.lowercase() !in blocked) headers[k] = v }
        if (req.body != null && req.contentType != null && headers.keys.none { it.equals("Content-Type", true) }) headers["Content-Type"] = req.contentType

        var resp = send(req.method, url, headers, auth, req.body, allowed)
        if (resp.code == 401 && store.auth(inst).oauth != null && OAuthFlow.refresh(store, inst.id)) {
            val again = store.get(inst.id) ?: inst
            resp = send(req.method, url, headers, authHeaders(again, store.values(again)), req.body, allowed)
        }
        return format(inst, req, resp)
    }

    /** Sends with manual redirects: credentials only go to the connector's own hosts. */
    private suspend fun send(
        method: String,
        url: String,
        headers: Map<String, String>,
        auth: Map<String, String>,
        body: ByteArray?,
        allowed: Set<String>,
    ): NetResponse {
        var m = method.uppercase()
        var u = url
        var b = body ?: if (m == "POST" || m == "PUT" || m == "PATCH") ByteArray(0) else null
        repeat(6) {
            val host = Net.hostOf(u).orEmpty()
            val trusted = Net.hostAllowed(host, allowed)
            val h = if (trusted) headers + auth else headers
            val r = Net.request(m, u, h, b, timeoutMs = 90_000)
            if (!Net.isRedirect(r.code)) return r
            val loc = r.header("location") ?: return r
            u = URI(u).resolve(loc).toString()
            if (r.code == 303 || ((r.code == 301 || r.code == 302) && m == "POST")) {
                m = "GET"
                b = null
            }
            if (!u.startsWith("https://") && !u.startsWith("http://")) return r
        }
        throw NetException("Too many redirects.")
    }

    private fun format(inst: Installed, req: RestRequest, r: NetResponse): CallResult {
        val ct = r.contentType
        val shownPath = if (req.path.startsWith("http")) req.path.substringBefore('?') else req.path.substringBefore('?').ifBlank { "/" }
        val sb = StringBuilder()
        sb.append("HTTP ").append(r.code).append(" · ").append(req.method.uppercase()).append(' ').append(shownPath).append('\n')
        listOf("link", "x-ratelimit-remaining", "x-ratelimit-reset", "retry-after", "location", "x-next-page", "content-range").forEach { h ->
            r.header(h)?.let { sb.append(h).append(": ").append(it).append('\n') }
        }
        val textual = isText(ct, r.body)
        val size = formatBytes(r.body.size.toLong())
        if (textual) {
            val text = r.text()
            val max = req.maxChars.coerceIn(1000, RestRequest.MAX_CHARS)
            sb.append('\n').append(if (text.length > max) text.take(max) + "\n… truncated (${text.length} characters; ask for less, use paging, or raise max_chars)" else text.ifBlank { "(empty body)" })
            if (r.truncated) sb.append("\n… the response was larger than ${formatBytes(Net.MAX_BODY.toLong())} and was cut off.")
        } else {
            val path = saveBinary(inst, r.body, extFor(ct))
            sb.append("\nBinary response (").append(ct.ifBlank { "unknown type" }).append(", ").append(size).append(") saved to ").append(path)
                .append("\nRead it with device_read or use it from run_command.")
        }
        val out = redact(inst, sb.toString())
        val ok = r.code in 200..399
        val label = req.label.ifBlank { req.method.uppercase() + " " + shownPath.take(50) }
        return CallResult(out, !ok, "${inst.label} · $label · ${if (ok) "" else "HTTP "}${r.code}" + (if (ok) " · $size" else ""))
    }

    // ---------------------------------------------------------------- curated REST actions

    suspend fun runAction(instanceId: String, action: RestAction, args: JSONObject, maxChars: Int): CallResult {
        var path = action.path
        val query = ArrayList<Pair<String, String>>()
        action.fixedQuery.forEach { (k, v) -> query += k to v }
        val headers = LinkedHashMap(action.headers)
        val body = action.fixedBody?.let { JSONObject(it.toString()) } ?: JSONObject()
        var rawBody: String? = null
        var wholeBody: Any? = null
        val bodyless = action.method == "GET" || action.method == "DELETE" || action.method == "HEAD"

        for (p in action.params) {
            val v: Any? = if (args.has(p.name) && !args.isNull(p.name)) args.get(p.name) else p.default
            if (v == null || (v is String && v.isEmpty() && p.loc != Loc.PATH)) {
                if (p.required) throw NetException("Missing required argument \"${p.name}\": ${p.description}")
                continue
            }
            when (p.loc ?: if (bodyless) Loc.QUERY else Loc.BODY) {
                Loc.PATH -> {
                    val s = v.toString()
                    val enc = if (p.rawPath) s.trim('/').split('/').joinToString("/") { Net.enc(it) } else Net.enc(s)
                    path = path.replace("{${p.name}}", enc)
                }
                Loc.QUERY -> query += p.name to queryValue(v)
                Loc.BODY -> body.put(p.name, if (p.base64) Base64.encodeToString(v.toString().toByteArray(), Base64.NO_WRAP) else v)
                Loc.HEADER -> headers[p.header] = if (p.header == "X-Audit-Log-Reason") Net.enc(v.toString()) else v.toString()
                Loc.RAW_BODY -> rawBody = v.toString()
                Loc.WHOLE_BODY -> wholeBody = v
            }
        }
        path = path.replace("/{path}", "").replace(Regex("\\{[a-zA-Z_]+\\}"), "")

        when (action.compose) {
            "gmail", "gmail_draft" -> {
                val raw = rfc822(args)
                val msg = JSONObject().put("raw", raw)
                args.optString("thread_id").takeIf { it.isNotBlank() }?.let { msg.put("threadId", it) }
                wholeBody = if (action.compose == "gmail_draft") JSONObject().put("message", msg) else msg
            }
        }

        val bytes: ByteArray?
        val type: String?
        when {
            rawBody != null -> {
                bytes = rawBody!!.toByteArray()
                type = headers.remove("Content-Type") ?: "text/plain; charset=utf-8"
            }
            wholeBody != null -> {
                bytes = wholeBody.toString().toByteArray()
                type = "application/json; charset=utf-8"
            }
            !bodyless && body.length() > 0 -> {
                bytes = body.toString().toByteArray()
                type = "application/json; charset=utf-8"
            }
            else -> {
                bytes = null
                type = null
            }
        }
        if (type != null) headers["Content-Type"] = type
        return rest(instanceId, RestRequest(action.method, path, query, headers, bytes, type, maxChars, action.title))
    }

    private fun queryValue(v: Any): String = when (v) {
        is JSONArray -> List(v.length()) { v.opt(it).toString() }.joinToString(",")
        else -> v.toString()
    }

    private fun rfc822(a: JSONObject): String {
        fun h(name: String, key: String) = a.optString(key).takeIf { it.isNotBlank() }?.let { "$name: $it\r\n" }.orEmpty()
        val subject = a.optString("subject")
        val encSubject = "=?UTF-8?B?" + Base64.encodeToString(subject.toByteArray(), Base64.NO_WRAP) + "?="
        val reply = a.optString("in_reply_to")
        val msg = buildString {
            append(h("To", "to"))
            append(h("Cc", "cc"))
            append("Subject: ").append(encSubject).append("\r\n")
            if (reply.isNotBlank()) append("In-Reply-To: ").append(reply).append("\r\nReferences: ").append(reply).append("\r\n")
            append("MIME-Version: 1.0\r\nContent-Type: text/plain; charset=\"UTF-8\"\r\nContent-Transfer-Encoding: base64\r\n\r\n")
            append(Base64.encodeToString(a.optString("body").toByteArray(), Base64.DEFAULT))
        }
        return Base64.encodeToString(msg.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP)
    }

    // ---------------------------------------------------------------- MCP

    private fun client(inst: Installed, values: Map<String, String>): McpClient {
        clients[inst.id]?.let { return it }
        val base = baseUrl(inst, values) ?: throw NetException("${inst.label} isn't set up yet (missing: ${store.missing(inst).joinToString()}).")
        val q = authQuery(inst, values)
        val url = if (q.isEmpty()) base else base + (if (base.contains('?')) "&" else "?") + Net.form(q)
        val id = inst.id
        val c = McpClient(
            url = url,
            headers = {
                val (cur, vals) = freshValues(id)
                authHeaders(cur, vals)
            },
            saveBinary = { bytes, ext -> saveBinary(inst, bytes, ext) },
        )
        clients[inst.id] = c
        return c
    }

    /** Drops the cached client after settings change, so the next call reconnects. */
    fun forget(id: String) {
        clients.remove(id)
    }

    suspend fun mcpTools(instanceId: String, refresh: Boolean): List<McpToolInfo> {
        val (inst, values) = freshValues(instanceId)
        if (!refresh && inst.tools.isNotEmpty()) return inst.tools
        val tools = withAuthRetry(inst) { client(inst, values).listTools() }
        store.update(inst.id) { it.copy(tools = tools, toolsAt = System.currentTimeMillis(), status = "Connected · ${tools.size} tools", statusOk = true) }
        return tools
    }

    suspend fun mcpCall(instanceId: String, tool: String, args: JSONObject, maxChars: Int): CallResult {
        val (inst, values) = freshValues(instanceId)
        val r = withAuthRetry(inst) { client(inst, values).callTool(tool, args) }
        val max = maxChars.coerceIn(1000, RestRequest.MAX_CHARS)
        val text = if (r.text.length > max) r.text.take(max) + "\n… truncated (${r.text.length} characters)" else r.text
        return CallResult(redact(inst, text), r.isError, "${inst.label} · ${humanize(tool)}" + if (r.isError) " · error" else "")
    }

    private suspend fun <T> withAuthRetry(inst: Installed, block: suspend () -> T): T = try {
        block()
    } catch (e: McpAuthException) {
        if (store.auth(inst).oauth != null && OAuthFlow.refresh(store, inst.id)) {
            forget(inst.id)
            block()
        } else {
            store.update(inst.id) { it.copy(status = "Sign-in needed", statusOk = false) }
            throw NetException("${inst.label} needs you to sign in again (Connectors → ${inst.label}).")
        }
    }

    // ---------------------------------------------------------------- setup

    /** Checks the connection and stores the outcome on the connector. */
    suspend fun test(instanceId: String): CallResult {
        val inst = store.get(instanceId) ?: return CallResult("Removed.", true, "Removed")
        val missing = store.missing(inst)
        if (missing.isNotEmpty()) {
            val msg = "Missing: " + missing.joinToString()
            store.update(inst.id) { it.copy(status = msg, statusOk = false) }
            return CallResult(msg, true, msg)
        }
        val def = store.def(inst) ?: return CallResult("Unknown connector.", true, "Unknown")
        val result = try {
            if (def.isMcp) {
                forget(inst.id)
                val tools = mcpTools(inst.id, refresh = true)
                CallResult("Connected. ${tools.size} tools.", false, "Connected · ${tools.size} tools")
            } else {
                val path = def.testPath
                if (path == null) {
                    CallResult("Saved. There's no test request for this connector; try it in a chat.", false, "Saved")
                } else {
                    val r = rest(inst.id, RestRequest("GET", path, maxChars = 2000, label = "Test"))
                    if (r.isError) {
                        CallResult(r.output, true, "Test failed: " + r.output.lineSequence().firstOrNull().orEmpty())
                    } else {
                        CallResult("Connected.", false, "Connected")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CallResult(e.message ?: e.javaClass.simpleName, true, "Failed: " + (e.message ?: e.javaClass.simpleName).take(120))
        }
        store.update(inst.id) { it.copy(status = result.summary, statusOk = !result.isError) }
        if (result.isError) DebugLog.warn("connector", "Test failed: ${inst.label}", listOf("connector" to inst.id), redact(inst, result.output).take(4000))
        return result
    }

    /** OAuth sign-in in the browser, then a connection test. */
    suspend fun signIn(instanceId: String): CallResult {
        val inst = store.get(instanceId) ?: return CallResult("Removed.", true, "Removed")
        return try {
            val url = if (store.def(inst)?.isMcp == true) baseUrl(inst) else null
            OAuthFlow.signIn(app, store, inst.id, url)
            forget(inst.id)
            test(inst.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            store.update(inst.id) { it.copy(status = "Sign-in failed: ${msg.take(160)}", statusOk = false) }
            CallResult(msg, true, "Sign-in failed")
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun redact(inst: Installed, text: String): String {
        var out = text
        store.secretValues(inst).sortedByDescending { it.length }.forEach { s -> out = out.replace(s, "••••") }
        return out
    }

    /** Binary results go to Aurora's folder in shared storage, which device_read can open. */
    fun saveBinary(inst: Installed, bytes: ByteArray, ext: String): String {
        val dir = app.getExternalFilesDir("connectors") ?: File(app.cacheDir, "connectors")
        dir.mkdirs()
        val f = File(dir, "${inst.id}-${System.currentTimeMillis()}.$ext")
        f.writeBytes(bytes)
        return f.absolutePath
    }

    private fun isText(ct: String, body: ByteArray): Boolean {
        if (ct.isBlank()) return body.take(2048).none { it == 0.toByte() }
        return ct.startsWith("text/") || ct.contains("json") || ct.contains("xml") || ct.contains("javascript") ||
            ct.contains("x-www-form-urlencoded") || ct.contains("graphql") || ct.contains("yaml") || ct.contains("csv") ||
            ct.contains("x-ndjson") || ct.contains("event-stream")
    }

    private fun extFor(ct: String): String = when {
        ct.contains("pdf") -> "pdf"
        ct.contains("png") -> "png"
        ct.contains("jpeg") -> "jpg"
        ct.contains("webp") -> "webp"
        ct.contains("gif") -> "gif"
        ct.contains("mpeg") || ct.contains("mp3") -> "mp3"
        ct.contains("wav") -> "wav"
        ct.contains("ogg") -> "ogg"
        ct.contains("mp4") -> "mp4"
        ct.contains("zip") -> "zip"
        ct.contains("wordprocessingml") -> "docx"
        ct.contains("spreadsheetml") -> "xlsx"
        ct.contains("presentationml") -> "pptx"
        else -> "bin"
    }

    companion object {
        private val MUTATION = Regex("(^|\\})\\s*mutation\\b", RegexOption.IGNORE_CASE)

        fun humanize(name: String): String =
            name.replace('_', ' ').replace('-', ' ').replace(Regex("([a-z])([A-Z])"), "$1 $2")
                .trim().replaceFirstChar { it.uppercase() }
    }
}
