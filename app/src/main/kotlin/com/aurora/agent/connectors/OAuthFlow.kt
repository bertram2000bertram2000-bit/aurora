package com.aurora.agent.connectors

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import com.aurora.agent.provider.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * OAuth 2 authorization code flow with PKCE. The browser comes back to a tiny one-shot server on
 * the phone's loopback address (port [PORT]), so no app link or verified domain is needed. Works
 * with the user's own app registration (Google desktop client, Microsoft public client, GitHub,
 * Spotify…) and with MCP servers that support discovery and dynamic client registration.
 */
object OAuthFlow {
    const val PORT = 47863
    const val PATH = "/callback"
    private const val WAIT_MS = 2 * 60_000L

    /** One sign-in at a time: they share the loopback port. */
    private val lock = Mutex()
    private val random = SecureRandom()

    class Endpoints(
        val authorize: String,
        val token: String,
        val register: String?,
        val scopes: List<String>,
        /** MCP: the server URL, sent as the RFC 8707 resource parameter. */
        val resource: String?,
    )

    /** Signs in and stores the tokens. Returns a short message for the user. */
    suspend fun signIn(context: Context, store: ConnectorStore, instanceId: String, serverUrl: String?,
        onStage: (String) -> Unit = {}, onBrowserReady: (String) -> Unit = {}): String {
        if (!lock.tryLock()) throw NetException("Another browser sign-in is active. Cancel it before starting a new one.")
        try {
        val inst = store.get(instanceId) ?: throw NetException("The connector was removed.")
        val spec = store.auth(inst).oauth ?: throw NetException("This sign-in option doesn't use OAuth.")
        val redirect = spec.redirectUri()

        val endpoints: Endpoints
        val clientId: String
        val clientSecret: String?
        if (spec.discover) {
            val url = serverUrl ?: throw NetException("No server URL.")
            onStage("Finding sign-in server… (30 second limit)")
            endpoints = withTimeout(30_000) { discover(url) }
            val savedId = store.secret(inst.id, "client_id")
            if (savedId.isNullOrBlank() || store.secret(inst.id, "client_registration_url") != endpoints.register ||
                store.secret(inst.id, "resource") != endpoints.resource) {
                val reg = endpoints.register
                    ?: throw NetException("The server doesn't support automatic registration. Add it as a custom connector with a token instead.")
                onStage("Registering Aurora… (15 second limit)")
                val (id, secret) = withTimeout(15_000) { registerClient(reg, redirect, endpoints.scopes) }
                currentCoroutineContext().ensureActive()
                store.setSecret(inst.id, "client_id", id)
                store.setSecret(inst.id, "client_secret", secret)
                store.setSecret(inst.id, "client_registration_url", reg)
                clientId = id
                clientSecret = secret
            } else {
                clientId = savedId
                clientSecret = store.secret(inst.id, "client_secret")
            }
            store.setSecret(inst.id, "resource", endpoints.resource)
        } else {
            endpoints = Endpoints(spec.authorizeUrl, spec.tokenUrl, null, spec.scopes, null)
            val (id, secret) = store.oauthClient(inst)
            clientId = id?.takeIf { it.isNotBlank() } ?: throw NetException("Enter the client ID first.")
            clientSecret = secret?.takeIf { it.isNotBlank() }
        }
        store.setSecret(inst.id, "token_url", endpoints.token)

        val verifier = randomString(64)
        val challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        val state = randomString(24)
        val params = ArrayList<Pair<String, String>>()
        params += "response_type" to "code"
        params += "client_id" to clientId
        params += "redirect_uri" to redirect
        if (endpoints.scopes.isNotEmpty()) params += "scope" to endpoints.scopes.joinToString(spec.scopeSeparator)
        params += "state" to state
        params += "code_challenge" to challenge
        params += "code_challenge_method" to "S256"
        endpoints.resource?.let { params += "resource" to it }
        spec.extraParams.forEach { (k, v) -> params += k to v }
        val authUrl = endpoints.authorize + (if (endpoints.authorize.contains('?')) "&" else "?") + Net.form(params)

        val code = withContext(Dispatchers.IO) {
            ServerSocket().use { server ->
                server.reuseAddress = true
                server.bind(InetSocketAddress(PORT), 8)
                server.soTimeout = 1000
                // The server is listening before the browser opens, so a fast redirect can't miss it.
                withContext(Dispatchers.Main) {
                    onBrowserReady(authUrl)
                    onStage("Waiting for browser sign-in… (2 minute limit; Cancel is available)")
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                awaitCode(server, state)
            }
        }

        val form = ArrayList<Pair<String, String>>()
        form += "grant_type" to "authorization_code"
        form += "code" to code
        form += "redirect_uri" to redirect
        form += "code_verifier" to verifier
        endpoints.resource?.let { form += "resource" to it }
        onStage("Finishing sign-in… (20 second limit)")
        val tokens = withTimeout(20_000) { tokenRequest(endpoints.token, form, clientId, clientSecret, spec.basicClientAuth) }
        currentCoroutineContext().ensureActive()
        saveTokens(store, inst.id, tokens, keepRefresh = null)
        return "Signed in."
        } finally { lock.unlock() }
    }

    /** Gets a new access token with the refresh token. Returns false when there is none or it was rejected. */
    suspend fun refresh(store: ConnectorStore, instanceId: String): Boolean {
        val inst = store.get(instanceId) ?: return false
        val spec = store.auth(inst).oauth ?: return false
        val refresh = store.secret(inst.id, "refresh_token")?.takeIf { it.isNotBlank() } ?: return false
        val tokenUrl = store.secret(inst.id, "token_url")?.takeIf { it.isNotBlank() } ?: spec.tokenUrl.takeIf { it.isNotBlank() } ?: return false
        val (clientId, clientSecret) = if (spec.discover) {
            store.secret(inst.id, "client_id") to store.secret(inst.id, "client_secret")
        } else {
            store.oauthClient(inst)
        }
        if (clientId.isNullOrBlank()) return false
        val form = ArrayList<Pair<String, String>>()
        form += "grant_type" to "refresh_token"
        form += "refresh_token" to refresh
        store.secret(inst.id, "resource")?.takeIf { it.isNotBlank() }?.let { form += "resource" to it }
        return try {
            val tokens = tokenRequest(tokenUrl, form, clientId, clientSecret?.takeIf { it.isNotBlank() }, spec.basicClientAuth)
            saveTokens(store, inst.id, tokens, keepRefresh = refresh)
            true
        } catch (e: Exception) {
            DebugLog.warn("connector", "Token refresh failed", listOf("connector" to inst.id), e.message)
            false
        }
    }

    /** True when the stored access token expires within a minute. */
    fun expiringSoon(store: ConnectorStore, instanceId: String): Boolean {
        val at = store.secret(instanceId, "expires_at")?.toLongOrNull() ?: return false
        return at - System.currentTimeMillis() < 60_000
    }

    // ---------------------------------------------------------------- loopback server

    private suspend fun awaitCode(server: ServerSocket, state: String): String {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val socket = try {
                server.accept()
            } catch (e: SocketTimeoutException) {
                continue
            }
            socket.use { s ->
                s.soTimeout = 5000
                // Only the phone itself may answer: the port listens on all interfaces for "localhost" redirects.
                if (!s.inetAddress.isLoopbackAddress) return@use
                val line = runCatching { s.getInputStream().bufferedReader().readLine() }.getOrNull().orEmpty()
                val target = line.split(' ').getOrNull(1).orEmpty()
                val path = target.substringBefore('?')
                val query = Net.parseForm(target.substringAfter('?', ""))
                val out = s.getOutputStream()
                if (path != PATH) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    return@use
                }
                val error = query["error"]
                val ok = error == null && query["state"] == state && !query["code"].isNullOrBlank()
                out.write(page(ok, query["error_description"] ?: error))
                out.flush()
                if (error != null) throw NetException("Sign-in was refused: " + (query["error_description"] ?: error))
                if (query["state"] != state) return@use
                return query["code"]!!
            }
        }
        throw NetException("Browser sign-in timed out after 2 minutes. Retry or reset now.")
    }

    private fun page(ok: Boolean, error: String?): ByteArray {
        val title = if (ok) "Connected" else "Sign-in failed"
        val text = if (ok) "You can go back to Aurora now." else ("Aurora couldn't finish signing in. " + (error ?: "")).trim()
        val html = """
            <!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>$title</title><style>
            body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#07040F;color:#F4EEFF;font-family:system-ui,sans-serif}
            .c{text-align:center;padding:32px}h1{font-size:28px;margin:0 0 8px;background:linear-gradient(90deg,#FFA36B,#FF3D9A);-webkit-background-clip:text;color:transparent}
            p{color:#B9ADD6}a{display:inline-block;margin-top:20px;padding:12px 22px;border-radius:999px;background:linear-gradient(90deg,#FF3D9A,#8B5CFF);color:#fff;text-decoration:none}
            </style></head><body><div class="c"><h1>$title</h1><p>${escape(text)}</p><a href="aurora-agent://connected">Open Aurora</a></div></body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${html.size}\r\nConnection: close\r\n\r\n"
        return head.toByteArray() + html
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    // ---------------------------------------------------------------- token endpoint

    private suspend fun tokenRequest(
        url: String,
        params: List<Pair<String, String>>,
        clientId: String,
        clientSecret: String?,
        basic: Boolean,
    ): JSONObject {
        val form = ArrayList(params)
        val headers = HashMap<String, String>()
        headers["Content-Type"] = "application/x-www-form-urlencoded"
        headers["Accept"] = "application/json"
        if (basic) {
            headers["Authorization"] = "Basic " + Base64.encodeToString("$clientId:${clientSecret.orEmpty()}".toByteArray(), Base64.NO_WRAP)
        } else {
            form += "client_id" to clientId
            if (clientSecret != null) form += "client_secret" to clientSecret
        }
        val r = Net.request("POST", url, headers, Net.form(form).toByteArray(), timeoutMs = 30_000)
        val text = r.text()
        val json = runCatching { JSONObject(text) }.getOrNull()
            ?: Net.parseForm(text).takeIf { it.isNotEmpty() }?.let { JSONObject(it as Map<*, *>) }
            ?: throw NetException("The token endpoint answered HTTP ${r.code} with no token.")
        // Withings wraps the answer: {"status":0,"body":{…}}
        val body = json.optJSONObject("body")?.takeIf { it.has("access_token") } ?: json
        if (r.code >= 400 || !body.has("access_token")) {
            val why = body.optString("error_description").ifBlank { body.optString("error") }.ifBlank { text.take(300) }
            throw NetException("Getting the token failed (HTTP ${r.code}): $why")
        }
        return body
    }

    private fun saveTokens(store: ConnectorStore, id: String, t: JSONObject, keepRefresh: String?) {
        store.setSecret(id, "access_token", t.getString("access_token"))
        val refresh = t.optString("refresh_token").ifBlank { keepRefresh.orEmpty() }
        store.setSecret(id, "refresh_token", refresh.ifBlank { null })
        val expiresIn = t.optLong("expires_in", 0L)
        store.setSecret(id, "expires_at", if (expiresIn > 0) (System.currentTimeMillis() + expiresIn * 1000).toString() else null)
    }

    // ---------------------------------------------------------------- MCP discovery

    /**
     * Finds the authorization server of an MCP server: protected resource metadata (from the
     * WWW-Authenticate header of an unauthenticated request, or the well-known path), then the
     * server's metadata, falling back to the default endpoints of the MCP spec.
     */
    suspend fun discover(serverUrl: String): Endpoints {
        val origin = Net.originOf(serverUrl) ?: throw NetException("Bad server URL.")
        val path = runCatching { URI(serverUrl).path.orEmpty() }.getOrDefault("").trimEnd('/')

        var metadataUrl: String? = null
        try {
            val probe = JSONObject().put("jsonrpc", "2.0").put("id", 0).put("method", "initialize")
                .put("params", McpClient.initParams())
            val r = Net.challenge(serverUrl, probe.toString().toByteArray())
            val www = r.header("www-authenticate").orEmpty()
            metadataUrl = Regex("resource_metadata=\"([^\"]+)\"").find(www)?.groupValues?.get(1)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { /* try well-known metadata */ }
        val candidates = listOfNotNull(
            metadataUrl,
            if (path.isNotEmpty()) "$origin/.well-known/oauth-protected-resource$path" else null,
            "$origin/.well-known/oauth-protected-resource",
        )
        var prm: JSONObject? = null
        for (c in candidates) {
            prm = getJson(c)
            if (prm != null) break
        }
        val issuer = prm?.optJSONArray("authorization_servers")?.optString(0)?.takeIf { it.isNotBlank() } ?: origin
        val prmScopes = strings(prm?.optJSONArray("scopes_supported"))
        val resource = prm?.optString("resource")?.takeIf { it.isNotBlank() } ?: serverUrl

        val issuerOrigin = Net.originOf(issuer) ?: origin
        val issuerPath = runCatching { URI(issuer).path.orEmpty() }.getOrDefault("").trimEnd('/')
        val asCandidates = if (issuerPath.isNotEmpty()) {
            listOf(
                "$issuerOrigin/.well-known/oauth-authorization-server$issuerPath",
                "$issuerOrigin/.well-known/openid-configuration$issuerPath",
                "$issuerOrigin$issuerPath/.well-known/openid-configuration",
            )
        } else {
            listOf("$issuerOrigin/.well-known/oauth-authorization-server", "$issuerOrigin/.well-known/openid-configuration")
        }
        var meta: JSONObject? = null
        for (c in asCandidates) {
            meta = getJson(c)?.takeIf { it.has("authorization_endpoint") }
            if (meta != null) break
        }
        val scopes = prmScopes.ifEmpty { emptyList() }
        return if (meta != null) {
            Endpoints(
                authorize = meta.getString("authorization_endpoint"),
                token = meta.optString("token_endpoint").ifBlank { "$issuerOrigin/token" },
                register = meta.optString("registration_endpoint").ifBlank { null },
                scopes = scopes.ifEmpty { strings(meta.optJSONArray("scopes_supported")) },
                resource = resource,
            )
        } else {
            Endpoints("$issuerOrigin/authorize", "$issuerOrigin/token", "$issuerOrigin/register", scopes, resource)
        }
    }

    private suspend fun registerClient(url: String, redirect: String, scopes: List<String>): Pair<String, String?> {
        val body = JSONObject()
            .put("client_name", "Aurora (Android)")
            .put("redirect_uris", JSONArray().put(redirect))
            .put("grant_types", JSONArray().put("authorization_code").put("refresh_token"))
            .put("response_types", JSONArray().put("code"))
            .put("token_endpoint_auth_method", "none")
        if (scopes.isNotEmpty()) body.put("scope", scopes.joinToString(" "))
        val r = Net.request(
            "POST", url, mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
            body.toString().toByteArray(), timeoutMs = 15_000,
        )
        val o = runCatching { JSONObject(r.text()) }.getOrNull()
        val id = o?.optString("client_id").orEmpty()
        if (r.code >= 400 || id.isBlank()) throw NetException("Registering Aurora with the server failed (HTTP ${r.code}): ${r.text().take(300)}")
        return id to o?.optString("client_secret")?.takeIf { it.isNotBlank() }
    }

    private suspend fun getJson(url: String): JSONObject? {
        var target = url
        try {
            repeat(4) {
                currentCoroutineContext().ensureActive()
                if (URI(target).scheme != "https") return null
                val r = Net.request("GET", target, mapOf("Accept" to "application/json"), timeoutMs = 8_000, maxBytes = 512 * 1024)
                if (r.code in 200..299) return JSONObject(r.text())
                if (!Net.isRedirect(r.code)) return null
                val location = r.header("location") ?: return null
                target = URI(target).resolve(location).toString()
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        return null
    }

    private fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else List(a.length()) { a.optString(it) }.filter { it.isNotBlank() }

    private fun randomString(n: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        return buildString(n) { repeat(n) { append(chars[random.nextInt(chars.length)]) } }
    }
}
