package com.aurora.agent.connectors

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Connectors link the agent to outside services. Two kinds:
 * - REST: a web API with a fixed base URL. The agent sends requests through connector_request;
 *   Aurora adds the credentials and refuses any host that isn't the connector's own.
 * - MCP: a remote Model Context Protocol server (Streamable HTTP). Its tools are listed with
 *   connector_actions and run with connector_call.
 */
enum class ConnectorKind { REST, MCP }

enum class Category(val label: String) {
    DEV("Code & dev"),
    GOOGLE("Google"),
    MICROSOFT("Microsoft"),
    FILES("Files & storage"),
    COMMS("Messaging & email"),
    TASKS("Tasks & projects"),
    NOTES("Notes & knowledge"),
    CALENDAR("Calendar & time"),
    DESIGN("Design & media"),
    DATA("Data & analytics"),
    CLOUD("Cloud & hosting"),
    AI("AI & search"),
    FINANCE("Finance & commerce"),
    CRM("CRM, support & marketing"),
    SOCIAL("Social & publishing"),
    FUN("Music, video & games"),
    HEALTH("Health & fitness"),
    HOME("Smart home"),
    MCP("MCP servers"),
    CUSTOM("Custom"),
}

/**
 * A value the user enters. Secret fields are stored encrypted in the connector vault; the others
 * (an email, a site name, a server address) are stored in plain settings and may appear in URLs.
 */
data class Field(
    val key: String,
    val label: String,
    val hint: String = "",
    val secret: Boolean = true,
    val optional: Boolean = false,
    val default: String = "",
)

/**
 * OAuth 2 with PKCE through a loopback redirect (http://127.0.0.1:47863/callback), which works for
 * Google "Desktop app" clients, Microsoft public clients, GitHub, Spotify, Dropbox and most others.
 * With [discover], everything is found automatically (MCP authorization: protected resource
 * metadata, server metadata, dynamic client registration), so the user only signs in.
 */
data class OAuthSpec(
    val authorizeUrl: String = "",
    val tokenUrl: String = "",
    val scopes: List<String> = emptyList(),
    val extraParams: Map<String, String> = emptyMap(),
    /** Connectors of one provider (google, microsoft) share one client id and secret. */
    val group: String? = null,
    /** Show the client secret field (some providers require it, even for desktop apps). */
    val usesSecret: Boolean = false,
    /** The token endpoint wants the client id and secret as HTTP Basic auth instead of form fields. */
    val basicClientAuth: Boolean = false,
    val discover: Boolean = false,
    /** Host in the redirect URI: "127.0.0.1" by default, "localhost" for providers that require it. */
    val loopbackHost: String = "127.0.0.1",
    val scopeSeparator: String = " ",
    /** Where to create the OAuth app, shown above the client fields. */
    val consoleUrl: String = "",
) {
    fun redirectUri(): String = "http://$loopbackHost:${OAuthFlow.PORT}${OAuthFlow.PATH}"
}

/**
 * One way to sign in. [headers] and [query] are templates: {field} is replaced by the field's
 * value, {basic} by base64(basicUser + ":" + basicPass) (each a template too).
 */
data class AuthSpec(
    val label: String,
    val fields: List<Field> = emptyList(),
    val headers: Map<String, String> = emptyMap(),
    val query: Map<String, String> = emptyMap(),
    val basicUser: String = "",
    val basicPass: String = "",
    val oauth: OAuthSpec? = null,
    val setup: String = "",
) {
    val none: Boolean get() = fields.isEmpty() && oauth == null && headers.isEmpty() && query.isEmpty()
}

data class ConnectorDef(
    val id: String,
    val name: String,
    val category: Category,
    /** One or two characters shown in the colored tile. */
    val icon: String,
    val color: Long,
    val tagline: String,
    val description: String,
    val capabilities: List<String>,
    val kind: ConnectorKind,
    /** REST: API root. MCP: server URL. May contain {field} placeholders. */
    val baseUrl: String,
    /** Sign-in choices; the first is the default. Empty means none is needed. */
    val auths: List<AuthSpec> = emptyList(),
    /** Settings that aren't part of signing in, such as a site or server address. */
    val config: List<Field> = emptyList(),
    /** Guidance for the model: key endpoints and conventions. */
    val apiHint: String = "",
    val docsUrl: String = "",
    /** Regexes on the request path: POSTs that only read (search, query). */
    val readPost: List<String> = emptyList(),
    /** Regexes on the request path: GraphQL endpoints (a POST is a read unless it's a mutation). */
    val graphql: List<String> = emptyList(),
    /** Sent with every request, e.g. API version headers. */
    val headers: Map<String, String> = emptyMap(),
    /** Other hosts that may receive this connector's credentials (upload or download hosts). */
    val extraHosts: List<String> = emptyList(),
    /** GET path used by "Test connection". */
    val testPath: String? = null,
    val custom: Boolean = false,
) {
    val isMcp: Boolean get() = kind == ConnectorKind.MCP

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("category", category.name).put("icon", icon).put("color", color)
        .put("tagline", tagline).put("description", description)
        .put("capabilities", JSONArray(capabilities)).put("kind", kind.name).put("baseUrl", baseUrl)
        .put("auths", JSONArray().apply { auths.forEach { put(it.toJson()) } })
        .put("config", fieldsJson(config))
        .put("apiHint", apiHint).put("docsUrl", docsUrl)
        .put("readPost", JSONArray(readPost)).put("graphql", JSONArray(graphql))
        .put("headers", mapJson(headers)).put("extraHosts", JSONArray(extraHosts))
        .put("testPath", testPath ?: JSONObject.NULL)
        .put("custom", custom)

    companion object {
        fun fromJson(o: JSONObject): ConnectorDef = ConnectorDef(
            id = o.getString("id"),
            name = o.getString("name"),
            category = runCatching { Category.valueOf(o.optString("category")) }.getOrDefault(Category.CUSTOM),
            icon = o.optString("icon", "?"),
            color = o.optLong("color", 0xFF8B5CFF),
            tagline = o.optString("tagline"),
            description = o.optString("description"),
            capabilities = strings(o.optJSONArray("capabilities")),
            kind = runCatching { ConnectorKind.valueOf(o.optString("kind")) }.getOrDefault(ConnectorKind.REST),
            baseUrl = o.optString("baseUrl"),
            auths = o.optJSONArray("auths")?.let { a -> List(a.length()) { authFromJson(a.getJSONObject(it)) } }.orEmpty(),
            config = fieldsFromJson(o.optJSONArray("config")),
            apiHint = o.optString("apiHint"),
            docsUrl = o.optString("docsUrl"),
            readPost = strings(o.optJSONArray("readPost")),
            graphql = strings(o.optJSONArray("graphql")),
            headers = mapFromJson(o.optJSONObject("headers")),
            extraHosts = strings(o.optJSONArray("extraHosts")),
            testPath = if (o.isNull("testPath")) null else o.optString("testPath").ifBlank { null },
            custom = o.optBoolean("custom", true),
        )
    }
}

// ------------------------------------------------------------------ templates

/** Field keys a template refers to, e.g. "Bearer {token}" -> [token]. */
internal fun placeholders(template: String): List<String> =
    PLACEHOLDER.findAll(template).map { it.groupValues[1] }.filter { it != "basic" }.toList()

private val PLACEHOLDER = Regex("\\{([a-zA-Z0-9_]+)\\}")

/**
 * Fills {field} placeholders. Returns null when a referenced value is missing or blank, so an
 * optional header or query parameter is simply left out.
 */
internal fun fillTemplate(template: String, values: Map<String, String>, auth: AuthSpec? = null): String? {
    var missing = false
    val out = PLACEHOLDER.replace(template) { m ->
        val key = m.groupValues[1]
        if (key == "basic" && auth != null) {
            val u = fillTemplate(auth.basicUser, values) ?: ""
            val p = fillTemplate(auth.basicPass, values) ?: ""
            if (u.isEmpty() && p.isEmpty()) missing = true
            Base64.encodeToString("$u:$p".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        } else {
            val v = values[key]
            if (v.isNullOrBlank()) {
                missing = true
                ""
            } else {
                v
            }
        }
    }
    return if (missing) null else out
}

// ------------------------------------------------------------------ JSON helpers

private fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else List(a.length()) { a.optString(it) }

private fun mapJson(m: Map<String, String>): JSONObject = JSONObject().apply { m.forEach { (k, v) -> put(k, v) } }

private fun mapFromJson(o: JSONObject?): Map<String, String> =
    o?.keys()?.asSequence()?.associateWith { o.optString(it) }.orEmpty()

private fun fieldsJson(fields: List<Field>): JSONArray = JSONArray().apply {
    fields.forEach { f ->
        put(
            JSONObject().put("key", f.key).put("label", f.label).put("hint", f.hint)
                .put("secret", f.secret).put("optional", f.optional).put("default", f.default),
        )
    }
}

private fun fieldsFromJson(a: JSONArray?): List<Field> = if (a == null) emptyList() else List(a.length()) { i ->
    val o = a.getJSONObject(i)
    Field(
        key = o.getString("key"),
        label = o.optString("label", o.getString("key")),
        hint = o.optString("hint"),
        secret = o.optBoolean("secret", true),
        optional = o.optBoolean("optional", false),
        default = o.optString("default"),
    )
}

private fun AuthSpec.toJson(): JSONObject = JSONObject()
    .put("label", label).put("fields", fieldsJson(fields))
    .put("headers", mapJson(headers)).put("query", mapJson(query))
    .put("basicUser", basicUser).put("basicPass", basicPass).put("setup", setup)
    .put(
        "oauth",
        oauth?.let { o ->
            JSONObject().put("authorizeUrl", o.authorizeUrl).put("tokenUrl", o.tokenUrl)
                .put("scopes", JSONArray(o.scopes)).put("extraParams", mapJson(o.extraParams))
                .put("group", o.group ?: JSONObject.NULL).put("usesSecret", o.usesSecret)
                .put("basicClientAuth", o.basicClientAuth).put("discover", o.discover)
                .put("loopbackHost", o.loopbackHost).put("scopeSeparator", o.scopeSeparator)
                .put("consoleUrl", o.consoleUrl)
        } ?: JSONObject.NULL,
    )

private fun authFromJson(o: JSONObject): AuthSpec = AuthSpec(
    label = o.optString("label", "Sign in"),
    fields = fieldsFromJson(o.optJSONArray("fields")),
    headers = mapFromJson(o.optJSONObject("headers")),
    query = mapFromJson(o.optJSONObject("query")),
    basicUser = o.optString("basicUser"),
    basicPass = o.optString("basicPass"),
    setup = o.optString("setup"),
    oauth = o.optJSONObject("oauth")?.let { j ->
        OAuthSpec(
            authorizeUrl = j.optString("authorizeUrl"),
            tokenUrl = j.optString("tokenUrl"),
            scopes = strings(j.optJSONArray("scopes")),
            extraParams = mapFromJson(j.optJSONObject("extraParams")),
            group = if (j.isNull("group")) null else j.optString("group").ifBlank { null },
            usesSecret = j.optBoolean("usesSecret", false),
            basicClientAuth = j.optBoolean("basicClientAuth", false),
            discover = j.optBoolean("discover", false),
            loopbackHost = j.optString("loopbackHost", "127.0.0.1"),
            scopeSeparator = j.optString("scopeSeparator", " "),
            consoleUrl = j.optString("consoleUrl"),
        )
    },
)
