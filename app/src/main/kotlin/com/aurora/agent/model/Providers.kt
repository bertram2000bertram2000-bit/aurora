package com.aurora.agent.model

import com.aurora.agent.provider.UsageMath
import java.util.Locale

enum class Modality(val label: String) {
    TEXT("Text"), IMAGE("Image"), PDF("PDF"), AUDIO("Audio"), VIDEO("Video")
}

/**
 * Wire format of a request. OPENAI is Chat Completions, RESPONSES is OpenAI's Responses API,
 * GOOGLE is Gemini's native generateContent. Gateways like OpenCode mix them per model.
 */
enum class ApiFormat { OPENAI, ANTHROPIC, RESPONSES, GOOGLE, MOCK }

/** How a model's reasoning is requested. Anthropic reports this per model; others stream it when present. */
enum class ThinkingMode { NONE, BUDGET, ADAPTIVE, UNKNOWN }

data class ProviderPreset(
    val id: String,
    val name: String,
    val tagline: String,
    val defaultBaseUrl: String,
    val format: ApiFormat,
    val keyUrl: String,
    val needsKey: Boolean = true,
)

object Providers {
    val DEMO = ProviderPreset(
        "mock", "Demo", "Offline scripted demo. Shows the interface, no real model.",
        "", ApiFormat.MOCK, "", needsKey = false,
    )

    val all: List<ProviderPreset> = listOf(
        ProviderPreset(
            "openrouter", "OpenRouter", "One key for hundreds of models, with live prices",
            "https://openrouter.ai/api/v1", ApiFormat.OPENAI, "openrouter.ai/keys",
        ),
        ProviderPreset(
            "anthropic", "Anthropic", "Claude models, direct",
            "https://api.anthropic.com/v1", ApiFormat.ANTHROPIC, "console.anthropic.com",
        ),
        ProviderPreset(
            "openai", "OpenAI", "GPT models, direct",
            "https://api.openai.com/v1", ApiFormat.OPENAI, "platform.openai.com/api-keys",
        ),
        ProviderPreset(
            "google", "Google Gemini", "Gemini through its OpenAI-compatible endpoint",
            "https://generativelanguage.googleapis.com/v1beta/openai", ApiFormat.OPENAI, "aistudio.google.com/apikey",
        ),
        // OpenCode moved its gateways behind /inference. The old /zen prefix still answers /models, but
        // the per-model routes (Gemini's /models/{id}:streamGenerateContent) fall through to the website's
        // 404 page there — that is the "Wrong base URL" 404 in chats.
        ProviderPreset(
            "opencode", "OpenCode Zen", "OpenCode's pay-as-you-go model gateway",
            "https://opencode.ai/inference/v1", ApiFormat.OPENAI, "opencode.ai/auth",
        ),
        ProviderPreset(
            "opencode-go", "OpenCode Go", "OpenCode's subscription plan with open models",
            "https://opencode.ai/inference/go/v1", ApiFormat.OPENAI, "opencode.ai/auth",
        ),
        ProviderPreset(
            "cline", "Cline", "ClinePass subscription models (no per-token cost) plus Cline's pay-per-token catalog",
            "https://api.cline.bot/api/v1", ApiFormat.OPENAI, "app.cline.bot",
        ),
        ProviderPreset(
            "custom", "Custom", "Any OpenAI-compatible server: Groq, DeepSeek, LM Studio, Ollama…",
            "", ApiFormat.OPENAI, "", needsKey = false,
        ),
    )

    val withDemo: List<ProviderPreset> = all + DEMO

    fun byId(id: String): ProviderPreset? = withDemo.firstOrNull { it.id == id }
}

/**
 * Format for one model. Models carry their own format when the catalog says so (OpenCode's gateways
 * route Claude/MiniMax/Qwen to the Anthropic API, GPT/Grok to the Responses API, Gemini to Google's).
 * Without catalog data, the model name decides for OpenCode, and the provider's format otherwise.
 */
fun apiFormatFor(preset: ProviderPreset, model: ModelInfo): ApiFormat {
    model.apiFormat?.let { return it }
    if (preset.id != "opencode" && preset.id != "opencode-go") return preset.format
    val id = model.id.lowercase()
    return when {
        id.startsWith("claude") || id.startsWith("minimax") || id.startsWith("qwen") -> ApiFormat.ANTHROPIC
        id.startsWith("gpt") || id.startsWith("grok") || id.startsWith("muse") -> ApiFormat.RESPONSES
        id.startsWith("gemini") -> ApiFormat.GOOGLE
        else -> ApiFormat.OPENAI
    }
}

/**
 * A model as reported by its provider. Null means the provider didn't say,
 * and the UI shows it as unknown rather than guessing.
 */
data class ModelInfo(
    val id: String,
    val name: String,
    val providerId: String,
    val contextTokens: Int? = null,
    val maxOutputTokens: Int? = null,
    val inputs: Set<Modality>? = null,
    val outputs: Set<Modality>? = null,
    /** US dollars per 1M tokens. */
    val inputPerM: Double? = null,
    val outputPerM: Double? = null,
    /** Cache read / write prices per 1M tokens, when the provider publishes them. */
    val cacheReadPerM: Double? = null,
    val cacheWritePerM: Double? = null,
    /**
     * Subscription models (ClinePass) cost nothing per token. These are the pay-per-token list prices of the same
     * model, used only to show what the tokens would have cost ("API value"); never charged.
     */
    val refInputPerM: Double? = null,
    val refOutputPerM: Double? = null,
    val refCacheReadPerM: Double? = null,
    val refCacheWritePerM: Double? = null,
    val reasoning: Boolean? = null,
    val thinking: ThinkingMode = ThinkingMode.UNKNOWN,
    /** Reasoning levels the provider says this model accepts (Anthropic reports them); null when it did not say. */
    val efforts: Set<ReasoningLevel>? = null,
    /** Where metadata the provider didn't report came from, if anywhere. */
    val metaSource: String? = null,
    /** Per-model wire format, when it differs from the provider's (see [apiFormatFor]). */
    val apiFormat: ApiFormat? = null,
) {
    /** "anthropic" for "anthropic/claude-x", null for ids without a vendor prefix. */
    val vendor: String? get() = id.substringBefore('/', "").ifBlank { null }
}

object DemoModels {
    private val ALL_INPUTS = Modality.entries.toSet()

    val list: List<ModelInfo> = listOf(
        ModelInfo(
            id = "demo-all-inputs", name = "Demo · all inputs", providerId = "mock",
            contextTokens = 1_000_000, maxOutputTokens = 8_000,
            inputs = ALL_INPUTS, outputs = setOf(Modality.TEXT),
            inputPerM = 0.0, outputPerM = 0.0, reasoning = true, thinking = ThinkingMode.NONE,
        ),
        ModelInfo(
            id = "demo-text-only", name = "Demo · text only", providerId = "mock",
            contextTokens = 32_000, maxOutputTokens = 8_000,
            inputs = setOf(Modality.TEXT), outputs = setOf(Modality.TEXT),
            inputPerM = 0.0, outputPerM = 0.0, reasoning = false, thinking = ThinkingMode.NONE,
        ),
    )
}

// ------------------------------------------------------------------ attachments

enum class AttachmentKind { TEXT, IMAGE, PDF, AUDIO, VIDEO, OTHER }

data class Attachment(
    val id: String,
    val uri: String,
    val name: String,
    val mime: String,
    val sizeBytes: Long,
    val kind: AttachmentKind,
)

sealed interface AttachCheck {
    data object Ok : AttachCheck
    data class Blocked(val reason: String) : AttachCheck
}

private val TEXT_EXTENSIONS = setOf(
    "txt", "md", "markdown", "json", "yaml", "yml", "toml", "xml", "csv", "tsv", "log", "ini", "cfg", "conf",
    "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "html", "css", "scss", "sql", "sh", "bash", "gradle",
    "c", "h", "cpp", "hpp", "rs", "go", "rb", "php", "swift", "dart", "lua", "properties", "gitignore",
)

fun classifyAttachment(name: String, mime: String): AttachmentKind {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when {
        mime.startsWith("image/") -> AttachmentKind.IMAGE
        mime == "application/pdf" || ext == "pdf" -> AttachmentKind.PDF
        mime.startsWith("audio/") -> AttachmentKind.AUDIO
        mime.startsWith("video/") -> AttachmentKind.VIDEO
        mime.startsWith("text/") ||
            mime == "application/json" || mime == "application/xml" ||
            mime == "application/x-yaml" || mime == "application/javascript" ||
            ext in TEXT_EXTENSIONS -> AttachmentKind.TEXT
        else -> AttachmentKind.OTHER
    }
}

/**
 * The app imposes no limit on count or size. A file is only blocked when no route can read it.
 * Text is sent as plain text, so every model takes it. Everything else the model can't read natively
 * (archives, Word/Excel/PowerPoint and OpenDocument files, unknown types, and PDFs for a model without
 * PDF input) is opened by the read_attachment tool, so it is never blocked for its type. A PDF needs
 * either PDF input or image input (the tool renders its pages as pictures). If a provider doesn't
 * report capabilities, nothing is blocked and the API itself decides.
 */
fun checkAttachment(a: Attachment, m: ModelInfo?): AttachCheck {
    if (m == null) return AttachCheck.Ok
    val inputs = m.inputs ?: return AttachCheck.Ok
    val needed = when (a.kind) {
        AttachmentKind.TEXT, AttachmentKind.OTHER -> return AttachCheck.Ok
        AttachmentKind.PDF -> if (Modality.PDF in inputs || Modality.IMAGE in inputs) return AttachCheck.Ok else Modality.PDF
        AttachmentKind.IMAGE -> Modality.IMAGE
        AttachmentKind.AUDIO -> Modality.AUDIO
        AttachmentKind.VIDEO -> Modality.VIDEO
    }
    return if (needed in inputs) {
        AttachCheck.Ok
    } else {
        AttachCheck.Blocked("${m.name} has no ${needed.label.lowercase()} input. Switch model or remove the file.")
    }
}

// ------------------------------------------------------------------ cost

/**
 * Cost of one request. A provider-reported cost wins. Otherwise it's computed from the model's
 * published prices, using its cache prices when known and the usual discounts when not
 * (reads 0.1×, writes 1.25×, or 2× for Claude's 1-hour cache).
 */
fun priceUsage(u: Usage, m: ModelInfo?, longCacheTtl: Boolean): Usage {
    // ClinePass is a flat monthly plan: nothing is charged. The cost shown is what the same tokens would cost at the
    // model's pay-per-token list price (an estimate), or 0 when no list price is known.
    if (m != null && isSubscriptionModel(m)) {
        val inP = m.refInputPerM
        val outP = m.refOutputPerM
        if (inP == null || outP == null || !UsageMath.hasListPrice(inP, outP)) return u.copy(cost = 0.0, costEstimated = false, subscription = true)
        val usd = UsageMath.estimateUsd(u.uncached, u.cached, u.cacheWrite, u.output, inP, outP, m.refCacheReadPerM ?: (inP * 0.1), m.refCacheWritePerM ?: (inP * 1.25))
        return u.copy(cost = usd, costEstimated = true, subscription = true)
    }
    if (u.cost != null) return u
    val inP = m?.inputPerM ?: return u
    val outP = m.outputPerM ?: return u
    val claude = m.providerId == "anthropic" || m.id.contains("claude")
    val readP = m.cacheReadPerM ?: (inP * 0.1)
    val writeP = if (claude && longCacheTtl) inP * 2.0 else (m.cacheWritePerM ?: (inP * 1.25))
    val usd = UsageMath.estimateUsd(u.uncached, u.cached, u.cacheWrite, u.output, inP, outP, readP, writeP)
    return u.copy(cost = usd, costEstimated = true)
}

/** A copy of this model that also carries [other]'s list prices, when this one has none. */
fun ModelInfo.withReferencePricesFrom(other: ModelInfo?): ModelInfo =
    if (refInputPerM != null || other == null || other.refInputPerM == null) this
    else copy(refInputPerM = other.refInputPerM, refOutputPerM = other.refOutputPerM, refCacheReadPerM = other.refCacheReadPerM, refCacheWritePerM = other.refCacheWritePerM)

/** Models billed by a subscription rather than per token. */
fun isSubscriptionModel(m: ModelInfo): Boolean = m.providerId == "cline" && m.id.startsWith("cline-pass/")

// ------------------------------------------------------------------ formatting

fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> "size unknown"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
}

fun formatTokens(tokens: Int?): String = when {
    tokens == null -> "?"
    tokens >= 1_000_000 ->
        if (tokens % 1_000_000 == 0) "${tokens / 1_000_000}M"
        else String.format(Locale.US, "%.2f", tokens / 1_000_000.0).trimEnd('0').trimEnd('.') + "M"
    tokens >= 1000 -> "${tokens / 1000}K"
    else -> tokens.toString()
}

/** Large counts for summaries: 1,234 · 45.6K · 12.3M · 1.2B. */
fun formatCount(n: Long): String = when {
    n >= 1_000_000_000L -> String.format(Locale.US, "%.2fB", n / 1e9)
    n >= 1_000_000L -> String.format(Locale.US, "%.2fM", n / 1e6)
    n >= 10_000L -> String.format(Locale.US, "%.1fK", n / 1e3)
    else -> String.format(Locale.US, "%,d", n)
}

fun formatUsd(usd: Double?): String = when {
    usd == null -> "—"
    usd == 0.0 -> "$0.00"
    usd < 0.01 -> String.format(Locale.US, "$%.4f", usd)
    usd < 1.0 -> String.format(Locale.US, "$%.3f", usd)
    else -> String.format(Locale.US, "$%,.2f", usd)
}

fun formatPrice(perM: Double?): String = when {
    perM == null -> "—"
    perM == 0.0 -> "Free"
    perM < 0.1 -> String.format(Locale.US, "$%.3f", perM)
    else -> String.format(Locale.US, "$%.2f", perM)
}
