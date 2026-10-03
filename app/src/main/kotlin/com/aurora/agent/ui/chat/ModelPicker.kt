package com.aurora.agent.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.agent.data.ModelListState
import com.aurora.agent.data.Settings
import com.aurora.agent.model.ApiFormat
import com.aurora.agent.model.Modality
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.Providers
import com.aurora.agent.model.ReasoningLevel
import com.aurora.agent.model.formatPrice
import com.aurora.agent.model.formatTokens
import com.aurora.agent.plugins.PluginPresets
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass

@Composable
private fun Tag(text: String, color: Color = Aurora.InkDim) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.13f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

@Composable
private fun Chip(label: String, count: Int?, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .then(
                if (selected) Modifier.background(Aurora.Accent)
                else Modifier.border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(50)),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = if (selected) Color.White else Aurora.InkDim,
        )
        if (count != null) {
            Spacer(Modifier.width(6.dp))
            Text(
                count.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) Color.White.copy(alpha = 0.8f) else Aurora.InkFaint,
            )
        }
    }
}

/** "IN  Text Image PDF   $3.00 /1M" */
@Composable
private fun CapabilityRow(label: String, modalities: Set<Modality>?, price: Double?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint, modifier = Modifier.width(32.dp))
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (modalities == null) {
                Tag("unknown", Aurora.InkFaint)
            } else {
                Modality.entries.filter { it in modalities }.forEach { Tag(it.label, Aurora.Cyan) }
            }
        }
        Text(
            formatPrice(price),
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            color = if (price == 0.0) Aurora.Mint else Aurora.Ink,
        )
        if (price != null && price > 0.0) {
            Text(" /1M", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
        }
    }
}

@Composable
private fun ModelCard(model: ModelInfo, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(18.dp), tint = 0.5f, glow = if (selected) Aurora.Magenta else null)
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    model.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = Aurora.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    model.id,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = Aurora.InkFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (selected) {
                Box(Modifier.size(26.dp).background(Aurora.Accent, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Check, "Selected", tint = Color.White, modifier = Modifier.size(16.dp))
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Tag("${formatTokens(model.contextTokens)} context", Aurora.Violet)
            model.maxOutputTokens?.let { Tag("${formatTokens(it)} out", Aurora.Violet) }
            if (model.reasoning == true) Tag("reasoning", Aurora.Magenta)
        }
        CapabilityRow("IN", model.inputs, model.inputPerM)
        CapabilityRow("OUT", model.outputs, model.outputPerM)
        model.metaSource?.let {
            Text("Details from $it", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
        }
    }
}

private fun ageLabel(fetchedAt: Long): String {
    if (fetchedAt <= 1L) return ""
    val mins = (System.currentTimeMillis() - fetchedAt) / 60_000
    return when {
        mins < 1 -> "Updated just now"
        mins < 60 -> "Updated ${mins}m ago"
        mins < 60 * 24 -> "Updated ${mins / 60}h ago"
        else -> "Updated ${mins / (60 * 24)}d ago"
    }
}

/**
 * Provider categories on top (only ones with a key), vendor filter for aggregators like
 * OpenRouter, search, then the live model list with context, inputs/outputs and prices.
 * Plugin presets, when any are enabled, sit above the provider chips; a preset whose model is not
 * in the fetched lists shows disabled with a note instead of guessing.
 */
@Composable
fun ModelPickerSheet(
    settings: Settings,
    lists: Map<String, ModelListState>,
    current: ModelInfo?,
    onSelect: (ModelInfo) -> Unit,
    onRefresh: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
    presets: List<PluginPresets.Resolved> = emptyList(),
    onReasoning: ((ReasoningLevel) -> Unit)? = null,
) {
    val providers = Providers.withDemo.filter { settings.isConfigured(it) }
    var providerId by remember {
        mutableStateOf(current?.providerId?.takeIf { id -> providers.any { it.id == id } } ?: providers.first().id)
    }
    var vendor by remember(providerId) { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    val preset = Providers.byId(providerId) ?: Providers.DEMO
    val listState = lists[providerId] ?: ModelListState()

    // First visit to a provider with no cached list: fetch it.
    LaunchedEffect(providerId) {
        // Cline lists saved before ClinePass support lack the subscription models; refresh them once.
        val staleCline = providerId == "cline" && listState.models.isNotEmpty() &&
            (listState.models.none { it.id.startsWith("cline-pass/") } ||
                listState.models.none { it.id.startsWith("cline-pass/") && it.refInputPerM != null })
        if (preset.format != ApiFormat.MOCK && (listState.models.isEmpty() || staleCline) && !listState.loading) onRefresh(providerId)
    }

    val vendors = remember(listState.models) {
        listState.models.mapNotNull { it.vendor }.groupingBy { it }.eachCount()
            .entries.sortedWith(compareBy<Map.Entry<String, Int>> { it.key != "cline-pass" }.thenByDescending { it.value })
            .map { it.key to it.value }
    }
    val shown = remember(listState.models, vendor, query) {
        val q = query.trim().lowercase()
        listState.models.filter { m ->
            (vendor == null || m.vendor == vendor) &&
                (q.isEmpty() || m.name.lowercase().contains(q) || m.id.lowercase().contains(q))
        }
    }

    AuroraSheet(onDismiss = onDismiss, heightFraction = 0.92f) {
        Column(Modifier.fillMaxWidth().weight(1f)) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Choose a model", style = MaterialTheme.typography.titleLarge, color = Aurora.Ink, modifier = Modifier.weight(1f))
                Box(Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onDismiss), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Close, "Close", tint = Aurora.InkDim)
                }
            }

            if (presets.isNotEmpty()) {
                val allModels = remember(lists) { lists.values.flatMap { it.models } }
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(presets, key = { it.pluginId + "|" + it.name }) { p ->
                        val hit = PluginPresets.match(p, allModels)
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .then(
                                    if (hit != null) Modifier.background(Aurora.Accent)
                                    else Modifier.border(1.dp, Aurora.InkFaint.copy(alpha = 0.4f), RoundedCornerShape(50)),
                                )
                                .clickable(enabled = hit != null) {
                                    hit?.let {
                                        onSelect(it)
                                        onReasoning?.invoke(p.reasoning)
                                    }
                                }
                                .padding(horizontal = 13.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                p.name,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = if (hit != null) Color.White else Aurora.InkFaint,
                            )
                            if (hit == null) {
                                Spacer(Modifier.width(6.dp))
                                Text("model not loaded", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
                            }
                        }
                    }
                }
            }

            if (providers.size == 1) {
                // Only the demo is available.
                Column(
                    Modifier.padding(16.dp).fillMaxWidth().glass(RoundedCornerShape(16.dp), tint = 0.5f, glow = Aurora.Amber).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("No API keys yet", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                    Text(
                        "Add a key for OpenRouter, Anthropic, OpenAI, Gemini or OpenCode and its models appear here, fetched live.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Aurora.InkDim,
                    )
                    PillButton("Open settings", onOpenSettings)
                }
            }

            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(providers, key = { it.id }) { p ->
                    val count = lists[p.id]?.models?.size?.takeIf { it > 0 }
                    Chip(p.name, count, p.id == providerId) {
                        providerId = p.id
                        query = ""
                    }
                }
            }

            Row(Modifier.padding(horizontal = 20.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(preset.tagline, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
                    val age = ageLabel(listState.fetchedAt)
                    if (age.isNotEmpty()) Text(age, style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
                }
                if (preset.format != ApiFormat.MOCK) {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).clickable(enabled = !listState.loading) { onRefresh(providerId) },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (listState.loading) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Aurora.Cyan)
                        } else {
                            Icon(Icons.Default.Refresh, "Refresh models", tint = Aurora.InkDim)
                        }
                    }
                }
            }

            listState.error?.let { err ->
                Text(
                    err,
                    style = MaterialTheme.typography.bodySmall,
                    color = Aurora.Danger,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                )
            }

            if (vendors.size > 1) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "all") { Chip("All", listState.models.size, vendor == null) { vendor = null } }
                    items(vendors, key = { it.first }) { (v, n) ->
                        Chip(v, n, vendor == v) { vendor = if (vendor == v) null else v }
                    }
                }
            }

            Row(
                Modifier
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .fillMaxWidth()
                    .glass(RoundedCornerShape(14.dp), tint = 0.5f)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Search, null, tint = Aurora.InkFaint, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text("Search ${preset.name} models", style = MaterialTheme.typography.bodyMedium, color = Aurora.InkFaint)
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = TextStyle(color = Aurora.Ink, fontSize = 14.sp),
                        cursorBrush = SolidColor(Aurora.Magenta),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            LazyColumn(
                Modifier.weight(1f),
                state = rememberLazyListState(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(shown, key = { it.providerId + "|" + it.id }, contentType = { "model" }) { m ->
                    ModelCard(m, selected = current != null && m.id == current.id && m.providerId == current.providerId) {
                        onSelect(m)
                    }
                }
                if (shown.isEmpty() && !listState.loading) {
                    item(key = "empty") {
                        Text(
                            if (listState.models.isEmpty()) "No models loaded yet." else "No models match.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Aurora.InkFaint,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }
            }
        }
    }
}
