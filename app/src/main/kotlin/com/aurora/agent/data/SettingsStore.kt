package com.aurora.agent.data

import android.content.Context
import com.aurora.agent.model.ApiFormat
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.ProviderPreset
import com.aurora.agent.model.Providers
import com.aurora.agent.model.ReasoningLevel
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
    /** Default time limit for file and web tools, in seconds. */
    val toolTimeoutSec: Int,
    /** Default time limit for terminal commands, in seconds. */
    val commandTimeoutSec: Int,
    /** Largest time limit the model may ask for, in seconds (also used for subagents). */
    val maxTimeoutSec: Int,
    val subagentsEnabled: Boolean,
    /** Model for subagents when the agent doesn't pick one; null means the chat's model. */
    val subagentModel: ModelInfo?,
    /** Prompt profile for subagents; null means the built-in subagent prompt. */
    val subagentPromptId: String?,
    val maxParallelSubagents: Int,
    /** Use the model's own web search when its provider has one (OpenRouter, Claude) instead of Aurora's. */
    val nativeWebSearch: Boolean = true,
    /** Aurora's search asks this SearXNG first, then Startpage, DuckDuckGo, Bing and Mojeek. */
    val searxngUrl: String = com.aurora.agent.service.Searxng.DEFAULT_URL,
    /** Settings → Performance: AUTO (decided from the phone's state), MAX or GENTLE. See [com.aurora.agent.service.PerfMode]. */
    val perfMode: String = "AUTO",
    /** How hard models think (the chip above the message box, and Settings → Model behaviour). AUTO leaves each model at its own default. */
    val reasoning: ReasoningLevel = ReasoningLevel.AUTO,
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

    fun setReasoning(level: ReasoningLevel) = edit { it.copy(reasoning = level) }

    fun setMaxOutputTokens(n: Int) = edit { it.copy(maxOutputTokens = n.coerceIn(1024, 1_000_000)) }

    fun setCacheLongTtl(long: Boolean) = edit { it.copy(cacheLongTtl = long) }

    fun setTimeouts(tool: Int, command: Int, max: Int) = edit {
        val mx = max.coerceIn(30, 7200)
        it.copy(
            toolTimeoutSec = tool.coerceIn(5, mx),
            commandTimeoutSec = command.coerceIn(5, mx),
            maxTimeoutSec = mx,
        )
    }

    fun setSubagentsEnabled(on: Boolean) = edit { it.copy(subagentsEnabled = on) }

    fun setSubagentModel(m: ModelInfo?) = edit { it.copy(subagentModel = m) }

    fun setSubagentPrompt(id: String?) = edit { it.copy(subagentPromptId = id) }

    fun setMaxParallelSubagents(n: Int) = edit { it.copy(maxParallelSubagents = n.coerceIn(1, 8)) }

    fun setNativeWebSearch(on: Boolean) = edit { it.copy(nativeWebSearch = on) }

    fun setPerfMode(mode: com.aurora.agent.service.PerfMode) {
        edit { it.copy(perfMode = mode.name) }
        com.aurora.agent.service.Governor.invalidate()
    }

    fun setSearxngUrl(url: String) = edit { it.copy(searxngUrl = url.trim().trimEnd('/').ifBlank { com.aurora.agent.service.Searxng.DEFAULT_URL }) }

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
        val baseUrls = (prefs.getString("baseUrls", null)?.let { raw ->
            runCatching {
                val o = JSONObject(raw)
                o.keys().asSequence().associateWith { k -> o.getString(k) }
            }.getOrNull()
        } ?: emptyMap()).mapValues { (_, v) -> migrateBaseUrl(v) }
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
            maxOutputTokens = prefs.getInt("maxOut", 32_000),
            cacheLongTtl = prefs.getBoolean("cacheLong", true),
            toolTimeoutSec = prefs.getInt("toolTimeout", 90),
            commandTimeoutSec = prefs.getInt("cmdTimeout", 300),
            maxTimeoutSec = prefs.getInt("maxTimeout", 1800),
            subagentsEnabled = prefs.getBoolean("subagents", true),
            subagentModel = prefs.getString("subagentModel", null)?.let { raw ->
                runCatching { modelFromJson(JSONObject(raw)) }.getOrNull()
            },
            subagentPromptId = prefs.getString("subagentPrompt", null),
            maxParallelSubagents = prefs.getInt("maxSubagents", 3),
            nativeWebSearch = prefs.getBoolean("nativeSearch", true),
            searxngUrl = prefs.getString("searxngUrl", null) ?: com.aurora.agent.service.Searxng.DEFAULT_URL,
            perfMode = com.aurora.agent.service.PerfMode.parse(prefs.getString("perfMode", null)).name,
            reasoning = ReasoningLevel.parse(prefs.getString("reasoning", null)),
        )
    }

    /**
     * 1.19.4: OpenCode moved its gateways from `…/zen/…` to `…/inference/…`. A saved override that is
     * exactly one of the old default URLs is remapped on load; anything typed differently stays.
     */
    private fun migrateBaseUrl(url: String): String = when (url.trim().trimEnd('/')) {
        "https://opencode.ai/zen/v1" -> "https://opencode.ai/inference/v1"
        "https://opencode.ai/zen/go/v1" -> "https://opencode.ai/inference/go/v1"
        else -> url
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
            .putInt("toolTimeout", s.toolTimeoutSec)
            .putInt("cmdTimeout", s.commandTimeoutSec)
            .putInt("maxTimeout", s.maxTimeoutSec)
            .putBoolean("subagents", s.subagentsEnabled)
            .putString("subagentModel", s.subagentModel?.toJson()?.toString())
            .putString("subagentPrompt", s.subagentPromptId)
            .putInt("maxSubagents", s.maxParallelSubagents)
            .putBoolean("nativeSearch", s.nativeWebSearch)
            .putString("searxngUrl", s.searxngUrl)
            .putString("perfMode", s.perfMode)
            .putString("reasoning", s.reasoning.id)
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
