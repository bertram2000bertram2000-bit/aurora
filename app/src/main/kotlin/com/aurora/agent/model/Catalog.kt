package com.aurora.agent.model

enum class Modality(val label: String) {
    TEXT("Text"), IMAGE("Image"), PDF("PDF"), AUDIO("Audio"), VIDEO("Video")
}

data class ModelInfo(
    val id: String,
    val name: String,
    val providerId: String,
    val contextTokens: Int,
    val inputs: Set<Modality>,
    val outputs: Set<Modality>,
    /** US dollars per 1M tokens. 0.0 means free, null means unknown. */
    val inputPerM: Double?,
    val outputPerM: Double?,
    val reasoning: Boolean,
    /** Largest single attachment the API accepts, when it publishes one. Null means no known limit. */
    val maxAttachmentBytes: Long? = null,
)

data class ProviderInfo(
    val id: String,
    val name: String,
    val tagline: String,
    val models: List<ModelInfo>,
)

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
 * The app imposes no limit on how many files or how large. The only checks are what
 * the selected model can actually read, and any size cap its API publishes.
 * Text files are inlined as plain text, so every model accepts them.
 */
fun checkAttachment(a: Attachment, m: ModelInfo): AttachCheck {
    val needed = when (a.kind) {
        AttachmentKind.TEXT -> null
        AttachmentKind.IMAGE -> Modality.IMAGE
        AttachmentKind.PDF -> Modality.PDF
        AttachmentKind.AUDIO -> Modality.AUDIO
        AttachmentKind.VIDEO -> Modality.VIDEO
        AttachmentKind.OTHER ->
            return AttachCheck.Blocked("${m.name} can't read this file type. Put it in the workspace so the agent can use tools on it.")
    }
    if (needed != null && needed !in m.inputs) {
        return AttachCheck.Blocked("${m.name} has no ${needed.label.lowercase()} input. Switch model or remove the file.")
    }
    val cap = m.maxAttachmentBytes
    if (cap != null && a.sizeBytes > cap) {
        return AttachCheck.Blocked("Over the ${formatBytes(cap)} limit for ${m.name}.")
    }
    return AttachCheck.Ok
}

fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
}

// ------------------------------------------------------------------ catalog

fun formatContext(tokens: Int): String = when {
    tokens >= 1_000_000 -> if (tokens % 1_000_000 == 0) "${tokens / 1_000_000}M" else "%.1fM".format(tokens / 1_000_000.0)
    tokens >= 1000 -> "${tokens / 1000}K"
    else -> tokens.toString()
}

fun formatPrice(perM: Double?): String = when {
    perM == null -> "—"
    perM == 0.0 -> "Free"
    perM < 1.0 -> "$%.2f".format(perM)
    else -> "$%.2f".format(perM)
}

/**
 * SAMPLE DATA. Milestone 2 replaces this with live lists (OpenRouter's models endpoint reports
 * context length, modalities and pricing per model). Treat every number here as a placeholder.
 */
object Catalog {
    private val TEXT = setOf(Modality.TEXT)
    private val TEXT_IMG = setOf(Modality.TEXT, Modality.IMAGE)
    private val TEXT_IMG_PDF = setOf(Modality.TEXT, Modality.IMAGE, Modality.PDF)
    private val EVERYTHING = setOf(Modality.TEXT, Modality.IMAGE, Modality.PDF, Modality.AUDIO, Modality.VIDEO)
    private const val MB = 1024L * 1024L

    val providers: List<ProviderInfo> = listOf(
        ProviderInfo(
            "mock", "Mock", "Offline demo, no key needed",
            listOf(
                ModelInfo("mock-vision", "Mock Vision", "mock", 1_000_000, EVERYTHING, TEXT, 0.0, 0.0, true),
                ModelInfo("mock-text", "Mock Text-only", "mock", 32_000, TEXT, TEXT, 0.0, 0.0, false),
            ),
        ),
        ProviderInfo(
            "openrouter", "OpenRouter", "One key, hundreds of models",
            listOf(
                ModelInfo("anthropic/claude-sonnet-4.5", "Claude Sonnet 4.5", "openrouter", 200_000, TEXT_IMG_PDF, TEXT, 3.0, 15.0, true, 5 * MB),
                ModelInfo("openai/gpt-5", "GPT-5", "openrouter", 400_000, TEXT_IMG_PDF, TEXT, 1.25, 10.0, true),
                ModelInfo("google/gemini-2.5-pro", "Gemini 2.5 Pro", "openrouter", 1_000_000, EVERYTHING, TEXT, 1.25, 10.0, true),
                ModelInfo("deepseek/deepseek-chat-v3.1", "DeepSeek V3.1", "openrouter", 128_000, TEXT, TEXT, 0.30, 1.10, false),
                ModelInfo("meta-llama/llama-3.3-70b-instruct:free", "Llama 3.3 70B (free)", "openrouter", 128_000, TEXT, TEXT, 0.0, 0.0, false),
            ),
        ),
        ProviderInfo(
            "anthropic", "Anthropic", "Claude models, direct",
            listOf(
                ModelInfo("claude-opus-4-5", "Claude Opus 4.5", "anthropic", 200_000, TEXT_IMG_PDF, TEXT, 15.0, 75.0, true, 5 * MB),
                ModelInfo("claude-sonnet-4-5", "Claude Sonnet 4.5", "anthropic", 200_000, TEXT_IMG_PDF, TEXT, 3.0, 15.0, true, 5 * MB),
                ModelInfo("claude-haiku-4-5", "Claude Haiku 4.5", "anthropic", 200_000, TEXT_IMG_PDF, TEXT, 1.0, 5.0, true, 5 * MB),
            ),
        ),
        ProviderInfo(
            "openai", "OpenAI", "GPT models, direct",
            listOf(
                ModelInfo("gpt-5", "GPT-5", "openai", 400_000, TEXT_IMG_PDF, TEXT, 1.25, 10.0, true),
                ModelInfo("gpt-5-mini", "GPT-5 mini", "openai", 400_000, TEXT_IMG_PDF, TEXT, 0.25, 2.0, true),
            ),
        ),
        ProviderInfo(
            "google", "Google Gemini", "Gemini models, direct",
            listOf(
                ModelInfo("gemini-2.5-pro", "Gemini 2.5 Pro", "google", 1_000_000, EVERYTHING, TEXT, 1.25, 10.0, true),
                ModelInfo("gemini-2.5-flash", "Gemini 2.5 Flash", "google", 1_000_000, EVERYTHING, TEXT, 0.30, 2.50, true),
            ),
        ),
        ProviderInfo(
            "opencode", "OpenCode", "OpenCode-compatible gateway",
            listOf(
                ModelInfo("opencode/auto", "Auto (gateway default)", "opencode", 200_000, TEXT_IMG, TEXT, null, null, true),
            ),
        ),
    )

    val default: ModelInfo = providers.first().models.first()

    fun provider(id: String): ProviderInfo = providers.first { it.id == id }
}
