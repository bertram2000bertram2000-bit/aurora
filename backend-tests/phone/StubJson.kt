// A small but real JSON reader/writer (objects, arrays, strings, numbers, booleans, null): enough for tool schemas and arguments.
package org.json

class JSONArray() {
    internal val items = ArrayList<Any?>()
    constructor(text: String) : this() {
        val v = Reader(text).value()
        require(v is JSONArray) { "not an array" }
        items.addAll(v.items)
    }
    fun put(v: Any?): JSONArray { items.add(v); return this }
    fun length(): Int = items.size
    fun opt(i: Int): Any? = items.getOrNull(i)
    fun optString(i: Int): String = items.getOrNull(i)?.let { if (it === JSONObject.NULL) "" else it.toString() } ?: ""
    fun optJSONObject(i: Int): JSONObject? = items.getOrNull(i) as? JSONObject
    override fun toString(): String = items.joinToString(",", "[", "]") { write(it) }
}

class JSONObject() {
    private val m = LinkedHashMap<String, Any?>()
    constructor(text: String) : this() {
        val v = Reader(text).value()
        require(v is JSONObject) { "not an object" }
        m.putAll(v.m)
    }
    fun put(k: String, v: Any?): JSONObject { m[k] = v; return this }
    fun remove(k: String) { m.remove(k) }
    fun has(k: String) = m.containsKey(k)
    fun isNull(k: String) = !m.containsKey(k) || m[k] == null || m[k] === NULL
    fun opt(k: String): Any? = m[k]
    fun optString(k: String): String = if (isNull(k)) "" else m[k].toString()
    fun optString(k: String, d: String): String = if (isNull(k)) d else m[k].toString()
    fun optInt(k: String, d: Int): Int = (m[k] as? Number)?.toInt() ?: (m[k] as? String)?.toIntOrNull() ?: d
    fun optInt(k: String): Int = optInt(k, 0)
    fun optDouble(k: String, d: Double): Double = (m[k] as? Number)?.toDouble() ?: (m[k] as? String)?.toDoubleOrNull() ?: d
    fun optLong(k: String, d: Long): Long = (m[k] as? Number)?.toLong() ?: (m[k] as? String)?.toLongOrNull() ?: d
    fun getLong(k: String): Long = (m[k] as? Number)?.toLong() ?: m[k].toString().toLong()
    fun optBoolean(k: String, d: Boolean): Boolean = m[k] as? Boolean ?: d
    fun optBoolean(k: String): Boolean = optBoolean(k, false)
    fun optJSONArray(k: String): JSONArray? = m[k] as? JSONArray
    fun optJSONObject(k: String): JSONObject? = m[k] as? JSONObject
    fun getString(k: String): String = if (isNull(k)) throw RuntimeException("no $k") else m[k].toString()
    fun keys(): Iterator<String> = m.keys.iterator()
    override fun toString(): String = m.entries.joinToString(",", "{", "}") { (k, v) -> write(k) + ":" + write(v) }

    companion object { val NULL = Any() }
}

private fun write(v: Any?): String = when (v) {
    null -> "null"
    JSONObject.NULL -> "null"
    is String -> "\"" + v.flatMap { c ->
        when (c) {
            '"' -> "\\\"".toList(); '\\' -> "\\\\".toList(); '\n' -> "\\n".toList(); '\t' -> "\\t".toList(); '\r' -> "\\r".toList()
            else -> if (c < ' ') String.format("\\u%04x", c.code).toList() else listOf(c)
        }
    }.joinToString("") + "\""
    else -> v.toString()
}

private class Reader(val s: String) {
    var i = 0
    fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
    fun value(): Any? {
        ws()
        return when {
            s[i] == '{' -> obj()
            s[i] == '[' -> arr()
            s[i] == '"' -> str()
            s.startsWith("true", i) -> { i += 4; true }
            s.startsWith("false", i) -> { i += 5; false }
            s.startsWith("null", i) -> { i += 4; JSONObject.NULL }
            else -> { val st = i; while (i < s.length && (s[i].isDigit() || s[i] in "-+.eE")) i++; s.substring(st, i).toDouble().let { if (it % 1.0 == 0.0) it.toInt() else it } }
        }
    }
    fun obj(): JSONObject {
        val o = JSONObject(); i++; ws()
        if (s[i] == '}') { i++; return o }
        while (true) {
            ws(); val k = str(); ws(); require(s[i] == ':'); i++
            o.put(k, value()); ws()
            if (s[i] == ',') { i++; continue }
            require(s[i] == '}'); i++; return o
        }
    }
    fun arr(): JSONArray {
        val a = JSONArray(); i++; ws()
        if (s[i] == ']') { i++; return a }
        while (true) {
            a.put(value()); ws()
            if (s[i] == ',') { i++; continue }
            require(s[i] == ']'); i++; return a
        }
    }
    fun str(): String {
        require(s[i] == '"'); i++
        val b = StringBuilder()
        while (s[i] != '"') {
            if (s[i] == '\\') {
                i++
                when (val c = s[i]) {
                    'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r')
                    'u' -> { b.append(s.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                    else -> b.append(c)
                }
            } else b.append(s[i])
            i++
        }
        i++
        return b.toString()
    }
}
