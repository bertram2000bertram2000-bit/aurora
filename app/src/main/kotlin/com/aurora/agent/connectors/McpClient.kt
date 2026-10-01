package com.aurora.agent.connectors

import com.aurora.agent.BuildConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/** The server wants (new) credentials: 401, or 403 with an OAuth error. */
class McpAuthException(message: String, val wwwAuthenticate: String?) : Exception(message)

class McpException(message: String) : Exception(message)

/** What a tools/call returned, flattened for the model. */
class McpCallResult(val text: String, val isError: Boolean, val files: List<String>)

/**
 * A client for one remote MCP server over Streamable HTTP (protocol 2025-06-18, accepting older
 * servers' answers too). Each JSON-RPC request is a POST; the answer comes back as JSON or as an
 * SSE stream that ends with our response. The session id the server hands out is kept and the
 * session is re-created if the server forgets it.
 */
class McpClient(
    private val url: String,
    /** Fresh headers per request, so refreshed tokens are picked up. */
    private val headers: suspend () -> Map<String, String>,
    /** Saves binary content (images, blobs) and returns where it went. */
    private val saveBinary: (ByteArray, String) -> String,
) {
    private var sessionId: String? = null
    private var protocol = PROTOCOL
    @Volatile private var ready = false
    private val initLock = Mutex()
    private val ids = AtomicInteger(1)

    var serverName: String = ""
        private set
    var instructions: String = ""
        private set

    suspend fun listTools(): List<McpToolInfo> {
        ensureInit()
        val out = ArrayList<McpToolInfo>()
        var cursor: String? = null
        var pages = 0
        do {
            val params = JSONObject()
            if (cursor != null) params.put("cursor", cursor)
            val r = rpc("tools/list", params)
            val tools = r.optJSONArray("tools") ?: JSONArray()
            for (i in 0 until tools.length()) {
                val t = tools.getJSONObject(i)
                val ann = t.optJSONObject("annotations")
                out += McpToolInfo(
                    name = t.getString("name"),
                    title = t.optString("title").ifBlank { ann?.optString("title").orEmpty() },
                    description = t.optString("description"),
                    schema = (t.optJSONObject("inputSchema") ?: JSONObject().put("type", "object")).toString(),
                    readOnly = ann?.optBoolean("readOnlyHint", false) ?: false,
                    // The spec's default for destructiveHint is true, but only an explicit hint marks a tool as deleting.
                    destructive = ann?.optBoolean("destructiveHint", false) ?: false,
                )
            }
            cursor = r.optString("nextCursor").takeIf { it.isNotBlank() }
        } while (cursor != null && ++pages < 20)
        return out
    }

    suspend fun callTool(name: String, args: JSONObject): McpCallResult {
        ensureInit()
        val r = rpc("tools/call", JSONObject().put("name", name).put("arguments", args), timeoutMs = 300_000)
        val sb = StringBuilder()
        val files = ArrayList<String>()
        val content = r.optJSONArray("content") ?: JSONArray()
        for (i in 0 until content.length()) {
            val c = content.optJSONObject(i) ?: continue
            when (c.optString("type")) {
                "text" -> sb.append(c.optString("text")).append('\n')
                "image", "audio" -> {
                    val mime = c.optString("mimeType", "application/octet-stream")
                    val bytes = runCatching { android.util.Base64.decode(c.optString("data"), android.util.Base64.DEFAULT) }.getOrNull()
                    if (bytes != null) {
                        val path = saveBinary(bytes, extFor(mime))
                        files += path
                        sb.append("[").append(c.optString("type")).append(" ").append(mime).append(", saved to ").append(path).append("]\n")
                    }
                }
                "resource" -> {
                    val res = c.optJSONObject("resource")
                    if (res != null) {
                        sb.append("[resource ").append(res.optString("uri")).append("]\n")
                        if (res.has("text")) {
                            sb.append(res.optString("text")).append('\n')
                        } else if (res.has("blob")) {
                            val bytes = runCatching { android.util.Base64.decode(res.optString("blob"), android.util.Base64.DEFAULT) }.getOrNull()
                            if (bytes != null) {
                                val path = saveBinary(bytes, extFor(res.optString("mimeType")))
                                files += path
                                sb.append("(saved to ").append(path).append(")\n")
                            }
                        }
                    }
                }
                "resource_link" -> sb.append("[link] ").append(c.optString("name")).append(": ").append(c.optString("uri")).append('\n')
                else -> sb.append(c.toString()).append('\n')
            }
        }
        r.optJSONObject("structuredContent")?.let { sc ->
            if (sb.isBlank()) sb.append(sc.toString(2)) else sb.append("\nstructuredContent: ").append(sc.toString())
        }
        return McpCallResult(sb.toString().trim().ifEmpty { "(no content)" }, r.optBoolean("isError", false), files)
    }

    /** Ends the session on the server (best effort). */
    suspend fun close() {
        val sid = sessionId ?: return
        runCatching { Net.request("DELETE", url, headers() + ("Mcp-Session-Id" to sid), timeoutMs = 5000, maxBytes = 1024) }
        sessionId = null
        ready = false
    }

    private suspend fun ensureInit() {
        if (ready) return
        initLock.withLock {
            if (ready) return
            sessionId = null
            protocol = PROTOCOL
            val r = rpc("initialize", initParams(), initializing = true)
            protocol = r.optString("protocolVersion").ifBlank { PROTOCOL }
            serverName = r.optJSONObject("serverInfo")?.optString("name").orEmpty()
            instructions = r.optString("instructions")
            notify("notifications/initialized")
            ready = true
        }
    }

    private suspend fun notify(method: String) {
        val body = JSONObject().put("jsonrpc", "2.0").put("method", method)
        runCatching { Net.request("POST", url, requestHeaders(), body.toString().toByteArray(), timeoutMs = 20_000, maxBytes = 64 * 1024) }
    }

    private suspend fun requestHeaders(): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Content-Type"] = "application/json"
        h["Accept"] = "application/json, text/event-stream"
        h["MCP-Protocol-Version"] = protocol
        sessionId?.let { h["Mcp-Session-Id"] = it }
        h.putAll(headers())
        return h
    }

    /** One JSON-RPC request; returns its result or throws with the server's error. */
    private suspend fun rpc(method: String, params: JSONObject, timeoutMs: Int = 120_000, initializing: Boolean = false, retried: Boolean = false): JSONObject {
        val id = ids.getAndIncrement()
        val body = JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params)
        val hdrs = requestHeaders()
        val conn = Net.open(url, "POST", hdrs, timeoutMs)
        val outcome: Any = Net.cancellable(conn) {
            val bytes = body.toString().toByteArray()
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (initializing) conn.getHeaderField("Mcp-Session-Id")?.let { sessionId = it }
            if (code == 401 || code == 403) {
                val www = conn.getHeaderField("WWW-Authenticate")
                val text = conn.errorStream?.use { Net.readLimited(it, 8 * 1024).first.toString(Charsets.UTF_8) }.orEmpty()
                if (code == 401 || www?.contains("invalid_token") == true) {
                    return@cancellable McpAuthException("The server needs you to sign in again (HTTP $code). ${text.take(200)}".trim(), www)
                }
                return@cancellable McpException("HTTP $code: ${text.take(400)}")
            }
            if (code == 404 && sessionId != null && !initializing) return@cancellable SessionGone
            if (code >= 400) {
                val text = conn.errorStream?.use { Net.readLimited(it, 16 * 1024).first.toString(Charsets.UTF_8) }.orEmpty()
                return@cancellable McpException("HTTP $code from the MCP server: ${text.take(500)}")
            }
            val type = conn.contentType.orEmpty().lowercase()
            if (type.contains("text/event-stream")) {
                readSse(conn.inputStream, id)
            } else {
                val text = conn.inputStream.use { Net.readLimited(it, Net.MAX_BODY).first.toString(Charsets.UTF_8) }
                if (text.isBlank()) McpException("Empty answer from the MCP server.") else matchResponse(text, id)
            }
        }
        return when (outcome) {
            is JSONObject -> outcome
            is McpAuthException -> {
                ready = false
                throw outcome
            }
            SessionGone -> {
                ready = false
                if (retried) throw McpException("The MCP server keeps dropping the session.")
                ensureInit()
                rpc(method, params, timeoutMs, initializing = false, retried = true)
            }
            is Exception -> throw outcome
            else -> throw McpException("Unexpected answer from the MCP server.")
        }
    }

    private object SessionGone

    /** Reads SSE events until the response to [id] arrives. Other messages (notifications) are skipped. */
    private fun readSse(input: java.io.InputStream, id: Int): Any {
        input.bufferedReader().use { reader ->
            val data = StringBuilder()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) {
                    if (data.isNotEmpty()) {
                        val hit = runCatching { matchResponse(data.toString(), id) }.getOrNull()
                        data.setLength(0)
                        if (hit is JSONObject || hit is McpException) return hit
                    }
                    continue
                }
                if (line.startsWith("data:")) {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.substring(5).trimStart())
                }
            }
            if (data.isNotEmpty()) {
                val hit = runCatching { matchResponse(data.toString(), id) }.getOrNull()
                if (hit is JSONObject || hit is McpException) return hit
            }
        }
        return McpException("The MCP server closed the stream without answering.")
    }

    /** The result for [id] from a JSON message or batch; null-like marker when it isn't ours. */
    private fun matchResponse(text: String, id: Int): Any {
        val t = text.trim()
        val messages: List<JSONObject> = if (t.startsWith("[")) {
            val a = JSONArray(t)
            List(a.length()) { a.getJSONObject(it) }
        } else {
            listOf(JSONObject(t))
        }
        for (m in messages) {
            if (!m.has("id") || m.has("method")) continue
            if (m.optInt("id", -1) != id && m.optString("id") != id.toString()) continue
            m.optJSONObject("error")?.let { e ->
                return McpException("MCP error ${e.optInt("code")}: ${e.optString("message")}" + (e.opt("data")?.let { " ($it)" } ?: ""))
            }
            return m.optJSONObject("result") ?: JSONObject()
        }
        return NotOurs
    }

    private object NotOurs

    private fun extFor(mime: String): String = when {
        mime.contains("png") -> "png"
        mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
        mime.contains("webp") -> "webp"
        mime.contains("gif") -> "gif"
        mime.contains("svg") -> "svg"
        mime.contains("pdf") -> "pdf"
        mime.contains("mpeg") || mime.contains("mp3") -> "mp3"
        mime.contains("wav") -> "wav"
        mime.contains("json") -> "json"
        mime.startsWith("text/") -> "txt"
        else -> "bin"
    }

    companion object {
        const val PROTOCOL = "2025-06-18"

        fun initParams(): JSONObject = JSONObject()
            .put("protocolVersion", PROTOCOL)
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "Aurora").put("version", BuildConfig.VERSION_NAME))
    }
}
