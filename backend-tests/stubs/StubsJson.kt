package org.json

class JSONArray {
    private val items = ArrayList<Any?>()
    fun put(v: Any?): JSONArray { items.add(v); return this }
    fun length(): Int = items.size
    fun optString(i: Int): String = (items.getOrNull(i) as? String) ?: ""
}

class JSONObject {
    private val m = LinkedHashMap<String, Any?>()
    fun put(k: String, v: Any?): JSONObject { m[k] = v; return this }
    fun optString(k: String): String = (m[k] as? String) ?: ""
    fun optBoolean(k: String, d: Boolean): Boolean = (m[k] as? Boolean) ?: d
    fun optJSONArray(k: String): JSONArray? = m[k] as? JSONArray
    fun has(k: String): Boolean = m.containsKey(k)
    override fun toString(): String = m.toString()
}
