package com.aurora.agent.provider

import android.content.ContentResolver
import android.net.Uri
import android.util.Base64
import android.util.Base64OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * A failed API call, with a message meant for the user. [retryAfterSec] comes from the
 * provider's Retry-After header when it sends one.
 */
class ApiException(val code: Int?, message: String, val retryAfterSec: Int? = null, val network: Boolean = false) :
    Exception(message) {

    /**
     * Worth trying again: rate limits, overload, server errors, timeouts, dropped connections, and
     * client errors whose text says they're temporary. Never for things waiting can't fix: a bad
     * key, no credits, a used-up subscription quota, an unknown model or a too-long prompt.
     */
    val retryable: Boolean
        get() {
            val text = message.orEmpty().lowercase()
            if (PERMANENT.containsMatchIn(text)) return false
            if (network) return true
            val c = code ?: return TRANSIENT.containsMatchIn(text)
            return c in RETRYABLE_CODES || c >= 500 || (c in 400..499 && c !in FATAL_CODES && TRANSIENT.containsMatchIn(text))
        }

    companion object {
        val RETRYABLE_CODES = setOf(408, 409, 425, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524, 529)
        private val FATAL_CODES = setOf(401, 402, 403, 404, 405, 413)
        private val TRANSIENT = Regex(
            "overload|rate.?limit|too many requests|timeout|timed out|temporar|try again|unavailable|capacity|busy|" +
                "upstream|provider returned error|connection (reset|closed|error)|server error|no details|failed mid-reply",
        )
        private val PERMANENT = Regex(
            "clinepass limit|not subscribed|no access to clinepass|insufficient.?(credits|balance|funds|quota)|" +
                "invalid.{0,12}(api.?key|token)|unauthori[sz]ed|context.{0,20}(length|window)|maximum context|" +
                "too many tokens|prompt is too long|model not found|does not exist|not a valid model",
        )
    }
}

const val USER_AGENT = "aurora-agent/1.9 (Android)"

/**
 * OpenCode's gateways route by conversation: Go refuses requests without a stable session id,
 * and both use it for prompt caching.
 */
internal fun gatewayHeaders(providerId: String, sessionId: String): Map<String, String> =
    if (providerId == "opencode" || providerId == "opencode-go") mapOf("x-opencode-session" to sessionId) else emptyMap()

/**
 * An error the provider reported inside a stream that had started fine. Logged with the raw event,
 * and phrased so the user can tell it apart from a rejected request.
 */
internal fun streamError(tag: String, event: JSONObject, code: Int?): ApiException {
    val reason = Http.errorReason(event.toString())
    val e = ApiException(code, "$tag failed mid-reply: " + (reason ?: "the provider sent an error event with no details"))
    DebugLog.error("stream", "Error event · $tag", listOf("code" to (code?.toString() ?: "none"), "retryable" to e.retryable.toString()), event.toString(2))
    return e
}

/** Reads a JSON string field, treating a missing key or JSON null as absent. */
internal fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key)

/** Payload of an SSE "data:" line, or null for other lines. */
internal fun sseData(line: String): String? =
    if (line.startsWith("data:")) line.substring(5).trim() else null

internal fun anthropicHeaders(providerId: String, key: String?): Map<String, String> {
    val h = HashMap<String, String>()
    h["anthropic-version"] = "2023-06-01"
    if (!key.isNullOrBlank()) {
        h["x-api-key"] = key
        // Gateways such as OpenCode Zen authenticate Anthropic-format calls with a bearer token.
        if (providerId != "anthropic") h["Authorization"] = "Bearer $key"
    }
    return h
}

// ------------------------------------------------------------------ streamed request bodies

sealed interface BlobSource {
    fun open(): InputStream

    class FromUri(private val resolver: ContentResolver, private val uri: Uri) : BlobSource {
        override fun open(): InputStream =
            resolver.openInputStream(uri) ?: throw ApiException(null, "Couldn't open $uri")
    }

    class FromBytes(private val bytes: ByteArray) : BlobSource {
        override fun open(): InputStream = ByteArrayInputStream(bytes)
    }
}

/** A file to be inlined as base64, optionally behind a prefix such as "data:image/png;base64,". */
class Blob(val prefix: String, val source: BlobSource)

/**
 * JSON request body where file contents are streamed in as base64 at write time.
 * The JSON holds placeholder tokens; each is replaced by its file while writing, so a large
 * attachment is never held in memory as one giant string. This is what lets the app skip
 * any size limit of its own.
 */
class JsonBody(private val json: String, private val blobs: Map<String, Blob>) {

    /** The JSON with attachments still as placeholder tokens, for the debug log. */
    val preview: String get() = json

    fun writeTo(out: OutputStream) {
        var last = 0
        for (m in BLOB_TOKEN.findAll(json)) {
            val blob = blobs[m.groupValues[1]] ?: continue
            out.write(json.substring(last, m.range.first).toByteArray(Charsets.UTF_8))
            out.write(blob.prefix.toByteArray(Charsets.UTF_8))
            val b64 = Base64OutputStream(NonClosingStream(out), Base64.NO_WRAP)
            blob.source.open().use { input -> input.copyTo(b64, 64 * 1024) }
            b64.close()
            last = m.range.last + 1
        }
        out.write(json.substring(last).toByteArray(Charsets.UTF_8))
        out.flush()
    }

    companion object {
        private val BLOB_TOKEN = Regex("__BLOB_([A-Za-z0-9]+)__")
        fun token(id: String): String = "__BLOB_${id}__"
    }
}

/** Lets Base64OutputStream flush its padding without closing the connection's stream. */
private class NonClosingStream(target: OutputStream) : FilterOutputStream(target) {
    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
    }

    override fun close() {
        flush()
    }
}

// ------------------------------------------------------------------ HTTP

object Http {
    private fun connect(url: String, method: String, headers: Map<String, String>, readMs: Int = 300_000): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = minOf(30_000, readMs)
        conn.readTimeout = readMs
        conn.setRequestProperty("User-Agent", USER_AGENT)
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return conn
    }

    /** GET with up to 3 automatic retries for rate limits, server errors and dropped connections. */
    suspend fun getJson(url: String, headers: Map<String, String>, retries: Int = 3, readMs: Int = 300_000): JSONObject {
        var attempt = 0
        while (true) {
            try {
                return getJsonOnce(url, headers, readMs)
            } catch (e: ApiException) {
                if (!e.retryable || attempt >= retries) throw e
                kotlinx.coroutines.delay(retryDelayMs(attempt, e.retryAfterSec))
                attempt++
            }
        }
    }

    /** Tests shrink the waits; always 1.0 in the app. */
    @Volatile internal var delayScale = 1.0

    /** 2, 5, 10, 20, 30, 45, then 60 s with a little jitter, or the server's Retry-After (capped at 60 s). */
    fun retryDelayMs(attempt: Int, retryAfterSec: Int?): Long {
        val ms = if (retryAfterSec != null) {
            retryAfterSec.coerceIn(1, 60) * 1000L
        } else {
            val base = when (attempt) {
                0 -> 2_000L
                1 -> 5_000L
                2 -> 10_000L
                3 -> 20_000L
                4 -> 30_000L
                5 -> 45_000L
                else -> 60_000L
            }
            base + (0..750).random()
        }
        return (ms * delayScale).toLong()
    }

    private suspend fun getJsonOnce(url: String, headers: Map<String, String>, readMs: Int = 300_000): JSONObject = withContext(Dispatchers.IO) {
        val conn = connect(url, "GET", headers + ("Accept" to "application/json"), readMs)
        var pooled = false
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw ApiException(code, errorMessage(code, conn), retryAfter(conn))
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trimStart()
            // Read to the end and closed: the connection can serve the next request (no new handshake).
            pooled = true
            if (text.startsWith("[")) JSONObject().put("data", JSONArray(text)) else JSONObject(text)
        } catch (e: ApiException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiException(null, "Network error: ${e.message ?: e.javaClass.simpleName}", network = true)
        } finally {
            if (!pooled) conn.disconnect()
        }
    }

    /** POSTs a JSON body and reads a JSON reply, with the same retries as [getJson]. */
    suspend fun postJson(url: String, headers: Map<String, String>, body: JSONObject, retries: Int = 2, readMs: Int = 300_000): JSONObject {
        var attempt = 0
        while (true) {
            try {
                return withContext(Dispatchers.IO) {
                    val conn = connect(url, "POST", headers + ("Accept" to "application/json") + ("Content-Type" to "application/json"), readMs)
                    var pooled = false
                    try {
                        conn.doOutput = true
                        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                        val code = conn.responseCode
                        if (code !in 200..299) throw ApiException(code, errorMessage(code, conn), retryAfter(conn))
                        val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        pooled = true
                        JSONObject(text.ifBlank { "{}" })
                    } catch (e: ApiException) {
                        throw e
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        throw ApiException(null, "Network error: ${e.message ?: e.javaClass.simpleName}", network = true)
                    } finally {
                        if (!pooled) conn.disconnect()
                    }
                }
            } catch (e: ApiException) {
                if (!e.retryable || attempt >= retries) throw e
                kotlinx.coroutines.delay(retryDelayMs(attempt, e.retryAfterSec))
                attempt++
            }
        }
    }

    private fun retryAfter(conn: HttpURLConnection): Int? =
        conn.getHeaderField("Retry-After")?.trim()?.toIntOrNull()

    /**
     * POSTs [body] and emits the response line by line. Cancelling the collector disconnects
     * the socket immediately, which is what makes Stop and steering-interrupts instant.
     *
     * Every request is written to the [DebugLog]: status, timings, request ids, and on failure
     * the provider's raw error and the request body. [tag] names the provider and model there.
     */
    fun postSse(url: String, headers: Map<String, String>, body: JsonBody, tag: String = ""): Flow<String> = callbackFlow {
        val started = System.currentTimeMillis()
        val conn = connect(
            url, "POST",
            headers + mapOf("Content-Type" to "application/json", "Accept" to "text/event-stream"),
        )
        conn.doOutput = true
        conn.setChunkedStreamingMode(64 * 1024)
        val tail = ArrayDeque<String>()
        var lines = 0
        var chars = 0L
        var firstByteMs = -1L
        var code = -1
        // Set once the reply was read to its end: the connection then goes back to the pool and the next request
        // (the next step of the same run, usually seconds later) skips the TCP and TLS handshakes.
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val worker = launch(Dispatchers.IO) {
            try {
                conn.outputStream.use { body.writeTo(it) }
                code = conn.responseCode
                firstByteMs = System.currentTimeMillis() - started
                RateLimits.record(url, conn)
                if (code !in 200..299) {
                    val raw = readError(conn)
                    val e = ApiException(code, describeError(code, raw, conn, url, tag), retryAfter(conn))
                    DebugLog.error(
                        "http", "HTTP $code · ${tag.ifBlank { hostOf(url) }}",
                        requestFields(url, tag, code, started, conn) + listOf("retryable" to e.retryable.toString()),
                        "Response body:\n" + raw.ifBlank { "(empty)" } + "\n\nRequest body:\n" + body.preview,
                    )
                    throw e
                }
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        lines++
                        chars += line.length
                        if (line.isNotBlank()) {
                            tail.addLast(line.take(2000))
                            if (tail.size > 8) tail.removeFirst()
                        }
                        send(line)
                    }
                }
                finished.set(true)
                DebugLog.info(
                    "http", "HTTP $code · ${tag.ifBlank { hostOf(url) }}",
                    requestFields(url, tag, code, started, conn) + listOf(
                        "first byte" to "${firstByteMs} ms",
                        "stream" to "$lines lines, ${chars / 1024} KB",
                    ),
                    "Last stream lines:\n" + tail.joinToString("\n"),
                )
                close()
            } catch (e: CancellationException) {
                DebugLog.info(
                    "http", "Cancelled · ${tag.ifBlank { hostOf(url) }}",
                    listOf("url" to url, "after" to "${System.currentTimeMillis() - started} ms", "status" to code.toString()),
                )
                throw e
            } catch (e: ApiException) {
                close(e)
            } catch (e: Exception) {
                val what = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
                val phase = when {
                    code < 0 -> "before a response arrived"
                    lines == 0 -> "before any data arrived"
                    else -> "after $lines lines of the reply"
                }
                DebugLog.error(
                    "http", "Connection failed · ${tag.ifBlank { hostOf(url) }}",
                    listOf("url" to url, "phase" to phase, "after" to "${System.currentTimeMillis() - started} ms", "error" to what),
                    "Last stream lines:\n" + tail.joinToString("\n") + "\n\n" + e.stackTraceToString().take(4000),
                )
                close(ApiException(null, "Connection to ${hostOf(url)} failed $phase ($what).", network = true))
            }
        }
        awaitClose {
            worker.cancel()
            // disconnect() closes the socket for good; only do it when the reply was cut off, failed or cancelled.
            if (!finished.get()) conn.disconnect()
        }
    }

    private val warmed = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * A tiny request to [baseUrl]'s server that leaves a ready connection in the pool. Its answer (often 404) doesn't
     * matter; failures are ignored. Skipped when the same server was warmed in the last minute.
     */
    fun warm(baseUrl: String) {
        val host = runCatching { URL(baseUrl).let { it.protocol + "://" + it.host + (if (it.port > 0) ":${it.port}" else "") } }.getOrNull() ?: return
        if (!host.startsWith("https://") && !host.startsWith("http://")) return
        val now = System.currentTimeMillis()
        val last = warmed[host]
        if (last != null && now - last < 60_000) return
        warmed[host] = now
        runCatching {
            val conn = connect("$host/", "HEAD", emptyMap(), 10_000)
            try {
                conn.responseCode
                runCatching { (if (conn.responseCode < 400) conn.inputStream else conn.errorStream)?.use { it.readBytes() } }
            } catch (e: Exception) {
                conn.disconnect()
            }
        }
    }

    private fun hostOf(url: String): String = runCatching { URL(url).host }.getOrDefault(url)

    /** Ids providers attach to a response; quoting one lets their support find the request. */
    private val REQUEST_ID_HEADERS = listOf(
        "x-request-id", "request-id", "x-amzn-requestid", "cf-ray", "x-opencode-request-id", "x-openrouter-request-id",
        "openai-processing-ms", "x-ratelimit-remaining-requests", "x-ratelimit-remaining-tokens", "retry-after",
    )

    private fun requestFields(url: String, tag: String, code: Int, started: Long, conn: HttpURLConnection): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        if (tag.isNotBlank()) out += "model" to tag
        out += "url" to url
        out += "status" to "$code ${conn.responseMessage.orEmpty()}".trim()
        out += "time" to "${System.currentTimeMillis() - started} ms"
        conn.contentType?.let { out += "content-type" to it }
        REQUEST_ID_HEADERS.forEach { h -> conn.getHeaderField(h)?.let { out += h to it } }
        return out
    }

    private fun readError(conn: HttpURLConnection): String =
        runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()

    private fun errorMessage(code: Int, conn: HttpURLConnection): String =
        describeError(code, readError(conn), conn, conn.url?.toString().orEmpty(), "")

    /**
     * Turns an error response into one readable line: what failed, where, the provider's own
     * reason (from JSON, or from an SSE "event: error" body), what to do about it, and the request
     * id. Never just dumps the raw body.
     */
    internal fun describeError(code: Int, raw: String, conn: HttpURLConnection?, url: String, tag: String): String {
        val reason = errorReason(raw)
        val where = tag.ifBlank { hostOf(url) }
        val hint = when (code) {
            400 -> if (reason == null) "The provider rejected the request without saying why; usually a temporary upstream failure. " else ""
            401 -> "The API key was rejected. Check it in Settings. "
            402 -> "Out of credits or no active plan. "
            403 -> "The key isn't allowed to use this model or endpoint. "
            404 -> "Wrong base URL, or this model id doesn't exist here. "
            408, 504, 524 -> "The provider timed out. "
            413 -> "The request is too large (long chat or big attachment). "
            429 -> "Rate limited or out of quota. "
            500, 502, 503 -> "The provider had an internal error. "
            529 -> "The provider is overloaded. "
            else -> ""
        }
        val requestId = conn?.let { c ->
            listOf("x-request-id", "request-id", "x-opencode-request-id", "cf-ray").firstNotNullOfOrNull { c.getHeaderField(it) }
        }
        val detail = reason ?: if (raw.isBlank()) "no details" else "no details (body: ${raw.replace(Regex("\\s+"), " ").take(160)})"
        return buildString {
            append("HTTP ").append(code).append(" from ").append(where).append(": ").append(hint).append(detail.trim())
            if (!requestId.isNullOrBlank()) append(" [request ").append(requestId).append("]")
        }
    }

    /** The provider's error text from a JSON body or an SSE error event, or null when it gave none. */
    internal fun errorReason(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val candidates = ArrayList<String>()
        if (text.startsWith("{") || text.startsWith("[")) candidates += text
        text.lineSequence().mapNotNull { sseData(it.trim()) }.filter { it.isNotEmpty() && it != "[DONE]" }.forEach { candidates += it }
        for (c in candidates) {
            val msg = runCatching { messageOf(JSONObject(c)) }.getOrNull()
            if (!msg.isNullOrBlank()) return msg.take(600)
        }
        if (candidates.isNotEmpty()) return null
        // Plain text or an HTML error page: keep the readable part.
        val plain = text.replace(Regex("(?s)<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
        return plain.takeIf { it.isNotEmpty() }?.take(300)
    }

    private fun messageOf(o: JSONObject): String? {
        val e = o.opt("error")
        val parts = ArrayList<String>()
        when (e) {
            is JSONObject -> {
                e.str("message")?.let { parts += it }
                e.str("type")?.takeIf { t -> parts.none { it.contains(t) } }?.let { parts += "($it)" }
                e.str("code")?.takeIf { c -> c != "null" && parts.none { it.contains(c) } }?.let { parts += "[$it]" }
                e.optJSONObject("metadata")?.str("raw")?.let { parts += "— upstream: " + it.take(300) }
                e.optJSONObject("metadata")?.str("provider_name")?.let { parts += "(via $it)" }
            }
            is String -> parts += e
        }
        if (parts.isEmpty()) o.str("message")?.let { parts += it }
        if (parts.isEmpty()) o.str("detail")?.let { parts += it }
        return parts.joinToString(" ").trim().ifEmpty { null }
    }
}
