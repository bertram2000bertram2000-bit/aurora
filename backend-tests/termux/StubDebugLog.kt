package com.aurora.agent.provider

object DebugLog {
    val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
    fun info(kind: String, title: String, fields: List<Pair<String, String>> = emptyList(), details: String? = null) { lines.add("INFO $kind $title") }
    fun warn(kind: String, title: String, fields: List<Pair<String, String>> = emptyList(), details: String? = null) { lines.add("WARN $kind $title") }
    fun error(kind: String, title: String, fields: List<Pair<String, String>> = emptyList(), details: String? = null) { lines.add("ERROR $kind $title") }
}
