package com.aurora.agent.model

/**
 * How hard a model thinks before it answers, chosen by the person. [AUTO] adds nothing to the request: the model's own default,
 * exactly as before this setting existed. The other levels are translated per provider (see `provider/Reasoning.kt`) into whatever
 * that provider's API calls it: effort, thinking level, thinking budget.
 */
enum class ReasoningLevel(val id: String, val label: String, val blurb: String) {
    AUTO("auto", "Auto", "The model's own default"),
    OFF("off", "Off", "Ask for no extra thinking (a few models always think)"),
    LOW("low", "Low", "Quick answers, least thinking"),
    MEDIUM("medium", "Medium", "Balanced"),
    HIGH("high", "High", "Think carefully"),
    XHIGH("xhigh", "Extra high", "Hard, long problems"),
    MAX("max", "Max", "As much thinking as the model allows");

    /** One of the five levels that asks for a particular amount of thinking (not Auto, not Off). */
    val asksForThinking: Boolean get() = this != AUTO && this != OFF

    companion object {
        /** The level saved under [raw] (its id or its name); Auto for anything else, so a bad or missing value is harmless. */
        fun parse(raw: String?): ReasoningLevel {
            val s = raw?.trim().orEmpty()
            return entries.firstOrNull { it.id.equals(s, ignoreCase = true) || it.name.equals(s, ignoreCase = true) } ?: AUTO
        }
    }
}
