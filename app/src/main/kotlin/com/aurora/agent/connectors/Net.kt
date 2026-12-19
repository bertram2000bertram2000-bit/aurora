package com.aurora.agent.connectors

import com.aurora.agent.provider.USER_AGENT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.net.URLEncoder

/** A finished HTTP exchange. Header names are lower-case. */
class NetResponse(
    val code: Int,
    val headers: Map<String, List<String>>,
    val body: ByteArray,
    val url: String,
    val truncated: Boolean,
) {
    fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
    val contentType: String get() = header("content-type").orEmpty().lowercase()
    fun text(): String {
        val cs = Regex("charset=([\\w-]+)").find(contentType)?.groupValues?.get(1)
            ?.let { runCatching { charset(it) }.getOrNull() } ?: Charsets.UTF_8
        return String(body, cs)
    }
}

class NetException(message: String) : Exception(message)

/** Small HTTP client for connectors, OAuth and MCP: cancellable, no automatic redirects. */
internal object Net {
    const val MAX_BODY = 25 * 1024 * 1024

    /** Tor's SOCKS proxy when tor runs on the phone (Termux tor: 127.0.0.1:9050). */
    private val torProxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("127.0.0.1", 9050))

    /** True when something answers on 127.0.0.1:9050, i.e. a Tor SOCKS proxy is up. */
    fun torAvailable(): Boolean = runCatching {
        java.net.Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", 9050), 400)
            true
        }
    }.getOrDefault(false)

    fun open(url: String, method: String, headers: Map<String, String>, timeoutMs: Int = 60_000, proxy: Proxy? = null): HttpURLConnection {
        val conn = (if (proxy != null) URL(url).openConnection(proxy) else URL(url).openConnection()) as HttpURLConnection
        conn.connectTimeout = minOf(20_000, timeoutMs)
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        setMethod(conn, method)
        conn.setRequestProperty("User-Agent", USER_AGENT)
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return conn
    }

    /** PATCH and friends: Android's HttpURLConnection accepts PATCH; others fall back to an override header. */
    private fun setMethod(conn: HttpURLConnection, method: String) {
        try {
            conn.requestMethod = method
        } catch (e: ProtocolException) {
            conn.requestMethod = "POST"
            conn.setRequestProperty("X-HTTP-Method-Override", method)
        }
    }

    /**
     * Runs blocking connection work so that cancelling the coroutine closes the connection
     * (a blocked read can't be interrupted any other way).
     */
    suspend fun <T> cancellable(conn: HttpURLConnection, block: () -> T): T = coroutineScope {
        val watcher = launch(Dispatchers.IO) {
            try {
                awaitCancellation()
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        try {
            withContext(Dispatchers.IO) { block() }
        } finally {
            watcher.cancel()
        }
    }

    suspend fun request(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        timeoutMs: Int = 60_000,
        maxBytes: Int = MAX_BODY,
        viaTor: Boolean = false,
    ): NetResponse {
        val conn = open(url, method, headers, timeoutMs, if (viaTor) torProxy else null)
        return cancellable(conn) {
            if (body != null) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream: InputStream? = if (code >= 400) conn.errorStream else runCatching { conn.inputStream }.getOrNull()
            val (bytes, cut) = stream?.use { readLimited(it, maxBytes) } ?: (ByteArray(0) to false)
            val hdrs = conn.headerFields.orEmpty().filterKeys { it != null }.mapKeys { it.key.lowercase() }
            NetResponse(code, hdrs, bytes, url, cut)
        }
    }

    /** OAuth discovery only needs the challenge headers; never wait for an open-ended SSE body. */
    suspend fun challenge(url: String, body: ByteArray): NetResponse {
        val conn = open(url, "POST", mapOf("Content-Type" to "application/json",
            "Accept" to "application/json, text/event-stream"), timeoutMs = 10_000)
        return cancellable(conn) {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val headers = conn.headerFields.orEmpty().filterKeys { it != null }.mapKeys { it.key.lowercase() }
            NetResponse(code, headers, ByteArray(0), url, false)
        }
    }

    fun readLimited(input: InputStream, max: Int): Pair<ByteArray, Boolean> {
        val buf = ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(chunk)
            if (n < 0) return buf.toByteArray() to false
            if (total + n > max) {
                buf.write(chunk, 0, max - total)
                return buf.toByteArray() to true
            }
            buf.write(chunk, 0, n)
            total += n
        }
    }

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun form(params: List<Pair<String, String>>): String = params.joinToString("&") { (k, v) ->
        URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
    }

    fun hostOf(url: String): String? = runCatching { URI(url).host?.lowercase() }.getOrNull()

    fun originOf(url: String): String? = runCatching {
        val u = URI(url)
        val port = if (u.port > 0) ":" + u.port else ""
        u.scheme + "://" + u.host + port
    }.getOrNull()

    /** True when [host] equals one of [allowed], where "*.example.com" also matches subdomains. */
    fun hostAllowed(host: String, allowed: Collection<String>): Boolean = allowed.any { a ->
        val p = a.lowercase()
        if (p.startsWith("*.")) host.endsWith(p.substring(1)) || host == p.substring(2) else host == p
    }

    fun isRedirect(code: Int) = code in setOf(301, 302, 303, 307, 308)

    /** Parses "a=1&b=2" (for token endpoints that answer form-encoded). */
    fun parseForm(text: String): Map<String, String> = text.split('&').mapNotNull { part ->
        val i = part.indexOf('=')
        if (i <= 0) null else java.net.URLDecoder.decode(part.substring(0, i), "UTF-8") to
            java.net.URLDecoder.decode(part.substring(i + 1), "UTF-8")
    }.toMap()
}
