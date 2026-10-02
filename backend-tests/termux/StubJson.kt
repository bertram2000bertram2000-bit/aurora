package org.json

/** Flat JSON only (strings, numbers, booleans, null), which is all the bridge protocol uses. */
class JSONObject() {
    private val m = LinkedHashMap<String, Any?>()
    constructor(text: String) : this() { Parser(text).obj(m) }
    fun put(k: String, v: Any?): JSONObject { m[k] = v; return this }
    fun isNull(k: String) = !m.containsKey(k) || m[k] == null
    fun optString(k: String): String = (m[k] as? String) ?: ""
    fun optInt(k: String): Int = (m[k] as? Number)?.toInt() ?: 0
    fun optInt(k: String, d: Int): Int = (m[k] as? Number)?.toInt() ?: d
    fun optBoolean(k: String, d: Boolean): Boolean = (m[k] as? Boolean) ?: d
    override fun toString(): String = m.entries.joinToString(",", "{", "}") { (k, v) ->
        "\"$k\":" + when (v) { null -> "null"; is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""; else -> v.toString() }
    }

    private class Parser(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun obj(into: MutableMap<String, Any?>) {
            ws(); require(s[i] == '{'); i++; ws()
            if (s[i] == '}') { i++; return }
            while (true) {
                ws(); val k = str(); ws(); require(s[i] == ':'); i++; ws()
                into[k] = value(); ws()
                if (s[i] == ',') { i++; continue }
                require(s[i] == '}'); i++; return
            }
        }
        fun value(): Any? = when {
            s[i] == '"' -> str()
            s.startsWith("true", i) -> { i += 4; true }
            s.startsWith("false", i) -> { i += 5; false }
            s.startsWith("null", i) -> { i += 4; null }
            else -> { val st = i; while (i < s.length && (s[i].isDigit() || s[i] in "-+.eE")) i++; s.substring(st, i).toDouble().let { if (it % 1.0 == 0.0) it.toInt() else it } }
        }
        fun str(): String {
            require(s[i] == '"'); i++
            val b = StringBuilder()
            while (s[i] != '"') {
                if (s[i] == '\\') { i++; b.append(when (s[i]) { 'n' -> '\n'; 't' -> '\t'; else -> s[i] }) } else b.append(s[i])
                i++
            }
            i++; return b.toString()
        }
    }
}
