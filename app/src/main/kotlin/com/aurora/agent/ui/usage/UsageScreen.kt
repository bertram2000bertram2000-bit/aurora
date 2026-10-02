package com.aurora.agent.ui.usage

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.agent.data.AppGraph
import com.aurora.agent.data.Period
import com.aurora.agent.data.Summary
import com.aurora.agent.data.UsageRecord
import com.aurora.agent.data.repriceSubscription
import com.aurora.agent.data.summarize
import com.aurora.agent.model.Providers
import com.aurora.agent.provider.AccountInfo
import com.aurora.agent.provider.ProviderAccounts
import com.aurora.agent.provider.RateLimits
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.saveable.rememberSaveable
import com.aurora.agent.model.formatCount
import com.aurora.agent.model.formatUsd
import com.aurora.agent.ui.chat.StaticDot
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private fun providerColor(id: String): Color = when (id) {
    "openrouter" -> Aurora.Violet
    "anthropic" -> Aurora.Peach
    "openai" -> Aurora.Mint
    "google" -> Aurora.Cyan
    "opencode" -> Aurora.Amber
    "opencode-go" -> Color(0xFFFFE08A)
    "cline" -> Aurora.Magenta
    else -> Aurora.InkDim
}

// ------------------------------------------------------------------ screen

@Composable
fun UsageScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val log = remember { AppGraph.usage(context) }
    val rawRecords by log.records.collectAsStateWithLifecycle()
    val modelLists by AppGraph.models(context).lists.collectAsStateWithLifecycle()
    // ClinePass is flat-rate: its past requests show what the same tokens would cost at API list prices.
    val records = remember(rawRecords, modelLists) { repriceSubscription(rawRecords, modelLists) }
    val scope = rememberCoroutineScope()
    var period by remember { mutableStateOf(Period.WEEK) }
    var showTokens by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    // null = every provider. Totals for "All" always come from the same single log, so they stay complete.
    var providerFilter by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { log.load() } }
    val providers = remember(records) {
        records.groupBy { it.providerId }.map { (id, rs) -> Triple(id, rs.last().providerName.ifBlank { id }, rs.maxOf { it.time }) }
            .sortedByDescending { it.third }
    }
    val shown = remember(records, providerFilter) { if (providerFilter == null) records else records.filter { it.providerId == providerFilter } }
    val summary = remember(shown, period) { summarize(shown, period) }

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Aurora.Ink)
            }
            Spacer(Modifier.width(4.dp))
            Text("Usage", style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm), modifier = Modifier.weight(1f))
            if (records.isNotEmpty()) {
                Text(
                    "Clear",
                    style = MaterialTheme.typography.labelMedium,
                    color = Aurora.Danger,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { confirmClear = true }.padding(8.dp),
                )
            }
        }

        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "period") { PeriodSwitch(period) { period = it } }
            if (providers.isNotEmpty() || providerFilter != null) {
                item(key = "providers") {
                    ProviderChips(providers.map { it.first to it.second }, providerFilter) { providerFilter = it }
                }
            }
            providerFilter?.let { pid ->
                item(key = "account-$pid") { ProviderAccountCard(pid, providers.firstOrNull { it.first == pid }?.second ?: pid) }
            }
            // Every subscription's windows at a glance (5-hour, weekly, monthly), without picking a provider first.
            if (providerFilter == null) item(key = "plans") { PlanLimitsCard(onOpen = { providerFilter = it }) }
            item(key = "hero") { HeroCard(summary, period) }
            if (summary.requests == 0) {
                item(key = "empty") { EmptyCard(period) }
            } else {
                item(key = "chart") {
                    ChartCard(summary, showTokens, onToggle = { showTokens = !showTokens })
                }
                item(key = "mix") { TokenMixCard(summary) }
                if (providerFilter == null && summary.byProvider.size > 1) {
                    item(key = "byProvider") { ProvidersCard(summary) { providerFilter = it } }
                }
                item(key = "models") { ModelsCard(summary) }
                item(key = "reqHeader") {
                    Row(Modifier.padding(start = 4.dp, top = 6.dp), verticalAlignment = Alignment.Bottom) {
                        Text("Requests", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (summary.records.size > MAX_ROWS) "latest $MAX_ROWS of ${summary.records.size}" else "${summary.records.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Aurora.InkFaint,
                            modifier = Modifier.padding(bottom = 2.dp),
                        )
                    }
                }
                items(summary.records.take(MAX_ROWS)) { r ->
                    RequestRow(r, period)
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = Color(0xFF140C28),
            titleContentColor = Aurora.Ink,
            textContentColor = Aurora.InkDim,
            title = { Text("Clear usage history?") },
            text = { Text("All recorded requests and totals are removed from this phone. Your chats are not affected.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch { withContext(Dispatchers.IO) { log.clear() } }
                }) { Text("Clear", color = Aurora.Danger) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel", color = Aurora.InkDim) } },
        )
    }
}

private const val MAX_ROWS = 300

// ------------------------------------------------------------------ pieces

@Composable
private fun PeriodSwitch(selected: Period, onSelect: (Period) -> Unit) {
    Row(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(50), tint = 0.55f).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Period.entries.forEach { p ->
            val on = p == selected
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(50))
                    .then(if (on) Modifier.background(Aurora.Accent) else Modifier)
                    .clickable { onSelect(p) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    p.label,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = if (on) Color.White else Aurora.InkDim,
                )
            }
        }
    }
}

@Composable
private fun HeroCard(s: Summary, period: Period) {
    val animatedCost by animateFloatAsState(s.cost.toFloat(), tween(900), label = "cost")
    Column(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(26.dp), tint = 0.55f, glow = Aurora.Magenta)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val valueOnly = s.records.isNotEmpty() && s.records.all { it.subscription }
                Text((if (valueOnly) "API VALUE · " else "SPENT · ") + period.label.uppercase(), style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
                Text(
                    (if (s.anyEstimated) "≈ " else "") + formatUsd(animatedCost.toDouble()),
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 40.sp, lineHeight = 46.sp, brush = Aurora.AccentWarm),
                    maxLines = 1,
                )
                TrendChip(s.cost, s.previousCost, period)
            }
            CacheRing(s.cacheHitPercent, hasData = s.input > 0)
        }
        Row(Modifier.fillMaxWidth()) {
            Stat("Requests", formatCount(s.requests.toLong()), Modifier.weight(1f))
            Stat("Tokens", formatCount(s.tokens), Modifier.weight(1f))
            Stat(
                "Per request",
                if (s.requests > 0) formatUsd(s.cost / s.requests) else "—",
                Modifier.weight(1f),
            )
        }
        if (s.anyEstimated) {
            Text(
                "≈ Some costs are estimated from list prices. OpenRouter reports exact charges.",
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.InkFaint,
            )
        }
        if (s.records.any { it.subscription && (it.costUsd ?: 0.0) > 0.0 }) {
            Text(
                "ClinePass is a flat plan. Its figure is what the same tokens would cost at pay-per-token list prices, not what you paid.",
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.InkFaint,
            )
        }
    }
}

@Composable
private fun TrendChip(now: Double, before: Double, period: Period) {
    if (before <= 0.0 && now <= 0.0) return
    val text: String
    val color: Color
    if (before <= 0.0) {
        text = "new vs ${period.previousLabel}"
        color = Aurora.InkDim
    } else {
        val change = ((now - before) / before * 100).toInt()
        text = (if (change >= 0) "▲ $change%" else "▼ ${-change}%") + " vs ${period.previousLabel}"
        color = if (change > 0) Aurora.Amber else Aurora.Mint
    }
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = Modifier
            .padding(top = 6.dp)
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
private fun Stat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(value, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, fontFamily = FontFamily.Monospace, maxLines = 1)
        Text(label, style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
    }
}

/** Share of input tokens served from cache, drawn as an animated gradient ring. */
@Composable
private fun CacheRing(percent: Int, hasData: Boolean) {
    val sweep by animateFloatAsState(if (hasData) percent / 100f else 0f, tween(1100), label = "ring")
    Box(Modifier.size(108.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 11.dp.toPx()
            val inset = stroke / 2
            val arc = Size(size.width - stroke, size.height - stroke)
            drawArc(
                color = Color.White.copy(alpha = 0.08f),
                startAngle = 0f, sweepAngle = 360f, useCenter = false,
                topLeft = Offset(inset, inset), size = arc,
                style = Stroke(stroke),
            )
            if (sweep > 0f) {
                drawArc(
                    brush = Brush.sweepGradient(listOf(Aurora.Cyan, Aurora.Mint, Aurora.Cyan)),
                    startAngle = -90f, sweepAngle = 360f * sweep, useCenter = false,
                    topLeft = Offset(inset, inset), size = arc,
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (hasData) "$percent%" else "—",
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 22.sp),
                color = Aurora.Ink,
            )
            Text("cache hit", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
        }
    }
}

@Composable
private fun ChartCard(s: Summary, showTokens: Boolean, onToggle: () -> Unit) {
    val values = if (showTokens) s.tokenBuckets else s.costBuckets
    val peakIndex = values.indices.maxByOrNull { values[it] } ?: 0
    val peak = values.getOrElse(peakIndex) { 0.0 }
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), tint = 0.55f).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (showTokens) "Tokens" else "Spending", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                if (peak > 0) {
                    Text(
                        "Peak " + (if (showTokens) formatCount(peak.toLong()) else formatUsd(peak)) + " · " + s.labels[peakIndex],
                        style = MaterialTheme.typography.labelSmall,
                        color = Aurora.InkFaint,
                    )
                }
            }
            Row(Modifier.glass(RoundedCornerShape(50), tint = 0.4f).padding(3.dp)) {
                listOf(false to "$", true to "Tokens").forEach { (tokens, label) ->
                    val on = tokens == showTokens
                    Text(
                        label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (on) Color.White else Aurora.InkDim,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .then(if (on) Modifier.background(Aurora.Accent) else Modifier)
                            .clickable { if (!on) onToggle() }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
        BarChart(values, peakIndex)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val n = s.labels.size
            listOf(0, n / 2, n - 1).distinct().forEach { i ->
                Text(s.labels[i], style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
            }
        }
    }
}

/** Rounded gradient bars that grow in whenever the data or period changes. */
@Composable
private fun BarChart(values: List<Double>, peakIndex: Int) {
    val grow = remember(values) { Animatable(0f) }
    LaunchedEffect(values) { grow.animateTo(1f, tween(750)) }
    val max = values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
    Canvas(Modifier.fillMaxWidth().height(150.dp)) {
        val n = values.size.coerceAtLeast(1)
        val slot = size.width / n
        val barW = slot * 0.62f
        val radius = CornerRadius(barW / 2, barW / 2)
        values.forEachIndexed { i, v ->
            val x = i * slot + (slot - barW) / 2
            drawRoundRect(
                color = Color.White.copy(alpha = 0.045f),
                topLeft = Offset(x, 0f),
                size = Size(barW, size.height),
                cornerRadius = radius,
            )
            if (v > 0) {
                val h = ((v / max).toFloat() * size.height * grow.value).coerceAtLeast(barW)
                val top = size.height - h
                val colors = if (i == peakIndex) listOf(Aurora.Peach, Aurora.Magenta) else listOf(Aurora.Magenta, Aurora.Violet)
                drawRoundRect(
                    brush = Brush.verticalGradient(colors, startY = top, endY = size.height),
                    topLeft = Offset(x, top),
                    size = Size(barW, h),
                    cornerRadius = radius,
                )
            }
        }
    }
}

@Composable
private fun TokenMixCard(s: Summary) {
    val parts = listOf(
        Triple("Cache hits", s.cached, Aurora.Mint),
        Triple("Cache misses", s.uncached, Aurora.Violet),
        Triple("Cache writes", s.cacheWrite, Aurora.Amber),
        Triple("Output", s.output, Aurora.Magenta),
    )
    val total = parts.sumOf { it.second }.coerceAtLeast(1L)
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), tint = 0.55f).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Where the tokens went", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        Row(
            Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.06f)),
        ) {
            parts.forEach { (_, n, c) ->
                if (n > 0) Box(Modifier.weight(n.toFloat()).fillMaxHeight().background(c))
            }
        }
        parts.forEach { (label, n, c) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                StaticDot(c)
                Spacer(Modifier.width(10.dp))
                Text(label, style = MaterialTheme.typography.bodyMedium, color = Aurora.InkDim, modifier = Modifier.weight(1f))
                Text(formatCount(n), style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, fontFamily = FontFamily.Monospace)
                Text(
                    "  ${(n * 100 / total)}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = Aurora.InkFaint,
                    modifier = Modifier.width(44.dp),
                )
            }
        }
    }
}

@Composable
private fun ModelsCard(s: Summary) {
    val maxCost = s.byModel.maxOfOrNull { it.cost }?.takeIf { it > 0 }
    val maxTokens = s.byModel.maxOfOrNull { it.tokens }?.coerceAtLeast(1L) ?: 1L
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), tint = 0.55f).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("By model", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        s.byModel.take(8).forEach { m ->
            val share = if (maxCost != null) (m.cost / maxCost).toFloat() else m.tokens.toFloat() / maxTokens
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StaticDot(providerColor(m.providerId))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(m.name, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${m.provider} · ${m.requests} req · ${formatCount(m.tokens)} tokens",
                            style = MaterialTheme.typography.labelSmall,
                            color = Aurora.InkFaint,
                        )
                    }
                    Text(formatUsd(m.cost), style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, fontFamily = FontFamily.Monospace)
                }
                Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.06f))) {
                    Box(
                        Modifier
                            .fillMaxWidth(share.coerceIn(0.02f, 1f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(Brush.horizontalGradient(listOf(providerColor(m.providerId), Aurora.Magenta))),
                    )
                }
            }
        }
    }
}

@Composable
private fun ProviderChips(providers: List<Pair<String, String>>, selected: String?, onSelect: (String?) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item(key = "all") { FilterChip("All providers", Aurora.Ink, selected == null) { onSelect(null) } }
        items(providers, key = { it.first }) { (id, name) ->
            FilterChip(name, providerColor(id), selected == id) { onSelect(if (selected == id) null else id) }
        }
    }
}

@Composable
private fun FilterChip(label: String, dot: Color, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .then(if (selected) Modifier.background(Aurora.Accent) else Modifier.glass(RoundedCornerShape(50), tint = 0.45f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StaticDot(if (selected) Color.White else dot)
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = if (selected) Color.White else Aurora.Ink)
    }
}

/** Spend per provider in the period; tap one to see only its numbers, models and requests. */
@Composable
private fun ProvidersCard(s: Summary, onOpen: (String) -> Unit) {
    val max = s.byProvider.maxOfOrNull { maxOf(it.cost, 0.0) }?.takeIf { it > 0 }
    val maxTok = s.byProvider.maxOfOrNull { it.tokens }?.coerceAtLeast(1L) ?: 1L
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), tint = 0.55f).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("By provider", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        s.byProvider.forEach { p ->
            val share = if (max != null) (p.cost / max).toFloat() else p.tokens.toFloat() / maxTok
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onOpen(p.providerId) }.padding(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StaticDot(providerColor(p.providerId))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.name, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink)
                        Text(
                            "${p.requests} req · ${formatCount(p.tokens)} tokens · ${p.models} model" + if (p.models == 1) "" else "s",
                            style = MaterialTheme.typography.labelSmall,
                            color = Aurora.InkFaint,
                        )
                    }
                    Text(formatUsd(p.cost), style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, fontFamily = FontFamily.Monospace)
                }
                Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.06f))) {
                    Box(
                        Modifier
                            .fillMaxWidth(share.coerceIn(0.02f, 1f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(Brush.horizontalGradient(listOf(providerColor(p.providerId), Aurora.Magenta))),
                    )
                }
            }
        }
    }
}

/**
 * The provider's own view: account credit, spend and limits (OpenRouter, Cline), and the rate
 * limits it reported with its latest response.
 */
@Composable
private fun ProviderAccountCard(providerId: String, name: String) {
    val context = LocalContext.current
    val store = remember { AppGraph.store(context) }
    val settings by store.state.collectAsStateWithLifecycle()
    val preset = Providers.byId(providerId)
    var info by remember(providerId) { mutableStateOf<AccountInfo?>(null) }
    var loading by remember(providerId) { mutableStateOf(false) }
    var refreshKey by remember { mutableStateOf(0) }
    val supported = preset != null && ProviderAccounts.supports(providerId, settings.baseUrl(preset))
    LaunchedEffect(providerId, refreshKey) {
        if (supported && preset != null) {
            loading = true
            info = ProviderAccounts.fetch(providerId, settings.baseUrl(preset), withContext(Dispatchers.IO) { store.apiKey(providerId) })
            loading = false
        }
    }
    val limits = preset?.let { RateLimits.latest(RateLimits.hostOf(settings.baseUrl(it))) }
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), tint = 0.6f, glow = providerColor(providerId)).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, modifier = Modifier.weight(1f))
            if (supported) {
                Text(
                    if (loading) "Loading…" else "Refresh",
                    style = MaterialTheme.typography.labelMedium,
                    color = Aurora.Cyan,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !loading) { refreshKey++ }.padding(6.dp),
                )
            }
        }
        val i = info
        if (i != null) {
            i.usedFraction?.let { f ->
                Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.06f))) {
                    Box(
                        Modifier.fillMaxWidth(f.toFloat().coerceIn(0.02f, 1f)).fillMaxHeight().clip(RoundedCornerShape(50))
                            .background(Brush.horizontalGradient(listOf(Aurora.Mint, if (f > 0.85) Aurora.Danger else Aurora.Amber))),
                    )
                }
            }
            i.windows.forEach { w -> WindowBar(w) }
            i.rows.forEach { (k, v) -> InfoRow(k, v) }
            i.error?.let { Text("Couldn't read the account: $it", style = MaterialTheme.typography.bodySmall, color = Aurora.Amber) }
            i.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint) }
        } else if (!supported) {
            Text(
                "This provider has no account-usage API. The limits it reports with each response are shown below and on every request.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkFaint,
            )
        }
        if (limits != null && limits.entries.isNotEmpty()) {
            Text("Limits from the latest response", style = MaterialTheme.typography.labelMedium, color = Aurora.InkDim)
            limits.entries.forEach { e ->
                val f = if (e.limit != null && e.remaining != null && e.limit > 0) e.remaining.toDouble() / e.limit else null
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    InfoRow(
                        when (e.kind) {
                            "req" -> "Requests left"
                            "tok" -> "Tokens left"
                            "in tok" -> "Input tokens left"
                            "out tok" -> "Output tokens left"
                            else -> e.kind
                        },
                        (e.remaining?.let { formatCount(it) } ?: "?") + (e.limit?.let { " of " + formatCount(it) } ?: "") +
                            (e.reset?.let { " · resets $it" } ?: ""),
                    )
                    if (f != null) {
                        Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.06f))) {
                            Box(
                                Modifier.fillMaxWidth(f.toFloat().coerceIn(0.02f, 1f)).fillMaxHeight().clip(RoundedCornerShape(50))
                                    .background(if (f < 0.15) Aurora.Danger else Aurora.Cyan),
                            )
                        }
                    }
                }
            }
        } else if (limits != null && limits.raw.isNotEmpty()) {
            limits.raw.forEach { (k, v) -> InfoRow(k, v) }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, color = Aurora.Ink, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun Pill(text: String, color: Color) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

@Composable
private fun RequestRow(r: UsageRecord, period: Period) {
    val time = SimpleDateFormat(if (period == Period.DAY) "HH:mm" else "d MMM · HH:mm", Locale.getDefault()).format(Date(r.time))
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp), tint = 0.55f).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StaticDot(providerColor(r.providerId))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(r.modelName.ifBlank { r.modelId }, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${r.providerName} · $time", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(formatUsd(r.costUsd), style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, fontFamily = FontFamily.Monospace)
                Text(
                    when {
                        r.subscription -> if ((r.costUsd ?: 0.0) > 0.0) "ClinePass · API value" else "ClinePass"
                        r.costUsd == null -> "no price data"
                        r.costEstimated -> "estimated"
                        else -> "billed"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = Aurora.InkFaint,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill("${formatCount(r.input.toLong())} in", Aurora.InkDim)
            if (r.cached > 0) Pill("${formatCount(r.cached.toLong())} hit", Aurora.Mint)
            Pill("${formatCount(r.uncached.toLong())} miss", Aurora.Violet)
            if (r.cacheWrite > 0) Pill("${formatCount(r.cacheWrite.toLong())} write", Aurora.Amber)
            Pill("${formatCount(r.output.toLong())} out", Aurora.Magenta)
        }
        r.limits?.let { lim ->
            Text("Left after this request: $lim", style = MaterialTheme.typography.labelSmall, color = Aurora.Cyan)
        }
    }
}

@Composable
private fun EmptyCard(period: Period) {
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), tint = 0.5f).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("Nothing yet", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        Text(
            "Requests from ${period.label.lowercase()} will show up here with their tokens, cache hits and cost.",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkDim,
        )
    }
}

/** One usage window: label, a bar, how much is used and when it resets. */
@Composable
private fun WindowBar(w: com.aurora.agent.provider.UsageWindow) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(w.label, style = MaterialTheme.typography.bodySmall, color = Aurora.Ink, modifier = Modifier.weight(1f))
            Text(
                listOfNotNull(w.usedFraction?.let { ProviderAccounts.pct(it) + " used" }, w.detail).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = Aurora.Ink, fontFamily = FontFamily.Monospace,
            )
        }
        val f = w.usedFraction
        if (f != null) {
            Box(Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.06f))) {
                Box(
                    Modifier.fillMaxWidth(f.toFloat().coerceIn(0.02f, 1f)).fillMaxHeight().clip(RoundedCornerShape(50))
                        .background(Brush.horizontalGradient(listOf(Aurora.Mint, if (f > 0.85) Aurora.Danger else if (f > 0.6) Aurora.Amber else Aurora.Cyan))),
                )
            }
        }
        w.resets?.let { Text("Resets $it", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint) }
    }
}

/**
 * Plan limits of every provider with a key that publishes them (OpenCode Go, ClinePass, OpenRouter,
 * DeepSeek…), fetched together when the usage screen opens.
 */
@Composable
private fun PlanLimitsCard(onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val store = remember { AppGraph.store(context) }
    val settings by store.state.collectAsStateWithLifecycle()
    val candidates = remember(settings.keysSet, settings.baseUrls) {
        Providers.all.filter { p -> settings.hasKey(p) && ProviderAccounts.supports(p.id, settings.baseUrl(p)) }
    }
    if (candidates.isEmpty()) return
    var refreshKey by remember { mutableStateOf(0) }
    var results by remember { mutableStateOf<Map<String, AccountInfo>>(emptyMap()) }
    var loading by remember { mutableStateOf(false) }
    LaunchedEffect(candidates, refreshKey) {
        loading = true
        val out = LinkedHashMap<String, AccountInfo>()
        coroutineScope {
            candidates.map { p ->
                async {
                    p.id to ProviderAccounts.fetch(p.id, settings.baseUrl(p), withContext(Dispatchers.IO) { store.apiKey(p.id) })
                }
            }.forEach { d -> d.await().let { (id, info) -> out[id] = info } }
        }
        results = out
        loading = false
    }
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), tint = 0.6f).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Plans & limits", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, modifier = Modifier.weight(1f))
            Text(
                if (loading) "Loading…" else "Refresh",
                style = MaterialTheme.typography.labelMedium,
                color = Aurora.Cyan,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !loading) { refreshKey++ }.padding(6.dp),
            )
        }
        candidates.forEach { p ->
            val info = results[p.id]
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { onOpen(p.id) }.padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StaticDot(providerColor(p.id))
                    Spacer(Modifier.width(8.dp))
                    Text(p.name, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink)
                }
                when {
                    info == null -> Text("…", style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint)
                    info.windows.isNotEmpty() -> info.windows.forEach { WindowBar(it) }
                    info.error != null -> Text("Couldn't read: ${info.error}", style = MaterialTheme.typography.bodySmall, color = Aurora.Amber)
                    info.rows.isNotEmpty() -> info.rows.take(3).forEach { (k, v) -> InfoRow(k, v) }
                    else -> info.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint) }
                }
            }
        }
    }
}
