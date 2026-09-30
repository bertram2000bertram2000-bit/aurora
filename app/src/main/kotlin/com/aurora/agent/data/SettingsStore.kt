package com.aurora.agent.data

import android.content.Context
import com.aurora.agent.model.ApiFormat
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.ProviderPreset
import com.aurora.agent.model.Providers
import com.aurora.agent.model.newId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class PromptProfile(val id: String, val name: String, val text: String)

data class Settings(
    /** User overrides; empty means the preset's default URL. */
    val baseUrls: Map<String, String>,
    /** Provider ids that have a stored key. The keys themselves stay in the vault. */
    val keysSet: Set<String>,
    val prompts: List<PromptProfile>,
    val activePromptId: String,
    val selectedModel: ModelInfo?,
    val showThinking: Boolean,
    val maxOutputTokens: Int,
    /** Anthropic cache lifetime: 1 hour (true) or 5 minutes. */
    val cacheLongTtl: Boolean,
) {
    val activePrompt: PromptProfile get() = prompts.firstOrNull { it.id == activePromptId } ?: prompts.first()

    fun baseUrl(p: ProviderPreset): String =
        baseUrls[p.id]?.trim()?.takeIf { it.isNotEmpty() } ?: p.defaultBaseUrl

    fun hasKey(p: ProviderPreset): Boolean = p.id in keysSet

    /** Ready to list models and chat. */
    fun isConfigured(p: ProviderPreset): Boolean = when {
        p.format == ApiFormat.MOCK -> true
        baseUrl(p).isBlank() -> false
        p.needsKey -> hasKey(p)
        else -> true
    }
}

const val DEFAULT_PROMPT =
    "You are Aurora, an AI assistant running inside an Android app on the user's phone. " +
        "Be direct, accurate and concise. Use Markdown for structure and fenced code blocks for code. " +
        "If you are unsure about something, say so instead of guessing."

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("aurora_settings", Context.MODE_PRIVATE)
    private val modelPrefs = context.getSharedPreferences("aurora_models", Context.MODE_PRIVATE)
    private val vault = KeyVault(context.getSharedPreferences("aurora_vault", Context.MODE_PRIVATE))

    private val _state = MutableStateFlow(load())
    val state: StateFlow<Settings> = _state.asStateFlow()

    // ---------------------------------------------------------------- keys and providers

    fun apiKey(providerId: String): String? = vault.get(providerId)

    fun setApiKey(providerId: String, key: String?) {
        vault.put(providerId, key?.trim())
        edit { it.copy(keysSet = loadKeys()) }
    }

    /**
     * Keys supplied at build time (GitHub secrets). Each is stored once, encrypted like a typed key,
     * and never re-added after the user removes it.
     */
    fun applySeedKeys(seeds: Map<String, String>) {
        var changed = false
        seeds.forEach { (providerId, key) ->
            val flag = "seeded_$providerId"
            if (key.isBlank() || prefs.getBoolean(flag, false)) return@forEach
            if (!vault.has(providerId)) {
                vault.put(providerId, key.trim())
                changed = true
            }
            prefs.edit().putBoolean(flag, true).apply()
        }
        if (changed) edit { it.copy(keysSet = loadKeys()) }
    }

    fun setBaseUrl(providerId: String, url: String) =
        edit { it.copy(baseUrls = it.baseUrls + (providerId to url.trim())) }

    // ---------------------------------------------------------------- prompts

    fun upsertPrompt(p: PromptProfile) = edit { s ->
        val exists = s.prompts.any { it.id == p.id }
        s.copy(prompts = if (exists) s.prompts.map { if (it.id == p.id) p else it } else s.prompts + p)
    }

    fun deletePrompt(id: String) = edit { s ->
        if (s.prompts.size <= 1) {
            s
        } else {
            val rest = s.prompts.filterNot { it.id == id }
            s.copy(prompts = rest, activePromptId = if (s.activePromptId == id) rest.first().id else s.activePromptId)
        }
    }

    fun setActivePrompt(id: String) = edit { it.copy(activePromptId = id) }

    fun newPromptId(): String = newId()

    // ---------------------------------------------------------------- model and behaviour

    fun selectModel(m: ModelInfo) = edit { it.copy(selectedModel = m) }

    fun setShowThinking(show: Boolean) = edit { it.copy(showThinking = show) }

    fun setMaxOutputTokens(n: Int) = edit { it.copy(maxOutputTokens = n.coerceIn(1024, 1_000_000)) }

    fun setCacheLongTtl(long: Boolean) = edit { it.copy(cacheLongTtl = long) }

    // ---------------------------------------------------------------- model list cache

    fun cachedModels(providerId: String): Pair<List<ModelInfo>, Long>? {
        val raw = modelPrefs.getString("list_$providerId", null) ?: return null
        return runCatching {
            val a = JSONArray(raw)
            val list = List(a.length()) { i -> modelFromJson(a.getJSONObject(i)) }
            list to modelPrefs.getLong("at_$providerId", 0L)
        }.getOrNull()
    }

    fun saveModels(providerId: String, models: List<ModelInfo>) {
        val a = JSONArray()
        models.forEach { a.put(it.toJson()) }
        modelPrefs.edit()
            .putString("list_$providerId", a.toString())
            .putLong("at_$providerId", System.currentTimeMillis())
            .apply()
    }

    fun clearModels(providerId: String) {
        modelPrefs.edit().remove("list_$providerId").remove("at_$providerId").apply()
    }

    // ---------------------------------------------------------------- persistence

    private fun edit(f: (Settings) -> Settings) {
        val next = f(_state.value)
        _state.value = next
        persist(next)
    }

    private fun loadKeys(): Set<String> = Providers.withDemo.map { it.id }.filter { vault.has(it) }.toSet()

    private fun load(): Settings {
        val prompts = prefs.getString("prompts", null)?.let { parsePrompts(it) }?.takeIf { it.isNotEmpty() }
            ?: listOf(PromptProfile("default", "Default", DEFAULT_PROMPT))
        val baseUrls = prefs.getString("baseUrls", null)?.let { raw ->
            runCatching {
                val o = JSONObject(raw)
                o.keys().asSequence().associateWith { k -> o.getString(k) }
            }.getOrNull()
        } ?: emptyMap()
        val selected = prefs.getString("selectedModel", null)?.let { raw ->
            runCatching { modelFromJson(JSONObject(raw)) }.getOrNull()
        }
        val active = prefs.getString("activePrompt", null)?.takeIf { id -> prompts.any { it.id == id } }
            ?: prompts.first().id
        return Settings(
            baseUrls = baseUrls,
            keysSet = loadKeys(),
            prompts = prompts,
            activePromptId = active,
            selectedModel = selected,
            showThinking = prefs.getBoolean("showThinking", true),
            maxOutputTokens = prefs.getInt("maxOut", 16_000),
            cacheLongTtl = prefs.getBoolean("cacheLong", true),
        )
    }

    private fun persist(s: Settings) {
        val promptArray = JSONArray()
        s.prompts.forEach { p ->
            promptArray.put(JSONObject().put("id", p.id).put("name", p.name).put("text", p.text))
        }
        val urlsJson = JSONObject()
        s.baseUrls.forEach { (k, v) -> urlsJson.put(k, v) }
        prefs.edit()
            .putString("prompts", promptArray.toString())
            .putString("activePrompt", s.activePromptId)
            .putString("baseUrls", urlsJson.toString())
            .putString("selectedModel", s.selectedModel?.toJson()?.toString())
            .putBoolean("showThinking", s.showThinking)
            .putInt("maxOut", s.maxOutputTokens)
            .putBoolean("cacheLong", s.cacheLongTtl)
            .apply()
    }

    private fun parsePrompts(raw: String): List<PromptProfile>? = runCatching {
        val a = JSONArray(raw)
        List(a.length()) { i ->
            val o = a.getJSONObject(i)
            PromptProfile(o.getString("id"), o.getString("name"), o.getString("text"))
        }
    }.getOrNull()
}
