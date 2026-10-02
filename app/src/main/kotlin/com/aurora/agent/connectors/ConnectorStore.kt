package com.aurora.agent.connectors

import android.content.Context
import com.aurora.agent.data.KeyVault
import com.aurora.agent.model.newId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** What happens when the agent wants to use a connector action. */
enum class Policy(val label: String) {
    ALLOW("Always allow"),
    ASK("Ask first"),
    BLOCK("Blocked"),
}

/** Reads change nothing; writes create or change data; deletes remove it. */
enum class ActionKind(val label: String) { READ("read"), WRITE("write"), DELETE("delete") }

/** One tool of an MCP server, as listed by tools/list. */
data class McpToolInfo(
    val name: String,
    val title: String,
    val description: String,
    /** The tool's input JSON Schema, as text. */
    val schema: String,
    val readOnly: Boolean,
    val destructive: Boolean,
) {
    val kind: ActionKind get() = when {
        readOnly -> ActionKind.READ
        destructive -> ActionKind.DELETE
        else -> ActionKind.WRITE
    }

    fun toJson(): JSONObject = JSONObject().put("name", name).put("title", title).put("description", description)
        .put("schema", schema).put("readOnly", readOnly).put("destructive", destructive)

    companion object {
        fun fromJson(o: JSONObject) = McpToolInfo(
            name = o.getString("name"),
            title = o.optString("title"),
            description = o.optString("description"),
            schema = o.optString("schema", "{}"),
            readOnly = o.optBoolean("readOnly", false),
            destructive = o.optBoolean("destructive", false),
        )
    }
}

/** A connector the user (or the agent, with approval) added. */
data class Installed(
    val id: String,
    val defId: String,
    val label: String,
    val enabled: Boolean = true,
    /** Which of the definition's sign-in options is used. */
    val authIndex: Int = 0,
    /** Values that aren't secret: settings such as a site name, and non-secret sign-in fields. */
    val config: Map<String, String> = emptyMap(),
    /** Replaces the definition's base or server URL (self-hosted servers, moved endpoints). */
    val urlOverride: String = "",
    val readPolicy: Policy = Policy.ALLOW,
    val writePolicy: Policy = Policy.ASK,
    val deletePolicy: Policy = Policy.ASK,
    /** Per action: MCP tool name, or "rest:METHOD" for REST connectors. Wins over the kind policies. */
    val toolPolicies: Map<String, Policy> = emptyMap(),
    /** MCP: the server's tools from the last successful listing. */
    val tools: List<McpToolInfo> = emptyList(),
    val toolsAt: Long = 0L,
    /** Result of the last connection test or sign-in, shown on the detail page. */
    val status: String = "",
    val statusOk: Boolean? = null,
    val installedAt: Long = System.currentTimeMillis(),
    /** "you" or "agent". */
    val installedBy: String = "you",
    /** Set for custom connectors: their definition lives with the instance. */
    val custom: ConnectorDef? = null,
    /**
     * Id of the installed hub connector (Rube, Zapier) this app is reached through. The app itself
     * has no token of its own, so it stays "needs setup" and the AI is told to use the hub's tools.
     */
    val via: String = "",
) {
    fun policyFor(kind: ActionKind): Policy = when (kind) {
        ActionKind.READ -> readPolicy
        ActionKind.WRITE -> writePolicy
        ActionKind.DELETE -> deletePolicy
    }
}

data class ConnectorsState(
    val installed: List<Installed> = emptyList(),
    /** The agent may ask to install connectors (each install still needs the user's approval). */
    val agentCanInstall: Boolean = true,
    /** Permission override: connector actions run without asking (blocked ones stay blocked). */
    val allowAll: Boolean = false,
)

/**
 * Installed connectors and their settings. Secrets (tokens, keys, OAuth tokens, client secrets)
 * are AES-GCM encrypted under an Android Keystore key, like provider API keys, and never leave
 * the app except in requests to the connector's own hosts.
 */
class ConnectorStore(context: Context) {
    private val prefs = context.getSharedPreferences("aurora_connectors", Context.MODE_PRIVATE)
    private val vault = KeyVault(context.getSharedPreferences("aurora_connector_vault", Context.MODE_PRIVATE))

    private val _state = MutableStateFlow(load())
    val state: StateFlow<ConnectorsState> = _state.asStateFlow()

    /** connector_install calls waiting for the user to finish setup: tool call id -> instance id. */
    private val _pendingSetups = MutableStateFlow<Map<String, String>>(emptyMap())
    val pendingSetups: StateFlow<Map<String, String>> = _pendingSetups.asStateFlow()

    fun setPending(toolId: String, instanceId: String?) = _pendingSetups.update {
        if (instanceId == null) it - toolId else it + (toolId to instanceId)
    }

    // ---------------------------------------------------------------- lookups

    fun get(id: String): Installed? = _state.value.installed.firstOrNull { it.id == id }

    fun def(inst: Installed): ConnectorDef? = inst.custom ?: ConnectorCatalog.get(inst.defId)

    fun auth(inst: Installed): AuthSpec {
        val d = def(inst) ?: return NO_AUTH
        return d.auths.getOrNull(inst.authIndex) ?: d.auths.firstOrNull() ?: NO_AUTH
    }

    /** Finds an installed connector by instance id, definition id, or name. */
    fun resolve(query: String): Installed? {
        val q = query.trim()
        val all = _state.value.installed
        all.firstOrNull { it.id == q }?.let { return it }
        all.firstOrNull { it.defId == q }?.let { return it }
        val n = q.lowercase().filter { it.isLetterOrDigit() }
        if (n.isEmpty()) return null
        all.firstOrNull { it.label.lowercase().filter { c -> c.isLetterOrDigit() } == n }?.let { return it }
        ConnectorCatalog.find(q)?.let { d -> all.firstOrNull { it.defId == d.id }?.let { return it } }
        return all.firstOrNull { it.label.lowercase().filter { c -> c.isLetterOrDigit() }.contains(n) }
    }

    // ---------------------------------------------------------------- secrets

    private fun vaultKey(instanceId: String, field: String) = "c:$instanceId:$field"
    private fun groupKey(group: String, field: String) = "g:$group:$field"

    /**
     * Decrypted values kept in memory: every Keystore decryption is a round trip to the system
     * service, and the screens ask for readiness on every frame they redraw. "" means "not set".
     */
    private val plain = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun read(name: String): String? {
        plain[name]?.let { return it.ifEmpty { null } }
        val v = vault.get(name)
        plain[name] = v.orEmpty()
        return v
    }

    private fun write(name: String, value: String?) {
        val v = value?.trim()?.takeIf { it.isNotEmpty() }
        vault.put(name, v)
        plain[name] = v.orEmpty()
    }

    fun secret(instanceId: String, field: String): String? = read(vaultKey(instanceId, field))

    fun hasSecret(instanceId: String, field: String): Boolean = !secret(instanceId, field).isNullOrEmpty()

    fun setSecret(instanceId: String, field: String, value: String?) = write(vaultKey(instanceId, field), value)

    fun groupSecret(group: String, field: String): String? = read(groupKey(group, field))

    fun setGroupSecret(group: String, field: String, value: String?) = write(groupKey(group, field), value)

    /** OAuth client id and secret: shared per provider group, else per connector. */
    fun oauthClient(inst: Installed): Pair<String?, String?> {
        val o = auth(inst).oauth
        val g = o?.group
        return if (g != null) {
            groupSecret(g, "client_id") to groupSecret(g, "client_secret")
        } else {
            secret(inst.id, "client_id") to secret(inst.id, "client_secret")
        }
    }

    fun setOAuthClient(inst: Installed, clientId: String?, clientSecret: String?) {
        val g = auth(inst).oauth?.group
        if (g != null) {
            if (clientId != null) setGroupSecret(g, "client_id", clientId)
            if (clientSecret != null) setGroupSecret(g, "client_secret", clientSecret)
        } else {
            if (clientId != null) setSecret(inst.id, "client_id", clientId)
            if (clientSecret != null) setSecret(inst.id, "client_secret", clientSecret)
        }
    }

    /** Every value a template may use: settings, sign-in fields, OAuth token and client id. */
    fun values(inst: Installed): Map<String, String> {
        val d = def(inst) ?: return emptyMap()
        val a = auth(inst)
        val out = HashMap<String, String>()
        d.config.forEach { f -> if (f.default.isNotEmpty()) out[f.key] = f.default }
        a.fields.forEach { f -> if (!f.secret && f.default.isNotEmpty()) out[f.key] = f.default }
        out.putAll(inst.config.filterValues { it.isNotBlank() })
        a.fields.filter { it.secret }.forEach { f -> secret(inst.id, f.key)?.let { out[f.key] = it } }
        if (a.oauth != null) {
            secret(inst.id, "access_token")?.let { out["access_token"] = it }
            val clientId = if (a.oauth.discover) secret(inst.id, "client_id") else oauthClient(inst).first
            clientId?.let { out["client_id"] = it }
        }
        return out
    }

    /** Secret values of this connector, for masking them in anything shown to the model. */
    fun secretValues(inst: Installed): List<String> {
        val a = auth(inst)
        val keys = a.fields.filter { it.secret }.map { it.key } + OAUTH_KEYS
        return keys.mapNotNull { secret(inst.id, it) }.filter { it.length >= 6 } +
            listOfNotNull(oauthClient(inst).second).filter { it.length >= 6 }
    }

    /** What's still missing before the connector can be used; empty when it's ready. */
    fun missing(inst: Installed): List<String> {
        val d = def(inst) ?: return listOf("definition")
        val a = auth(inst)
        val v = values(inst)
        val out = ArrayList<String>()
        d.config.filter { !it.optional && v[it.key].isNullOrBlank() }.forEach { out += it.label }
        a.fields.filter { !it.optional && v[it.key].isNullOrBlank() }.forEach { out += it.label }
        if (a.oauth != null && v["access_token"].isNullOrBlank()) out += "sign-in"
        return out
    }

    fun isReady(inst: Installed): Boolean = missing(inst).isEmpty()

    // ---------------------------------------------------------------- changes

    /**
     * Adds a connector. A catalog connector that's already installed is re-enabled and returned
     * instead of added twice (add another account from its detail page).
     */
    fun install(defId: String, by: String, custom: ConnectorDef? = null, label: String? = null, allowDuplicate: Boolean = false): Installed {
        val existing = if (custom == null && !allowDuplicate) _state.value.installed.firstOrNull { it.defId == defId } else null
        if (existing != null) {
            if (!existing.enabled) update(existing.id) { it.copy(enabled = true) }
            return get(existing.id) ?: existing
        }
        val d = custom ?: ConnectorCatalog.get(defId) ?: throw IllegalArgumentException("Unknown connector \"$defId\"")
        val taken = _state.value.installed.map { it.id }.toSet()
        var id = if (custom != null) "custom-" + newId().take(6) else defId
        var n = 2
        while (id in taken) id = "$defId-${n++}"
        val sameName = _state.value.installed.count { it.defId == defId }
        val inst = Installed(
            id = id,
            defId = d.id,
            label = label ?: if (sameName > 0) "${d.name} ($n)" else d.name,
            authIndex = preferredAuth(d),
            installedBy = by,
            custom = custom,
        )
        edit { s -> s.copy(installed = s.installed + inst) }
        return inst
    }

    /**
     * The sign-in that's least work: a browser sign-in that needs no setup (MCP discovery, or an
     * OAuth app the user already registered for that provider), else a token from the service's
     * page, else the first option.
     */
    fun preferredAuth(d: ConnectorDef): Int {
        if (d.auths.size <= 1) return 0
        d.auths.indexOfFirst { it.oauth?.discover == true }.takeIf { it >= 0 }?.let { return it }
        d.auths.indexOfFirst { a ->
            val g = a.oauth?.group
            g != null && !groupSecret(g, "client_id").isNullOrBlank()
        }.takeIf { it >= 0 }?.let { return it }
        d.auths.indexOfFirst { it.oauth == null && it.fields.isNotEmpty() }.takeIf { it >= 0 }?.let { return it }
        return 0
    }

    fun uninstall(id: String) {
        val inst = get(id) ?: return
        val a = auth(inst)
        (a.fields.map { it.key } + OAUTH_KEYS + listOf("client_id", "client_secret")).distinct()
            .forEach { setSecret(id, it, null) }
        def(inst)?.auths?.forEach { au -> au.fields.forEach { f -> setSecret(id, f.key, null) } }
        edit { s -> s.copy(installed = s.installed.filterNot { it.id == id }) }
    }

    fun update(id: String, f: (Installed) -> Installed) = edit { s ->
        s.copy(installed = s.installed.map { if (it.id == id) f(it) else it })
    }

    fun setAgentCanInstall(on: Boolean) = edit { it.copy(agentCanInstall = on) }

    fun setAllowAll(on: Boolean) = edit { it.copy(allowAll = on) }

    /** Signs out: drops the tokens but keeps the client registration and other settings. */
    fun clearTokens(id: String) = TOKEN_KEYS.forEach { setSecret(id, it, null) }

    // ---------------------------------------------------------------- persistence

    private fun edit(f: (ConnectorsState) -> ConnectorsState) {
        val next = synchronized(this) {
            val n = f(_state.value)
            _state.value = n
            n
        }
        persist(next)
    }

    private fun load(): ConnectorsState {
        val list = prefs.getString("installed", null)?.let { raw ->
            runCatching {
                val a = JSONArray(raw)
                List(a.length()) { i -> instFromJson(a.getJSONObject(i)) }
            }.getOrNull()
        }.orEmpty()
        return ConnectorsState(
            installed = list,
            agentCanInstall = prefs.getBoolean("agentCanInstall", true),
            allowAll = prefs.getBoolean("allowAll", false),
        )
    }

    private fun persist(s: ConnectorsState) {
        val a = JSONArray()
        s.installed.forEach { a.put(instToJson(it)) }
        prefs.edit()
            .putString("installed", a.toString())
            .putBoolean("agentCanInstall", s.agentCanInstall)
            .putBoolean("allowAll", s.allowAll)
            .apply()
    }

    private fun instToJson(i: Installed): JSONObject = JSONObject()
        .put("id", i.id).put("defId", i.defId).put("label", i.label).put("enabled", i.enabled)
        .put("authIndex", i.authIndex)
        .put("config", JSONObject().apply { i.config.forEach { (k, v) -> put(k, v) } })
        .put("urlOverride", i.urlOverride)
        .put("read", i.readPolicy.name).put("write", i.writePolicy.name).put("delete", i.deletePolicy.name)
        .put("toolPolicies", JSONObject().apply { i.toolPolicies.forEach { (k, v) -> put(k, v.name) } })
        .put("tools", JSONArray().apply { i.tools.forEach { put(it.toJson()) } })
        .put("toolsAt", i.toolsAt)
        .put("status", i.status)
        .put("statusOk", i.statusOk ?: JSONObject.NULL)
        .put("installedAt", i.installedAt).put("installedBy", i.installedBy)
        .put("custom", i.custom?.toJson() ?: JSONObject.NULL)
        .put("via", i.via)

    private fun instFromJson(o: JSONObject): Installed {
        fun pol(key: String, def: Policy) = runCatching { Policy.valueOf(o.optString(key)) }.getOrDefault(def)
        val cfg = o.optJSONObject("config")
        val tp = o.optJSONObject("toolPolicies")
        val tools = o.optJSONArray("tools")
        return Installed(
            id = o.getString("id"),
            defId = o.getString("defId"),
            label = o.optString("label", o.getString("defId")),
            enabled = o.optBoolean("enabled", true),
            authIndex = o.optInt("authIndex", 0),
            config = cfg?.keys()?.asSequence()?.associateWith { cfg.optString(it) }.orEmpty(),
            urlOverride = o.optString("urlOverride"),
            readPolicy = pol("read", Policy.ALLOW),
            writePolicy = pol("write", Policy.ASK),
            deletePolicy = pol("delete", Policy.ASK),
            toolPolicies = tp?.keys()?.asSequence()?.mapNotNull { k ->
                runCatching { Policy.valueOf(tp.optString(k)) }.getOrNull()?.let { k to it }
            }?.toMap().orEmpty(),
            tools = if (tools == null) emptyList() else List(tools.length()) { McpToolInfo.fromJson(tools.getJSONObject(it)) },
            toolsAt = o.optLong("toolsAt", 0L),
            status = o.optString("status"),
            statusOk = if (o.isNull("statusOk") || !o.has("statusOk")) null else o.optBoolean("statusOk"),
            installedAt = o.optLong("installedAt", System.currentTimeMillis()),
            installedBy = o.optString("installedBy", "you"),
            custom = o.optJSONObject("custom")?.let { runCatching { ConnectorDef.fromJson(it) }.getOrNull() },
            via = o.optString("via"),
        )
    }

    companion object {
        /** OAuth values stored per connector. */
        val OAUTH_KEYS = listOf("access_token", "refresh_token", "expires_at", "token_url", "client_id", "client_secret", "resource")
        val TOKEN_KEYS = listOf("access_token", "refresh_token", "expires_at")
    }
}
