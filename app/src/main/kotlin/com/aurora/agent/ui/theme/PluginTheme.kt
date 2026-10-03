package com.aurora.agent.ui.theme

import com.aurora.agent.plugins.PluginRegistry

/**
 * Works out the app's colours when plugins contribute a theme. Pure data in, plain numbers out: the
 * Compose side ([Aurora]) turns the slots into `Color`s, and the tests exercise the rules here.
 *
 * A plugin's `contributes.theme.colors` names the 13 slots of the stock palette. Only plugins that
 * are enabled right now take part, so the boot window and safe mode restore the stock palette the
 * moment they are active. Plugins apply in registry order and the last one to name a slot wins.
 * Nothing is merged with partial trust: a slot value that somehow is not a hex colour is skipped.
 */
object PluginThemeResolver {

    /**
     * Slot name to packed 0xAARRGGBB. Empty means "stock palette": no plugin themes it, or safe
     * mode / the boot window is active.
     */
    fun resolve(plugins: List<PluginRegistry.PluginInfo>, safeMode: Boolean, bootGrace: Int): Map<String, Long> {
        if (safeMode || bootGrace > 0) return emptyMap()
        val out = HashMap<String, Long>()
        for (p in plugins) {
            if (!p.enabled) continue
            val colors = p.manifest.contributes.theme?.colors ?: continue
            for ((slot, hex) in colors) {
                parseHex(hex)?.let { out[slot] = it }
            }
        }
        return out
    }

    /** `#RRGGBB` (opaque) or `#AARRGGBB`; null for anything else, so bad input is never drawn. */
    fun parseHex(value: String): Long? {
        val hex = value.removePrefix("#")
        if (hex.length != 6 && hex.length != 8) return null
        val digits = hex.toLongOrNull(16) ?: return null
        return if (hex.length == 6) 0xFF000000L or digits else digits
    }
}
