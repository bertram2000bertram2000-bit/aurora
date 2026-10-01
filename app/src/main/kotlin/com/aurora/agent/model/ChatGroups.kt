package com.aurora.agent.model

import java.util.Calendar

/** A titled run of chats in the sidebar: "Today", "Yesterday", "Previous 7 days", … */
data class ChatGroup(val label: String, val chats: List<ChatSummary>)

/**
 * Sorts chats newest first and splits them by how long ago they were last used, the way the
 * sidebar shows them. [query] keeps only chats whose title contains it (case-insensitive).
 */
fun groupChats(chats: List<ChatSummary>, query: String = "", now: Long = System.currentTimeMillis()): List<ChatGroup> {
    val q = query.trim()
    val list = chats
        .filter { q.isEmpty() || it.title.contains(q, ignoreCase = true) }
        .sortedByDescending { it.updatedAt }
    if (list.isEmpty()) return emptyList()
    val cal = Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    val today = cal.timeInMillis
    cal.add(Calendar.DAY_OF_YEAR, -1)
    val yesterday = cal.timeInMillis
    cal.add(Calendar.DAY_OF_YEAR, -6)
    val week = cal.timeInMillis
    cal.timeInMillis = today
    cal.add(Calendar.DAY_OF_YEAR, -30)
    val month = cal.timeInMillis
    val order = listOf("Today", "Yesterday", "Previous 7 days", "Previous 30 days", "Older")
    val buckets = list.groupBy { c ->
        when {
            c.updatedAt >= today -> order[0]
            c.updatedAt >= yesterday -> order[1]
            c.updatedAt >= week -> order[2]
            c.updatedAt >= month -> order[3]
            else -> order[4]
        }
    }
    return order.mapNotNull { label -> buckets[label]?.let { ChatGroup(label, it) } }
}
