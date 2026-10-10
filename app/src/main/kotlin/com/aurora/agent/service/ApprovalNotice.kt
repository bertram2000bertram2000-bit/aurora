package com.aurora.agent.service

import java.net.URLEncoder

/**
 * What the approval notification says and how its Accept and Deny buttons find their request. Plain Kotlin on purpose (no Android
 * classes), so the text, the ids and the button addresses are tested on a computer (backend-tests/approval).
 */
object ApprovalNotice {
    const val ACTION = "com.aurora.agent.APPROVAL_DECISION"
    const val EXTRA_CHAT = "chat"
    const val EXTRA_TOOL = "tool"
    const val EXTRA_APPROVE = "approve"

    /** Approval notifications start here, clear of the progress (1) and question (2) notifications. */
    const val BASE_ID = 1000
    private const val SPAN = 1_000_000
    private const val LINE_MAX = 160
    private const val LINES_MAX = 6
    private const val TOTAL_MAX = 700

    /** One notification per waiting request, so answering one leaves the others standing. Stable for the same request. */
    fun notificationId(chatId: String, toolId: String): Int = BASE_ID + Math.floorMod("$chatId/$toolId".hashCode(), SPAN)

    fun isApprovalId(id: Int): Boolean = id >= BASE_ID

    /**
     * The address that makes the Accept and the Deny button two different PendingIntents (Android treats intents that differ
     * only in extras as the same one, so the second button would silently replace the first).
     */
    fun addressFor(chatId: String, toolId: String, approve: Boolean): String =
        "aurora-approval://decision/" + URLEncoder.encode(chatId, "UTF-8") + "/" + URLEncoder.encode(toolId, "UTF-8") + "/" + (if (approve) "accept" else "deny")

    /** The one line shown collapsed. */
    fun headline(summary: String): String = clip(summary.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim(), 100).ifEmpty { "A tool is waiting" }

    /** The expanded text: what it wants to do, then the first lines of what it would run or change. */
    fun detail(summary: String, preview: List<String>): String {
        val head = headline(summary)
        val body = preview.map { it.replace('\r', ' ').trim() }.filter { it.isNotEmpty() }
        val shown = body.take(LINES_MAX).map { clip(it, LINE_MAX) }
        val sb = StringBuilder(head)
        for (l in shown) {
            if (sb.length + l.length + 1 > TOTAL_MAX) { sb.append("\n…"); return sb.toString() }
            sb.append('\n').append(l)
        }
        if (body.size > shown.size) sb.append("\n… ${body.size - shown.size} more")
        return sb.toString()
    }

    private fun clip(s: String, n: Int): String = if (s.length <= n) s else s.take(n - 1) + "…"
}
