package com.aurora.agent.service

/**
 * The optional CARTO basemaps key (carto.com/basemaps/apikey). CARTO wants it as ?key= on every
 * tile URL under basemaps.cartocdn.com; without one the same URLs still work within CARTO's free
 * limits. Callers try [keyed] first and fall back to the plain URL when the keyed one fails.
 */
object MapTiles {
    /** Vault entry for the key. */
    const val CARTO_KEY_ID = "carto-basemaps"

    @Volatile var cartoKey: String? = null

    /** [url] with the CARTO key appended, or null when no key is set. */
    fun keyed(url: String): String? {
        val k = cartoKey?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val sep = if (url.contains('?')) "&" else "?"
        return url + sep + "key=" + java.net.URLEncoder.encode(k, "UTF-8")
    }

    /** CARTO's own keys look like "cb1_…"; anything starting "cb" with no spaces is taken as one. */
    fun looksLikeCartoKey(key: String): Boolean {
        val k = key.trim()
        return k.startsWith("cb") && k.length >= 12 && k.none { it.isWhitespace() }
    }
}
