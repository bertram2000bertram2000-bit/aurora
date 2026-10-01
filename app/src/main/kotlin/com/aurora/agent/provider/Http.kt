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

    /** Worth trying again: rate limits, overload, server errors, timeouts and dropped connections. */
    val retryable: Boolean
        get() = network || code in RETRYABLE_CODES

    companion object {
        val RETRYABLE_CODES = setOf(408, 409, 425, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524, 529)
    }
}

const val USER_AGENT = "aurora-agent/1.3 (Android)"

/**
 * OpenCode's gateways route by conversation: Go refuses requests without a stable session id,
 * and both use it for prompt caching.
 */
internal fun gatewayHeaders(providerId: String, sessionId: String): Map<String, String> =
    if (providerId == "opencode" || providerId == "opencode-go") mapOf("x-opencode-session" to sessionId) else emptyMap()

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
    private fun connect(url: String, method: String, headers: Map<String, String>): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 30_000
        conn.readTimeout = 300_000
        conn.setRequestProperty("User-Agent", USER_AGENT)
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return conn
    }

    /** GET with up to 3 automatic retries for rate limits, server errors and dropped connections. */
    suspend fun getJson(url: String, headers: Map<String, String>): JSONObject {
        var attempt = 0
        while (true) {
            try {
                return getJsonOnce(url, headers)
            } catch (e: ApiException) {
                if (!e.retryable || attempt >= 3) throw e
                kotlinx.coroutines.delay(retryDelayMs(attempt, e.retryAfterSec))
                attempt++
            }
        }
    }

    /** 2 s, 5 s, 10 s with a little jitter, or the server's Retry-After (capped at 60 s). */
    fun retryDelayMs(attempt: Int, retryAfterSec: Int?): Long {
        retryAfterSec?.let { return (it.coerceIn(1, 60) * 1000L) }
        val base = when (attempt) {
            0 -> 2_000L
            1 -> 5_000L
            else -> 10_000L
        }
        return base + (0..750).random()
    }

    private suspend fun getJsonOnce(url: String, headers: Map<String, String>): JSONObject = withContext(Dispatchers.IO) {
        val conn = connect(url, "GET", headers + ("Accept" to "application/json"))
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw ApiException(code, errorMessage(code, conn), retryAfter(conn))
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trimStart()
            if (text.startsWith("[")) JSONObject().put("data", JSONArray(text)) else JSONObject(text)
        } catch (e: ApiException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiException(null, "Network error: ${e.message ?: e.javaClass.simpleName}", network = true)
        } finally {
            conn.disconnect()
        }
    }

    private fun retryAfter(conn: HttpURLConnection): Int? =
        conn.getHeaderField("Retry-After")?.trim()?.toIntOrNull()

    /**
     * POSTs [body] and emits the response line by line. Cancelling the collector disconnects
     * the socket immediately, which is what makes Stop and steering-interrupts instant.
     */
    fun postSse(url: String, headers: Map<String, String>, body: JsonBody): Flow<String> = callbackFlow {
        val conn = connect(
            url, "POST",
            headers + mapOf("Content-Type" to "application/json", "Accept" to "text/event-stream"),
        )
        conn.doOutput = true
        conn.setChunkedStreamingMode(64 * 1024)
        val worker = launch(Dispatchers.IO) {
            try {
                conn.outputStream.use { body.writeTo(it) }
                val code = conn.responseCode
                if (code !in 200..299) throw ApiException(code, errorMessage(code, conn), retryAfter(conn))
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        send(line)
                    }
                }
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                close(e)
            } catch (e: Exception) {
                close(ApiException(null, "Network error: ${e.message ?: e.javaClass.simpleName}", network = true))
            }
        }
        awaitClose {
            worker.cancel()
            conn.disconnect()
        }
    }

    private fun errorMessage(code: Int, conn: HttpURLConnection): String {
        val raw = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
        val parsed: String? = runCatching {
            val o = JSONObject(raw)
            when (val e = o.opt("error")) {
                is JSONObject -> e.str("message") ?: e.toString()
                is String -> e
                else -> o.str("message")
            }
        }.getOrNull()
        val detail = (parsed ?: raw.ifBlank { conn.responseMessage.orEmpty() }).take(500)
        val hint = when (code) {
            401, 403 -> "Check the API key. "
            404 -> "Wrong base URL or model id. "
            402 -> "Out of credits. "
            429 -> "Rate limited or out of quota. "
            else -> ""
        }
        return "HTTP $code: $hint$detail"
    }
}
