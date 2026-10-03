package com.aurora.agent.plugins

import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.ReasoningLevel

/**
 * The model-preset chips a plugin contributes: `contributes.presets` is `[{name, model, reasoning}]`.
 * The picker shows the resolved list and matches a preset's model against the fetched model lists;
 * both halves are pure functions here so the rules are testable without the UI.
 */
object PluginPresets {

    /** One preset ready to show: [reasoning] parsed, [pluginId] for the note when nothing matches. */
    data class Resolved(val pluginId: String, val name: String, val model: String, val reasoning: ReasoningLevel)

    /**
     * The presets of every enabled plugin, in registry order. A later plugin's preset with the same
     * name replaces the earlier one, so the visible list never has two chips with one name.
     */
    fun resolve(plugins: List<PluginRegistry.PluginInfo>): List<Resolved> {
        val byName = LinkedHashMap<String, Resolved>()
        for (p in plugins) {
            if (!p.enabled) continue
            for (preset in p.manifest.contributes.presets) {
                byName[preset.name] = Resolved(p.manifest.id, preset.name, preset.model, ReasoningLevel.parse(preset.reasoning))
            }
        }
        return byName.values.toList()
    }

    /** The model a preset names: exact id, id without its vendor prefix, then the display name. */
    fun match(preset: Resolved, models: List<ModelInfo>): ModelInfo? =
        models.firstOrNull { it.id.equals(preset.model, ignoreCase = true) }
            ?: models.firstOrNull { it.id.substringAfter('/').equals(preset.model.substringAfter('/'), ignoreCase = true) }
            ?: models.firstOrNull { it.name.equals(preset.model, ignoreCase = true) }
}
