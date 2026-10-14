package com.aurora.agent.provider

import com.aurora.agent.model.ApiFormat
import com.aurora.agent.model.DemoModels
import com.aurora.agent.model.Modality
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.ProviderPreset
import com.aurora.agent.model.ReasoningLevel
import com.aurora.agent.model.ThinkingMode
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Fetches a provider's model list with the user's key. Nothing is hardcoded.
 *
 * OpenRouter and Anthropic report capabilities themselves. OpenAI, Gemini and OpenCode only
 * return ids, so context size, inputs and prices are filled in from OpenRouter's public
 * catalog when the same model appears there, and the model card says so.
 */
object ModelLister {

    private const val OPENROUTER_CATALOG = "https://openrouter.ai/api/v1/models"

    @Volatile private var catalogCache: Map<String, ModelInfo>? = null

    /** Embeddings, speech, image and video generators: not chat models. */
    private val NON_CHAT = Regex(
        "(embed|tts|whisper|dall-e|moderation|transcribe|realtime|gpt-image|imagen|veo|aqa|davinci|babbage|sora)",
        RegexOption.IGNORE_CASE,
    )
    private val DATE_SUFFIX = Regex("-(\\d{8}|\\d{4}-\\d{2}-\\d{2}|latest)$")
    private val NON_ALNUM = Regex("[^a-z0-9]")

    suspend fun list(preset: ProviderPreset, baseUrl: String, apiKey: String?): List<ModelInfo> {
        val base = baseUrl.trim().trimEnd('/')
        if (preset.format == ApiFormat.MOCK) return DemoModels.list
        if (base.isEmpty()) throw ApiException(null, "Set a base URL first.")
        if (preset.needsKey && apiKey.isNullOrBlank()) throw ApiException(null, "Add an API key first.")
        val models = when (preset.format) {
            ApiFormat.ANTHROPIC -> enrich(listAnthropic(preset, base, apiKey), withPrices = true)
            else -> {
                val raw = if (preset.id == "cline") listCline(base, apiKey) else listOpenAi(preset, base, apiKey)
                if (preset.id == "openrouter") {
                    raw
                } else if (preset.id == "cline") {
                    raw
                } else if (preset.id == "opencode" || preset.id == "opencode-go") {
                    val chat = raw.filterNot { NON_CHAT.containsMatchIn(it.id) }
                    // Their own prices and per-model API formats come from models.dev, which OpenCode itself uses.
                    enrich(withModelsDev(chat, preset.id), withPrices = false)
                } else {
                    val chat = raw.filterNot { NON_CHAT.containsMatchIn(it.id) }
                    // OpenCode and custom servers set their own prices, so only capabilities are borrowed.
                    enrich(chat, withPrices = preset.id == "openai" || preset.id == "google")
                }
            }
        }
        if (models.isEmpty()) throw ApiException(null, "The provider returned no models.")
        return models
    }

    // ---------------------------------------------------------------- OpenAI-style /models

    private suspend fun listOpenAi(preset: ProviderPreset, base: String, apiKey: String?): List<ModelInfo> {
        val headers = HashMap<String, String>()
        if (!apiKey.isNullOrBlank()) headers["Authorization"] = "Bearer $apiKey"
        val root = Http.getJson("$base/models", headers)
        val arr = root.optJSONArray("data") ?: root.optJSONArray("models") ?: JSONArray()
        val out = ArrayList<Pair<ModelInfo, Long>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = (o.str("id") ?: o.str("name") ?: continue).removePrefix("models/")
            out += parseOpenAiModel(o, id, preset.id) to o.optLong("created", 0L)
        }
        // Newest first, then alphabetical.
        return out
            .sortedWith(compareByDescending<Pair<ModelInfo, Long>> { it.second }.thenBy { it.first.name.lowercase() })
            .map { it.first }
    }

    /**
     * Cline: ClinePass subscription models first (flat monthly plan, no per-token charge), then
     * Cline's free models, then the pay-per-token catalog. ClinePass ids ("cline-pass/…") come from
     * Cline's recommended-models feed, which its own apps use; if that can't be reached, from the
     * list built into this version.
     */
    private suspend fun listCline(base: String, apiKey: String?): List<ModelInfo> {
        val paid = try {
            listOpenAi(ProviderPreset("cline", "Cline", "", base, ApiFormat.OPENAI, ""), base, apiKey)
        } catch (e: ApiException) {
            if (e.code == 401 || e.code == 403) throw e
            catalog().values.map { it.copy(providerId = "cline", metaSource = "OpenRouter catalog") }
                .sortedBy { it.name.lowercase() }
        }
        val (passRaw, free) = clineSubscriptionModels(base)
        val special = (passRaw + free).map { it.id }.toSet()
        val rest = enrich(paid.filterNot { it.id in special || it.id.startsWith("cline-pass/") }, withPrices = true)
        // Models without an OpenRouter price take Cline's own pay-per-token price for the same model, if it lists one.
        val priced = (paid + rest).filter { UsageMath.hasListPrice(it.inputPerM, it.outputPerM) && !it.id.startsWith("cline-pass/") }
            .associateBy { normalize(it.id) }
        val pass = passRaw.map { m ->
            if (UsageMath.hasListPrice(m.refInputPerM, m.refOutputPerM)) m
            else priced[normalize(m.id.substringAfter('/'))]?.let { p ->
                m.copy(refInputPerM = p.inputPerM, refOutputPerM = p.outputPerM, refCacheReadPerM = p.cacheReadPerM, refCacheWritePerM = p.cacheWritePerM)
            } ?: m
        }
        return pass + free + rest
    }

    private suspend fun clineSubscriptionModels(base: String): Pair<List<ModelInfo>, List<ModelInfo>> {
        val root = base.trim().trimEnd('/').substringBefore("/api/v1")
        val feed = try {
            Http.getJson("$root/api/v1/ai/cline/recommended-models", CLINE_CLIENT_HEADERS, retries = 1)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DebugLog.warn("models", "ClinePass list unavailable, using the built-in one", listOf("error" to (e.message ?: e.javaClass.simpleName)))
            null
        }
        val cat = catalog()
        fun build(id: String, name: String?, description: String?, free: Boolean): ModelInfo {
            val known = CLINE_PASS_KNOWN[id] ?: CLINE_PASS_KNOWN["cline-pass/" + id.substringAfter('/')]
            val slug = id.substringAfter('/')
            val or = cat[normalize(slug)]
            val label = (name?.takeIf { it.isNotBlank() && !it.contains('/') } ?: known?.name ?: or?.name ?: slug)
            return ModelInfo(
                id = id,
                name = if (free) (if (label.endsWith("(free)")) label else "$label (free)") else "$label · ClinePass",
                providerId = "cline",
                contextTokens = known?.contextTokens ?: or?.contextTokens,
                maxOutputTokens = known?.maxOutputTokens ?: or?.maxOutputTokens,
                inputs = known?.inputs ?: or?.inputs ?: setOf(Modality.TEXT),
                outputs = setOf(Modality.TEXT),
                inputPerM = 0.0,
                outputPerM = 0.0,
                cacheReadPerM = 0.0,
                cacheWritePerM = 0.0,
                // What the same tokens would cost pay-per-token, for the Usage screen's "API value".
                refInputPerM = if (free) null else or?.inputPerM?.takeIf { it > 0.0 },
                refOutputPerM = if (free) null else or?.outputPerM?.takeIf { it > 0.0 },
                refCacheReadPerM = if (free) null else or?.cacheReadPerM?.takeIf { it > 0.0 },
                refCacheWritePerM = if (free) null else or?.cacheWritePerM?.takeIf { it > 0.0 },
                reasoning = true,
                metaSource = if (free) "Cline free model" else "ClinePass subscription" + (description?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                apiFormat = ApiFormat.OPENAI,
            )
        }
        fun entries(key: String): List<Triple<String, String?, String?>> {
            val arr = feed?.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.str("id") ?: return@mapNotNull null
                Triple(id, o.str("name"), o.str("description"))
            }
        }
        val passFeed = entries("clinePass")
        val pass = withClinePassDev(
            if (passFeed.isNotEmpty()) {
                passFeed.map { (id, name, d) -> build(id, name, d, free = false) }
            } else {
                CLINE_PASS_KNOWN.values.map { build(it.id, it.name, null, free = false) }
            },
        )
        val free = entries("free").filterNot { (id, _, _) -> pass.any { it.id == id } }
            .map { (id, name, d) -> build(id, name, d, free = true) }
        return pass to free
    }

    /**
     * ClinePass models: whatever the app's built-in table leaves out comes from models.dev's
     * "cline-pass" provider, which lists the same ids. Its modalities decide whether an image (or
     * video, audio, PDF) may be attached; its prices are the pay-per-token reference the Usage
     * screen shows as "API value" when OpenRouter has no entry for the model.
     */
    private suspend fun withClinePassDev(models: List<ModelInfo>): List<ModelInfo> {
        val catalog = modelsDevProvider("cline-pass") ?: return models
        return models.map { m ->
            val md = catalog.optJSONObject(m.id) ?: return@map m
            val inputs = md.optJSONObject("modalities")?.optJSONArray("input")?.let { modalitySet(it) }
            val limit = md.optJSONObject("limit")
            val cost = md.optJSONObject("cost")
            fun price(key: String): Double? = cost?.let { c -> if (c.has(key) && !c.isNull(key)) c.optDouble(key, 0.0) else null }
            m.copy(
                contextTokens = m.contextTokens ?: limit?.optInt("context", 0)?.takeIf { it > 0 },
                maxOutputTokens = m.maxOutputTokens ?: limit?.optInt("output", 0)?.takeIf { it > 0 },
                inputs = inputs ?: m.inputs,
                refInputPerM = m.refInputPerM ?: price("input")?.takeIf { it > 0.0 },
                refOutputPerM = m.refOutputPerM ?: price("output")?.takeIf { it > 0.0 },
                refCacheReadPerM = m.refCacheReadPerM ?: price("cache_read")?.takeIf { it > 0.0 },
                refCacheWritePerM = m.refCacheWritePerM ?: price("cache_write")?.takeIf { it > 0.0 },
            )
        }
    }

    /** Identifies this app to Cline's API the way its own clients do. */
    private val CLINE_CLIENT_HEADERS = mapOf(
        "HTTP-Referer" to "https://github.com/aurora-agent",
        "X-Title" to "Aurora",
        "X-CLIENT-TYPE" to "aurora",
        "X-PLATFORM" to "android",
    )

    /**
     * ClinePass models as of this release (from Cline's own catalog); the live feed takes precedence.
     * The input sets mirror models.dev's "cline-pass" provider, which lists the same ids. Several of
     * these models take images (Qwen3.8 Max, Kimi K3, MiniMax-M3, Qwen3.7 Plus, GLM-5.3-Flash,
     * DeepSeek V4.1 Flash, Muse Spark 1.3 Contributor, MiMo-V2.5/V2.6); calling them text-only is what
     * made the attach check refuse every image with "has no image input".
     */
    private val CLINE_PASS_KNOWN: Map<String, ModelInfo> = listOf(
        Triple("cline-pass/mimo-v2.6-flash", "MiMo-V2.6-Flash", Triple(1_050_000, 131_072, setOf(Modality.TEXT, Modality.IMAGE, Modality.AUDIO, Modality.VIDEO))),
        Triple("cline-pass/mimo-v2.6-pro", "MiMo-V2.6-Pro", Triple(1_050_000, 131_072, setOf(Modality.TEXT, Modality.IMAGE, Modality.AUDIO, Modality.VIDEO))),
        Triple("cline-pass/glm-5.3", "GLM-5.3", Triple(1_048_576, 131_072, setOf(Modality.TEXT))),
        Triple("cline-pass/glm-5.3-flash", "GLM-5.3-Flash", Triple(1_048_576, 131_072, setOf(Modality.TEXT, Modality.IMAGE, Modality.VIDEO, Modality.PDF))),
        Triple("cline-pass/kimi-k3", "Kimi K3", Triple(1_048_576, 131_072, setOf(Modality.TEXT, Modality.IMAGE, Modality.VIDEO))),
        Triple("cline-pass/deepseek-v4-pro", "DeepSeek V4 Pro", Triple(1_048_576, 131_072, setOf(Modality.TEXT))),
        Triple("cline-pass/deepseek-v4.1-flash", "DeepSeek V4.1 Flash", Triple(1_048_576, 131_072, setOf(Modality.TEXT, Modality.IMAGE))),
        Triple("cline-pass/qwen3.8-max", "Qwen3.8 Max", Triple(1_000_000, 131_072, setOf(Modality.TEXT, Modality.IMAGE, Modality.VIDEO, Modality.PDF))),
        Triple("cline-pass/qwen3.7-max", "Qwen3.7 Max", Triple(1_000_000, 131_072, setOf(Modality.TEXT))),
        Triple("cline-pass/qwen3.7-plus", "Qwen3.7 Plus", Triple(1_000_000, 131_072, setOf(Modality.TEXT, Modality.IMAGE, Modality.VIDEO))),
        Triple("cline-pass/minimax-m3", "MiniMax-M3", Triple(1_048_576, 131_072, setOf(Modality.TEXT, Modality.IMAGE, Modality.VIDEO))),
        Triple("cline-pass/muse-spark-1.3-contributor", "Muse Spark 1.3 Contributor", Triple(1_048_576, 131_072, setOf(Modality.TEXT, Modality.IMAGE, Modality.VIDEO, Modality.PDF, Modality.AUDIO))),
        Triple("cline-pass/mimo-v2.5-pro", "MiMo-V2.5-Pro", Triple(1_050_000, 131_072, setOf(Modality.TEXT))),
        Triple("cline-pass/mimo-v2.5", "MiMo-V2.5", Triple(1_050_000, 131_072, setOf(Modality.TEXT, Modality.IMAGE, Modality.AUDIO, Modality.VIDEO))),
    ).associate { (id, name, spec) ->
        id to ModelInfo(
            id = id,
            name = name,
            providerId = "cline",
            contextTokens = spec.first,
            maxOutputTokens = spec.second,
            inputs = spec.third,
        )
    }

    /** Reads the rich fields OpenRouter returns; plain servers just leave them null. */
    private fun parseOpenAiModel(o: JSONObject, id: String, providerId: String): ModelInfo {
        val arch = o.optJSONObject("architecture")
        val pricing = o.optJSONObject("pricing")
        val top = o.optJSONObject("top_provider")
        val params = o.optJSONArray("supported_parameters")
        val rawName = o.str("name") ?: o.str("display_name") ?: id
        val name = if (providerId == "openrouter" && rawName.contains(": ")) rawName.substringAfter(": ") else rawName
        val ctx = o.optInt("context_length", 0).takeIf { it > 0 }
            ?: top?.optInt("context_length", 0)?.takeIf { it > 0 }
        val reasoning = params?.let { p ->
            (0 until p.length()).any { i -> p.optString(i) == "reasoning" || p.optString(i) == "include_reasoning" }
        }
        return ModelInfo(
            id = id,
            name = name,
            providerId = providerId,
            contextTokens = ctx,
            maxOutputTokens = top?.optInt("max_completion_tokens", 0)?.takeIf { it > 0 },
            inputs = arch?.optJSONArray("input_modalities")?.let { modalitySet(it) },
            outputs = arch?.optJSONArray("output_modalities")?.let { modalitySet(it) },
            inputPerM = pricing?.let { perMillion(it.str("prompt")) },
            outputPerM = pricing?.let { perMillion(it.str("completion")) },
            cacheReadPerM = pricing?.let { perMillion(it.str("input_cache_read")) },
            cacheWritePerM = pricing?.let { perMillion(it.str("input_cache_write")) },
            reasoning = reasoning,
        )
    }

    private fun modalitySet(a: JSONArray): Set<Modality> = (0 until a.length()).mapNotNull { i ->
        when (a.optString(i).lowercase()) {
            "text" -> Modality.TEXT
            "image" -> Modality.IMAGE
            "file", "pdf" -> Modality.PDF
            "audio" -> Modality.AUDIO
            "video" -> Modality.VIDEO
            else -> null
        }
    }.toSet()

    /** OpenRouter prices are dollars per token as strings; negative means "varies". */
    private fun perMillion(s: String?): Double? {
        val v = s?.toDoubleOrNull() ?: return null
        if (v < 0) return null
        return Math.round(v * 1_000_000 * 10_000.0) / 10_000.0
    }

    // ---------------------------------------------------------------- Anthropic /models

    private suspend fun listAnthropic(preset: ProviderPreset, base: String, apiKey: String?): List<ModelInfo> {
        val headers = anthropicHeaders(preset.id, apiKey)
        val out = mutableListOf<ModelInfo>()
        var after: String? = null
        do {
            val cursor = after?.let { "&after_id=" + URLEncoder.encode(it, "UTF-8") } ?: ""
            val root = Http.getJson("$base/models?limit=1000$cursor", headers)
            val arr = root.optJSONArray("data") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.str("id") ?: continue
                out += parseAnthropicModel(o, id, preset.id)
            }
            after = if (root.optBoolean("has_more", false)) root.str("last_id") else null
        } while (after != null && out.size < 5000)
        return out
    }

    private fun parseAnthropicModel(o: JSONObject, id: String, providerId: String): ModelInfo {
        val caps = o.optJSONObject("capabilities")
        fun supported(name: String): Boolean = caps?.optJSONObject(name)?.optBoolean("supported", false) ?: false
        val inputs: Set<Modality>? = if (caps == null) null else buildSet<Modality> {
            add(Modality.TEXT)
            if (supported("image_input")) add(Modality.IMAGE)
            if (supported("pdf_input")) add(Modality.PDF)
        }
        val thinkingCap = caps?.optJSONObject("thinking")
        val thinking = when {
            thinkingCap == null -> ThinkingMode.UNKNOWN
            !thinkingCap.optBoolean("supported", false) -> ThinkingMode.NONE
            supportsAdaptive(thinkingCap) -> ThinkingMode.ADAPTIVE
            else -> ThinkingMode.BUDGET
        }
        return ModelInfo(
            id = id,
            name = o.str("display_name") ?: id,
            providerId = providerId,
            contextTokens = o.optInt("max_input_tokens", 0).takeIf { it > 0 },
            maxOutputTokens = o.optInt("max_tokens", 0).takeIf { it > 0 },
            inputs = inputs,
            outputs = setOf(Modality.TEXT),
            reasoning = if (thinkingCap == null) null else thinking != ThinkingMode.NONE,
            thinking = thinking,
            efforts = effortsOf(caps?.optJSONObject("effort")),
        )
    }

    /** The reasoning levels a Claude model accepts, from `capabilities.effort`; null when the endpoint did not report any. */
    internal fun effortsOf(effortCap: JSONObject?): Set<ReasoningLevel>? {
        if (effortCap == null) return null
        if (!effortCap.optBoolean("supported", false)) return emptySet()
        return ReasoningLevel.entries
            .filter { it.asksForThinking && effortCap.optJSONObject(it.id)?.optBoolean("supported", false) == true }
            .toSet()
    }

    private fun supportsAdaptive(thinkingCap: JSONObject): Boolean {
        val types = thinkingCap.optJSONObject("types")
        if (types != null && types.has("adaptive")) {
            return types.optJSONObject("adaptive")?.optBoolean("supported", true) ?: true
        }
        return thinkingCap.toString().contains("\"adaptive\"")
    }

    // ---------------------------------------------------------------- models.dev (OpenCode gateways)

    private const val MODELS_DEV = "https://models.dev/api.json"

    @Volatile private var modelsDevCache: JSONObject? = null

    private suspend fun modelsDevProvider(key: String): JSONObject? {
        val root = modelsDevCache ?: try {
            Http.getJson(MODELS_DEV, emptyMap()).also { modelsDevCache = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        return root.optJSONObject(key)?.optJSONObject("models")
    }

    /**
     * Adds what the gateway's /models list leaves out: its own prices (including cache rates),
     * context and output limits, input types, and which API format each model is served through.
     */
    private suspend fun withModelsDev(models: List<ModelInfo>, providerKey: String): List<ModelInfo> {
        val catalog = modelsDevProvider(providerKey) ?: return models
        return models.map { m ->
            val md = catalog.optJSONObject(m.id) ?: return@map m
            val cost = md.optJSONObject("cost")
            val limit = md.optJSONObject("limit")
            val inputs = md.optJSONObject("modalities")?.optJSONArray("input")?.let { modalitySet(it) }
            val outputs = md.optJSONObject("modalities")?.optJSONArray("output")?.let { modalitySet(it) }
            val prov = md.optJSONObject("provider")
            val format = when (prov?.str("npm")) {
                "@ai-sdk/anthropic" -> ApiFormat.ANTHROPIC
                "@ai-sdk/google" -> ApiFormat.GOOGLE
                "@ai-sdk/openai" -> if (prov.str("shape") == "completions") ApiFormat.OPENAI else ApiFormat.RESPONSES
                null -> ApiFormat.OPENAI
                else -> ApiFormat.OPENAI
            }
            fun price(key: String): Double? = cost?.let { c -> if (c.has(key) && !c.isNull(key)) c.optDouble(key, 0.0) else null }
            m.copy(
                name = if (m.name == m.id) md.str("name") ?: m.name else m.name,
                contextTokens = m.contextTokens ?: limit?.optInt("context", 0)?.takeIf { it > 0 },
                maxOutputTokens = m.maxOutputTokens ?: limit?.optInt("output", 0)?.takeIf { it > 0 },
                inputs = m.inputs ?: inputs,
                outputs = m.outputs ?: outputs,
                inputPerM = m.inputPerM ?: price("input"),
                outputPerM = m.outputPerM ?: price("output"),
                cacheReadPerM = m.cacheReadPerM ?: price("cache_read"),
                cacheWritePerM = m.cacheWritePerM ?: price("cache_write"),
                reasoning = m.reasoning ?: if (md.has("reasoning")) md.optBoolean("reasoning", false) else null,
                metaSource = "models.dev",
                apiFormat = format,
            )
        }
    }

    // ---------------------------------------------------------------- metadata enrichment

    /** Matches ids across providers: "claude-sonnet-5-5" and "anthropic/claude-sonnet-5.5" both become "claudesonnet55". */
    private fun normalize(id: String): String {
        val last = id.lowercase().substringAfterLast('/')
        return last.replace(DATE_SUFFIX, "").replace(NON_ALNUM, "")
    }

    private suspend fun catalog(): Map<String, ModelInfo> {
        catalogCache?.let { return it }
        val map = HashMap<String, ModelInfo>()
        try {
            val root = Http.getJson(OPENROUTER_CATALOG, emptyMap())
            val arr = root.optJSONArray("data") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.str("id") ?: continue
                if (':' in id) continue
                map.putIfAbsent(normalize(id), parseOpenAiModel(o, id, "openrouter"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The catalog is a nice-to-have; without it cards just show unknowns.
            return emptyMap()
        }
        catalogCache = map
        return map
    }

    private suspend fun enrich(models: List<ModelInfo>, withPrices: Boolean): List<ModelInfo> {
        if (models.isEmpty()) return models
        val cat = catalog()
        if (cat.isEmpty()) return models
        return models.map { m ->
            val c = cat[normalize(m.id)] ?: return@map m
            m.copy(
                contextTokens = m.contextTokens ?: c.contextTokens,
                maxOutputTokens = m.maxOutputTokens ?: c.maxOutputTokens,
                inputs = m.inputs ?: c.inputs,
                outputs = m.outputs ?: c.outputs,
                inputPerM = m.inputPerM ?: if (withPrices) c.inputPerM else null,
                outputPerM = m.outputPerM ?: if (withPrices) c.outputPerM else null,
                cacheReadPerM = m.cacheReadPerM ?: if (withPrices) c.cacheReadPerM else null,
                cacheWritePerM = m.cacheWritePerM ?: if (withPrices) c.cacheWritePerM else null,
                reasoning = m.reasoning ?: c.reasoning,
                metaSource = m.metaSource ?: "OpenRouter catalog",
            )
        }
    }
}
