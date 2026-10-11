package com.aurora.agent.ui.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.agent.model.ContextLevel
import com.aurora.agent.model.ContextStats
import com.aurora.agent.model.RequestLine
import com.aurora.agent.model.formatCount
import com.aurora.agent.model.formatTokens
import com.aurora.agent.model.formatUsd
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlin.math.roundToInt

private fun levelColor(level: ContextLevel): Color = when (level) {
    ContextLevel.OK -> Aurora.Cyan
    ContextLevel.WARM -> Aurora.Amber
    ContextLevel.HOT -> Aurora.Danger
}

/** The number in the ring: percent of the window, "<1" for a sliver, tokens when the window is unknown, a dash with no data. */
private fun ringLabel(s: ContextStats): String {
    if (!s.known) return "–"
    val f = s.fraction ?: return formatTokens(s.used)
    val p = (f * 100).roundToInt()
    return if (p == 0) "<1" else p.toString()
}

private fun money(v: Double?, estimated: Boolean): String = (if (estimated && v != null) "≈" else "") + formatUsd(v)

/**
 * A small ring that fills as the chat uses up the model's context window. It turns amber at 60% and red at 85%.
 * Tapping it opens [ContextSheet].
 */
@Composable
fun ContextRing(stats: ContextStats, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val sweep by animateFloatAsState(
        targetValue = (stats.fraction ?: 0.0).toFloat(),
        animationSpec = tween(450),
        label = "contextFill",
    )
    val color = levelColor(stats.level)
    val track = Color.White.copy(alpha = 0.14f)
    Box(
        modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(Aurora.Panel.copy(alpha = 0.78f), CircleShape)
            .border(1.dp, Color.White.copy(alpha = 0.12f), CircleShape)
            .clickable(onClickLabel = "Show context details", onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize().padding(4.dp)) {
            val stroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            val inset = stroke.width / 2f
            val topLeft = Offset(inset, inset)
            val arcSize = Size(size.width - stroke.width, size.height - stroke.width)
            drawArc(
                color = track, startAngle = 0f, sweepAngle = 360f, useCenter = false,
                topLeft = topLeft, size = arcSize, style = stroke,
            )
            if (sweep > 0.001f) {
                drawArc(
                    color = color, startAngle = -90f, sweepAngle = 360f * sweep, useCenter = false,
                    topLeft = topLeft, size = arcSize, style = stroke,
                )
            }
        }
        Text(ringLabel(stats), fontSize = 9.sp, color = if (stats.known) Aurora.Ink else Aurora.InkFaint, maxLines = 1)
    }
}

/** One slice of the context bar and its legend line. */
private class Slice(val label: String, val tokens: Int, val color: Color)

/**
 * The breakdown behind the ring: what fills the window right now, how well the cache is working, what this chat has cost,
 * and the most recent requests. [modelName] is the model the chat uses now.
 */
@Composable
fun ContextSheet(
    stats: ContextStats,
    modelName: String?,
    onDismiss: () -> Unit,
    cacheNote: String? = null,
    cacheNoteAt: Long = 0L,
    onCompact: (() -> Unit)? = null,
) {
    AuroraSheet(onDismiss = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.padding(start = 4.dp)) {
                Text("Context", style = MaterialTheme.typography.titleLarge, color = Aurora.Ink)
                Text(modelName ?: "No model chosen", style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
            }

            WindowCard(stats)
            if (onCompact != null && stats.requests > 0) CompactCard(stats, onCompact)
            if (stats.requests > 0 && stats.inputTotal > 0) CacheCard(stats, modelName, cacheNote, cacheNoteAt)
            if (stats.requests > 0) CostCard(stats)
            if (stats.recent.isNotEmpty()) RecentCard(stats)

            Text(
                "Sizes are what the provider reported for the last request, not an estimate from the text.",
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.InkFaint,
                modifier = Modifier.padding(start = 4.dp, bottom = 12.dp),
            )
        }
    }
}

/** /compact from the sheet: what it does, and a button. Stronger wording once the window is getting full. */
@Composable
private fun CompactCard(s: ContextStats, onCompact: () -> Unit) {
    SheetCard("Compact") {
        Text(
            when (s.level) {
                ContextLevel.HOT, ContextLevel.WARM ->
                    "The window is filling up. Compacting has the model write a handover summary of the whole chat and then work from it, so later requests are smaller, faster and cheaper."
                ContextLevel.OK ->
                    "Has the model write a handover summary of the chat and continue from it instead of the full history. You can also type /compact, optionally followed by what to keep in detail."
            },
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkDim,
        )
        androidx.compose.material3.TextButton(onClick = onCompact) {
            Text("Compact now", color = if (s.level == ContextLevel.OK) Aurora.Cyan else Aurora.Amber)
        }
    }
}

@Composable
private fun SheetCard(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(16.dp), tint = 0.45f)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionLabel(title)
        content()
    }
}

@Composable
private fun WindowCard(s: ContextStats) {
    val color = levelColor(s.level)
    SheetCard("Window") {
        if (!s.known) {
            Text("No usage yet", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
            Text(
                "The numbers appear after the model's first reply. Some servers never report them.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
            )
            return@SheetCard
        }
        val f = s.fraction
        Row(verticalAlignment = Alignment.Bottom) {
            if (f != null) {
                Text("${(f * 100).roundToInt()}%", style = MaterialTheme.typography.titleLarge, color = color)
                Spacer(Modifier.width(10.dp))
                Text(
                    "${formatTokens(s.used)} of ${formatTokens(s.window)} tokens",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Aurora.InkDim,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            } else {
                Text("${formatTokens(s.used)} tokens", style = MaterialTheme.typography.titleLarge, color = Aurora.Ink)
            }
        }
        if (f == null) {
            Text(
                "This model did not report its context size, so the ring cannot fill.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
            )
        }

        val free = s.free
        val slices = buildList<Slice> {
            add(Slice("Read from cache", s.lastCached, Aurora.Mint))
            add(Slice("Written to cache", s.lastCacheWrite, Aurora.Amber))
            add(Slice("New input", s.lastUncached, Aurora.Cyan))
            add(Slice("Last reply", s.lastOutput, Aurora.Violet))
            if (free != null) add(Slice("Free", free, Color.White.copy(alpha = 0.14f)))
        }
        val shown = slices.filter { it.tokens > 0 }
        if (shown.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(50)),
            ) {
                for (slice in shown) {
                    Box(Modifier.weight(slice.tokens.toFloat()).fillMaxHeight().background(slice.color))
                }
            }
        }
        val base = (s.window ?: s.used).coerceAtLeast(1)
        for (slice in slices) {
            LegendRow(slice.color, slice.label, formatTokens(slice.tokens), pctOf(slice.tokens, base))
        }
        if (s.level == ContextLevel.HOT) {
            Text(
                "Almost full. A new chat keeps replies faster and cheaper.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.Danger,
            )
        } else if (s.level == ContextLevel.WARM) {
            Text(
                "Getting full. Long chats cost more with every request.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.Amber,
            )
        }
    }
}

private fun pctOf(tokens: Int, base: Int): String {
    if (tokens <= 0) return "0%"
    val p = tokens * 100.0 / base
    return if (p < 1.0) "<1%" else "${p.roundToInt()}%"
}

@Composable
private fun LegendRow(color: Color, label: String, tokens: String, percent: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).background(color, CircleShape))
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, modifier = Modifier.weight(1f))
        Text(tokens, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink)
        Text(
            percent,
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkFaint,
            textAlign = TextAlign.End,
            modifier = Modifier.width(44.dp),
        )
    }
}

@Composable
private fun StatRow(label: String, value: String, valueColor: Color = Aurora.Ink) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Aurora.InkDim, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = valueColor)
    }
}

@Composable
private fun CacheCard(s: ContextStats, modelName: String?, missNote: String?, missAt: Long) {
    val rate = s.cacheHitPercent
    val rateColor = when {
        s.cachedTotal == 0L -> Aurora.InkFaint
        rate >= 70 -> Aurora.Mint
        else -> Aurora.Amber
    }
    SheetCard("Cache") {
        StatRow("Hit rate in this chat", "$rate%", rateColor)
        StatRow("Last request", "${s.lastCachePercent}% from cache")
        StatRow("Tokens read from cache", formatCount(s.cachedTotal))
        if (s.cacheWriteTotal > 0) StatRow("Tokens written to cache", formatCount(s.cacheWriteTotal))
        val saved = s.savedUsd
        if (saved != null && saved > 0.0) {
            StatRow("Saved by the cache", "≈" + formatUsd(saved), Aurora.Mint)
        }
        if (missNote != null) {
            val ago = ((System.currentTimeMillis() - missAt) / 60_000L).coerceAtLeast(0L)
            Text(
                "Last cache miss" + (if (ago == 0L) " (just now)" else " ($ago min ago)"),
                style = MaterialTheme.typography.labelMedium,
                color = Aurora.Amber,
            )
            Text(missNote, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
        }
        Text(
            "Cached tokens are billed at a fraction of the normal input price." +
                if (saved != null && saved > 0.0 && modelName != null) " The saving uses $modelName's list prices." else "",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkFaint,
        )
    }
}

@Composable
private fun CostCard(s: ContextStats) {
    SheetCard("This chat so far") {
        StatRow("Requests", s.requests.toString())
        StatRow("Input tokens", formatCount(s.inputTotal))
        StatRow("Output tokens", formatCount(s.outputTotal))
        val label = if (s.subscription) "API value" else "Cost"
        StatRow(label, if (s.cost == null) "not reported" else money(s.cost, s.costEstimated), if (s.cost == null) Aurora.InkFaint else Aurora.Ink)
        if (s.subscription) {
            Text(
                "Covered by your subscription. This is what the same tokens would cost at pay-per-token prices.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkFaint,
            )
        } else if (s.costEstimated) {
            Text(
                "≈ means at least one request was priced from list prices, because the provider did not report a cost.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkFaint,
            )
        }
    }
}

@Composable
private fun RecentCard(s: ContextStats) {
    SheetCard("Recent requests") {
        for (line in s.recent) RecentRow(line, showModel = s.mixedModels)
    }
}

@Composable
private fun RecentRow(r: RequestLine, showModel: Boolean) {
    val cacheColor = when {
        r.cached == 0 -> Aurora.InkFaint
        r.cachedPercent >= 70 -> Aurora.Mint
        else -> Aurora.Amber
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                buildString {
                    append(formatTokens(r.input)).append(" in")
                    if (r.cached > 0) append(" · ").append(r.cachedPercent).append("% cached")
                    append(" · ").append(formatTokens(r.output)).append(" out")
                },
                style = MaterialTheme.typography.bodySmall,
                color = cacheColor,
                modifier = Modifier.weight(1f),
            )
            if (r.cost != null) {
                Text(money(r.cost, r.costEstimated), style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
            }
        }
        if (showModel && r.model != null) {
            Text(
                r.model,
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.InkFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
