package com.aurora.agent.tools

import com.aurora.agent.model.DiffLine

/**
 * One-hunk line diff: strips the common prefix and suffix, shows what changed in between with
 * [context] lines around it. Linear time, which matters for big files on a phone.
 */
fun lineDiff(old: String, new: String, context: Int = 3, maxLines: Int = 400): List<DiffLine> {
    val a = if (old.isEmpty()) emptyList() else old.split("\n")
    val b = if (new.isEmpty()) emptyList() else new.split("\n")
    var prefix = 0
    while (prefix < a.size && prefix < b.size && a[prefix] == b[prefix]) prefix++
    var suffix = 0
    while (suffix < a.size - prefix && suffix < b.size - prefix &&
        a[a.size - 1 - suffix] == b[b.size - 1 - suffix]
    ) suffix++
    if (prefix == a.size && prefix == b.size) return emptyList()

    val out = ArrayList<DiffLine>()
    val ctxStart = (prefix - context).coerceAtLeast(0)
    if (ctxStart > 0) out += DiffLine(DiffLine.Kind.GAP, "… $ctxStart unchanged lines")
    for (i in ctxStart until prefix) out += DiffLine(DiffLine.Kind.CONTEXT, a[i])
    for (i in prefix until a.size - suffix) out += DiffLine(DiffLine.Kind.REMOVE, a[i])
    for (i in prefix until b.size - suffix) out += DiffLine(DiffLine.Kind.ADD, b[i])
    val tailEnd = (a.size - suffix + context).coerceAtMost(a.size)
    for (i in a.size - suffix until tailEnd) out += DiffLine(DiffLine.Kind.CONTEXT, a[i])
    if (tailEnd < a.size) out += DiffLine(DiffLine.Kind.GAP, "… ${a.size - tailEnd} unchanged lines")

    if (out.size <= maxLines) return out
    val hidden = out.size - maxLines
    return out.take(maxLines) + DiffLine(DiffLine.Kind.GAP, "… $hidden more changed lines")
}

fun diffStats(diff: List<DiffLine>): String {
    val add = diff.count { it.kind == DiffLine.Kind.ADD }
    val del = diff.count { it.kind == DiffLine.Kind.REMOVE }
    return "+$add −$del"
}
