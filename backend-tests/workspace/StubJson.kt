// A small but real JSON reader/writer for the flat objects UndoStore keeps (strings, booleans, numbers).
package org.json

class JSONObject() {
    private val m = LinkedHashMap<String, Any?>()

    constructor(text: String) : this() {
        val t = text.trim()
        require(t.startsWith("{") && t.endsWith("}")) { "not an object" }
        var i = 1
        fun ws() { while (i < t.length && t[i].isWhitespace()) i++ }
        fun str(): String {
            require(t[i] == '"'); i++
            val sb = StringBuilder()
            while (t[i] != '"') {
                if (t[i] == '\\') {
                    i++
                    when (val c = t[i]) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                        'u' -> { sb.append(t.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                        else -> sb.append(c)
                    }
                } else sb.append(t[i])
                i++
            }
            i++
            return sb.toString()
        }
        ws()
        while (i < t.length - 1) {
            ws(); if (t[i] == '}') break
            val k = str(); ws(); require(t[i] == ':'); i++; ws()
            val v: Any? = when {
                t[i] == '"' -> str()
                t.startsWith("true", i) -> { i += 4; true }
                t.startsWith("false", i) -> { i += 5; false }
                t.startsWith("null", i) -> { i += 4; null }
                else -> { val st = i; while (i < t.length && (t[i].isDigit() || t[i] == '-' || t[i] == '.')) i++; t.substring(st, i).toLong() }
            }
            m[k] = v; ws()
            if (t[i] == ',') i++
        }
    }

    fun put(k: String, v: Any?): JSONObject { m[k] = v; return this }
    fun has(k: String) = m.containsKey(k)
    fun getString(k: String): String = m[k] as? String ?: throw RuntimeException("no $k")
    fun getBoolean(k: String): Boolean = m[k] as? Boolean ?: throw RuntimeException("no $k")
    fun optBoolean(k: String, d: Boolean): Boolean = m[k] as? Boolean ?: d
    fun optLong(k: String, d: Long): Long = (m[k] as? Number)?.toLong() ?: d

    override fun toString(): String = m.entries.joinToString(",", "{", "}") { (k, v) ->
        "\"${esc(k)}\":" + when (v) { null -> "null"; is String -> "\"${esc(v)}\""; else -> v.toString() }
    }

    private fun esc(s: String) = buildString {
        for (c in s) when (c) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\t' -> append("\\t"); '\r' -> append("\\r")
            else -> if (c < ' ') append(String.format("\\u%04x", c.code)) else append(c)
        }
    }
}
