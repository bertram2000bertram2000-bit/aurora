package com.aurora.agent.ui.settings

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aurora.agent.data.AppGraph
import com.aurora.agent.data.ModelListState
import com.aurora.agent.data.Period
import com.aurora.agent.data.summarize
import com.aurora.agent.model.formatCount
import com.aurora.agent.model.formatUsd
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.aurora.agent.data.PromptProfile
import com.aurora.agent.data.Settings
import com.aurora.agent.model.ProviderPreset
import com.aurora.agent.model.Providers
import com.aurora.agent.ui.chat.Chevron
import com.aurora.agent.ui.chat.PillButton
import com.aurora.agent.ui.chat.SectionLabel
import com.aurora.agent.ui.chat.StaticDot
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass

@Composable
internal fun fieldColors(): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Aurora.Ink,
    unfocusedTextColor = Aurora.Ink,
    focusedContainerColor = Aurora.CodeBg.copy(alpha = 0.6f),
    unfocusedContainerColor = Aurora.CodeBg.copy(alpha = 0.6f),
    cursorColor = Aurora.Magenta,
    focusedBorderColor = Aurora.Magenta,
    unfocusedBorderColor = Color.White.copy(alpha = 0.18f),
    focusedLabelColor = Aurora.Magenta,
    unfocusedLabelColor = Aurora.InkFaint,
    focusedPlaceholderColor = Aurora.InkFaint,
    unfocusedPlaceholderColor = Aurora.InkFaint,
)

@Composable
fun SettingsScreen(onBack: () -> Unit, onOpenUsage: () -> Unit, onOpenDebug: () -> Unit, vm: SettingsViewModel = viewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val lists by vm.modelLists.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val usageLog = remember { AppGraph.usage(context) }
    val usageRecords by usageLog.records.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { usageLog.load() } }
    val today = remember(usageRecords) { summarize(usageRecords, Period.DAY) }
    val month = remember(usageRecords) { summarize(usageRecords, Period.MONTH) }
    var editing by remember { mutableStateOf<PromptProfile?>(null) }
    var creating by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Aurora.Ink)
            }
            Spacer(Modifier.width(4.dp))
            Text("Settings", style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm))
        }

        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            UsageEntryCard(
                todayCost = today.cost,
                todayTokens = today.tokens,
                monthCost = month.cost,
                cacheHit = month.cacheHitPercent,
                hasData = month.requests > 0,
                onClick = onOpenUsage,
            )

            SectionLabel("Providers", Modifier.padding(start = 4.dp, top = 8.dp))
            Text(
                "Keys are encrypted with the Android Keystore. Saving a key fetches that provider's model list, " +
                    "which also checks the key works.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkFaint,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Providers.all.forEach { p ->
                ProviderCard(
                    preset = p,
                    settings = settings,
                    list = lists[p.id] ?: ModelListState(),
                    onSave = { key, url -> vm.saveProvider(p.id, key, url) },
                    onRemoveKey = { vm.removeKey(p.id) },
                )
            }

            SectionLabel("System prompts", Modifier.padding(start = 4.dp, top = 12.dp))
            Text(
                "Tap a prompt to make it active. You can also switch from the chip above the message box.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkFaint,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            settings.prompts.forEach { p ->
                PromptRow(
                    prompt = p,
                    active = p.id == settings.activePromptId,
                    onSelect = { vm.setActivePrompt(p.id) },
                    onEdit = { editing = p },
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .glass(RoundedCornerShape(16.dp), tint = 0.35f)
                    .clickable { creating = true }
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Add, null, tint = Aurora.Cyan, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("New system prompt", style = MaterialTheme.typography.labelMedium, color = Aurora.Cyan)
            }

            SectionLabel("Tools & terminal", Modifier.padding(start = 4.dp, top = 12.dp))
            ToolsCard(settings, onTimeouts = vm::setTimeouts)
            SectionLabel("Performance", Modifier.padding(start = 4.dp, top = 12.dp))
            PerformanceCard(settings.perfMode, vm::setPerfMode)
            SectionLabel("Device access", Modifier.padding(start = 4.dp, top = 12.dp))
            DeviceAccessCard()
            WebSearchCard(settings.nativeWebSearch, vm::setNativeWebSearch)
            SearxngCard(settings.searxngUrl, vm::setSearxngUrl)

            SectionLabel("Location & maps", Modifier.padding(start = 4.dp, top = 12.dp))
            LocationCard()

            SectionLabel("Subagents", Modifier.padding(start = 4.dp, top = 12.dp))
            SubagentsCard(
                settings = settings,
                lists = lists,
                onEnabled = vm::setSubagentsEnabled,
                onModel = vm::setSubagentModel,
                onPrompt = vm::setSubagentPrompt,
                onMaxParallel = vm::setMaxParallelSubagents,
                onRefresh = vm::refreshModels,
            )

            SectionLabel("Model behaviour", Modifier.padding(start = 4.dp, top = 12.dp))
            ReasoningCard(settings.reasoning, settings.selectedModel, vm::setReasoning)
            BehaviourCard(
                settings,
                onShowThinking = vm::setShowThinking,
                onMaxTokens = vm::setMaxOutputTokens,
                onCacheLong = vm::setCacheLongTtl,
            )

            SectionLabel("Troubleshooting", Modifier.padding(start = 4.dp, top = 12.dp))
            DebugEntryCard(onOpenDebug)

            Spacer(Modifier.size(24.dp))
        }
    }

    editing?.let { p ->
        PromptEditor(
            initial = p,
            canDelete = settings.prompts.size > 1,
            onSave = { name, text ->
                vm.savePrompt(p.id, name, text)
                editing = null
            },
            onDelete = {
                vm.deletePrompt(p.id)
                editing = null
            },
            onDismiss = { editing = null },
        )
    }
    if (creating) {
        PromptEditor(
            initial = null,
            canDelete = false,
            onSave = { name, text ->
                vm.savePrompt(null, name, text)
                creating = false
            },
            onDelete = {},
            onDismiss = { creating = false },
        )
    }
}

@Composable
private fun DebugEntryCard(onClick: () -> Unit) {
    val entries by com.aurora.agent.provider.DebugLog.entries.collectAsStateWithLifecycle()
    val problems = entries.count { it.level != com.aurora.agent.provider.DebugLog.Level.INFO }
    Row(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(18.dp), tint = 0.55f, glow = if (problems > 0) Aurora.Amber else null)
            .clickable(onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Debug log", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
            Text(
                "Every request with status, timing and request id; raw provider errors with the request that caused them; " +
                    "retries, tool failures and crashes. ${entries.size} entries" + (if (problems > 0) ", $problems problems." else "."),
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
            )
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Open debug log", tint = Aurora.InkDim)
    }
}

@Composable
private fun UsageEntryCard(
    todayCost: Double,
    todayTokens: Long,
    monthCost: Double,
    cacheHit: Int,
    hasData: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(22.dp), tint = 0.55f, glow = Aurora.Magenta)
            .clickable(onClick = onClick)
            .padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("USAGE & COSTS", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
            Text(
                formatUsd(todayCost) + " today",
                style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm),
            )
            Text(
                if (hasData) "${formatCount(todayTokens)} tokens today · ${formatUsd(monthCost)} in 30 days · $cacheHit% cache hit"
                else "Every request's tokens, cache hits and cost, by day, week and month",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
            )
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Open usage", tint = Aurora.InkDim)
    }
}

@Composable
private fun ProviderCard(
    preset: ProviderPreset,
    settings: Settings,
    list: ModelListState,
    onSave: (key: String, url: String) -> Unit,
    onRemoveKey: () -> Unit,
) {
    var expanded by rememberSaveable(preset.id) { mutableStateOf(false) }
    var keyInput by rememberSaveable(preset.id + "k") { mutableStateOf("") }
    var urlInput by rememberSaveable(preset.id + "u") { mutableStateOf(settings.baseUrls[preset.id].orEmpty()) }
    var reveal by rememberSaveable(preset.id + "r") { mutableStateOf(false) }
    var editUrl by rememberSaveable(preset.id + "e") { mutableStateOf(settings.baseUrls[preset.id].orEmpty().isNotBlank()) }
    val hasKey = settings.hasKey(preset)
    val configured = settings.isConfigured(preset)

    val status = when {
        list.loading -> "Loading models…"
        list.error != null && configured -> "Error"
        configured && list.models.isNotEmpty() -> "${list.models.size} models"
        configured -> "Ready"
        else -> "Not set up"
    }
    val statusColor = when {
        list.error != null && configured -> Aurora.Danger
        configured -> Aurora.Mint
        else -> Aurora.InkFaint
    }

    Column(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(18.dp), tint = 0.55f, glow = if (expanded) Aurora.Violet else null)
            .animateContentSize(),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StaticDot(statusColor)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(preset.name, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                Text(preset.tagline, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            Text(status, style = MaterialTheme.typography.labelSmall, color = statusColor)
            Chevron(expanded)
        }

        if (expanded) {
            Column(
                Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it.trim() },
                    label = { Text(if (preset.needsKey) "API key" else "API key (optional)") },
                    placeholder = { Text(if (hasKey) "Saved. Type to replace" else "Paste your key") },
                    singleLine = true,
                    visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        TextButton(onClick = { reveal = !reveal }) {
                            Text(if (reveal) "Hide" else "Show", color = Aurora.Cyan, fontSize = 12.sp)
                        }
                    },
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                // Built-in providers already know their endpoint; only Custom needs one typed in.
                if (preset.defaultBaseUrl.isNotEmpty() && !editUrl) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            settings.baseUrl(preset),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = Aurora.InkFaint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "Change",
                            style = MaterialTheme.typography.labelSmall,
                            color = Aurora.Cyan,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { editUrl = true }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it.trim() },
                        label = { Text(if (preset.defaultBaseUrl.isEmpty()) "Base URL" else "Base URL (leave empty for default)") },
                        placeholder = {
                            Text(
                                preset.defaultBaseUrl.ifEmpty { "https://api.groq.com/openai/v1" },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        colors = fieldColors(),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (urlInput.startsWith("http://")) {
                    Text(
                        "Plain http sends your key unencrypted. Only use it for servers on your own network.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.Amber,
                    )
                }
                if (preset.keyUrl.isNotEmpty()) {
                    Text("Get a key at ${preset.keyUrl}", style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint)
                }
                if (preset.id == "opencode" || preset.id == "opencode-go") {
                    Text(
                        "Each model is sent through the API format OpenCode serves it with (Chat Completions, Anthropic, Responses or Gemini), looked up automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.InkFaint,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    val canSave = (keyInput.isNotBlank() || hasKey || !preset.needsKey) &&
                        (urlInput.isNotBlank() || preset.defaultBaseUrl.isNotEmpty())
                    PillButton(
                        if (list.models.isEmpty()) "Save & load models" else "Save & refresh models",
                        onClick = {
                            onSave(keyInput, urlInput)
                            keyInput = ""
                            reveal = false
                        },
                        enabled = canSave && !list.loading,
                    )
                    if (hasKey) PillButton("Remove key", onRemoveKey, filled = false, color = Aurora.Danger)
                    if (list.loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Aurora.Cyan)
                }

                list.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Aurora.Danger) }
                if (list.error == null && list.models.isNotEmpty() && !list.loading) {
                    Text(
                        "${list.models.size} models available. Pick one from the model chip in the chat.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.Mint,
                    )
                }
            }
        }
    }
}

@Composable
private fun PromptRow(prompt: PromptProfile, active: Boolean, onSelect: () -> Unit, onEdit: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(16.dp), tint = 0.55f, glow = if (active) Aurora.Magenta else null)
            .clickable(onClick = onSelect)
            .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(if (active) Aurora.Magenta else Color.White.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            if (active) Box(Modifier.size(7.dp).background(Color.White, CircleShape))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(prompt.name, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
            Text(
                prompt.text.ifBlank { "(empty: no system prompt is sent)" },
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onEdit), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Edit, "Edit prompt", tint = Aurora.InkDim, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun PromptEditor(
    initial: PromptProfile?,
    canDelete: Boolean,
    onSave: (name: String, text: String) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var text by remember { mutableStateOf(initial?.text ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF140C28),
        titleContentColor = Aurora.Ink,
        textContentColor = Aurora.Ink,
        title = { Text(if (initial == null) "New system prompt" else "Edit system prompt") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Instructions") },
                    placeholder = { Text("You are a helpful assistant who…") },
                    minLines = 6,
                    maxLines = 12,
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name, text) }) { Text("Save", color = Aurora.Magenta) }
        },
        dismissButton = {
            Row {
                if (canDelete) TextButton(onClick = onDelete) { Text("Delete", color = Aurora.Danger) }
                TextButton(onClick = onDismiss) { Text("Cancel", color = Aurora.InkDim) }
            }
        },
    )
}

@Composable
private fun BehaviourCard(
    settings: Settings,
    onShowThinking: (Boolean) -> Unit,
    onMaxTokens: (Int) -> Unit,
    onCacheLong: (Boolean) -> Unit,
) {
    var tokens by remember(settings.maxOutputTokens) { mutableStateOf(settings.maxOutputTokens.toString()) }
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp), tint = 0.55f).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Show thinking", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                Text(
                    "Stream the model's reasoning into collapsible blocks. For Claude this also turns thinking on.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Aurora.InkDim,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = settings.showThinking,
                onCheckedChange = onShowThinking,
                colors = SwitchDefaults.colors(checkedTrackColor = Aurora.Magenta, checkedThumbColor = Color.White),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Long prompt cache (1 hour)", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                Text(
                    "Keeps Claude's cache warm through pauses, like waiting for your approval. Cache writes cost 2× " +
                        "instead of 1.25×, reads stay at 0.1×. Off means 5 minutes. Other providers cache automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Aurora.InkDim,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = settings.cacheLongTtl,
                onCheckedChange = onCacheLong,
                colors = SwitchDefaults.colors(checkedTrackColor = Aurora.Magenta, checkedThumbColor = Color.White),
            )
        }
        OutlinedTextField(
            value = tokens,
            onValueChange = { v ->
                tokens = v.filter { it.isDigit() }.take(7)
                tokens.toIntOrNull()?.takeIf { it >= 1024 }?.let(onMaxTokens)
            },
            label = { Text("Max output tokens (Claude)") },
            supportingText = {
                Text(
                    "Anthropic requires a limit per reply. Capped at each model's own maximum.",
                    color = Aurora.InkFaint,
                )
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            colors = fieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** How hard Aurora may work the phone: Auto follows the phone's state, Max speed uses everything that is safe, Gentle holds back. */
@Composable
private fun PerformanceCard(mode: String, onMode: (com.aurora.agent.service.PerfMode) -> Unit) {
    val current = com.aurora.agent.service.PerfMode.parse(mode)
    var now by remember { mutableStateOf<com.aurora.agent.service.Plan?>(null) }
    LaunchedEffect(mode) {
        now = null
        now = withContext(Dispatchers.IO) { com.aurora.agent.service.Governor.invalidate(); com.aurora.agent.service.Governor.current() }
    }
    val options = listOf(
        Triple(com.aurora.agent.service.PerfMode.AUTO, "Auto", "Full speed when the screen is off, quick but polite while you use the phone, gentle when it is hot or low on battery."),
        Triple(com.aurora.agent.service.PerfMode.MAX, "Max speed", "Always use every core at normal priority, even with the screen on or battery saver."),
        Triple(com.aurora.agent.service.PerfMode.GENTLE, "Gentle", "Always hold back: fewer threads, low priority. Slowest, coolest."),
    )
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp), tint = 0.5f).padding(16.dp).animateContentSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Speed and heat", style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((m, label, _) in options) {
                val selected = m == current
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (selected) Aurora.Magenta.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.06f))
                        .clickable { onMode(m) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, style = MaterialTheme.typography.labelLarge, color = if (selected) Aurora.Ink else Aurora.InkDim)
                }
            }
        }
        Text(options.first { it.first == current }.third, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
        val p = now
        Text(
            if (p == null) "Checking the phone…"
            else "Right now: ${p.tier.label}, ${p.jobs} parallel jobs (${p.reason}).",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkFaint,
        )
        Text(
            "This covers terminal commands, builds, file search and checkpoints. Whatever the setting, Aurora always holds back " +
                "when the phone is very hot or the battery is almost empty and not charging.",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkFaint,
        )
    }
}

/**
 * How hard models think. The same setting as the Reasoning chip above the message box. Auto leaves each model at its own default;
 * the other levels are sent in the form each provider uses (effort, thinking level or budget).
 */
@Composable
private fun ReasoningCard(
    level: com.aurora.agent.model.ReasoningLevel,
    model: com.aurora.agent.model.ModelInfo?,
    onLevel: (com.aurora.agent.model.ReasoningLevel) -> Unit,
) {
    val rows = com.aurora.agent.model.ReasoningLevel.entries.chunked(4)
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp), tint = 0.5f).padding(16.dp).animateContentSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Reasoning level", style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink)
        for (row in rows) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (l in row) {
                    val selected = l == level
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) Aurora.Magenta.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.06f))
                            .clickable { onLevel(l) }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(l.label, style = MaterialTheme.typography.labelLarge, color = if (selected) Aurora.Ink else Aurora.InkDim)
                    }
                }
                // Keeps the last row's buttons the same width as the rows above it.
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        Text(level.blurb + ".", style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
        Text(
            com.aurora.agent.provider.Reasoning.describe(
                level,
                model,
                model?.providerId,
                model?.let { m -> Providers.byId(m.providerId)?.let { com.aurora.agent.model.apiFormatFor(it, m) } },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkFaint,
        )
        Text(
            "The default for every chat; a chat's own Reasoning chip overrides it for that chat only. A level a model does not " +
                "accept is lowered one step and tried again (see the Debug log). Claude thinks only when Show thinking is on or a level chosen here.",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkFaint,
        )
    }
}

/** Which web search the agent uses: the model's own when its provider has one, or Aurora's. */
@Composable
private fun WebSearchCard(native: Boolean, onChange: (Boolean) -> Unit) {
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp), tint = 0.5f).clickable { onChange(!native) }.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Use the model's built-in web search", style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink)
                Text(
                    "Models whose maker runs its own search (GPT-4.1/5, o3, Claude, Gemini 3, Grok 4, Perplexity) use it; their maker " +
                        "bills it like any other use of that model. Every other model, or all of them with this off, uses Aurora's free search " +
                        "(SearXNG on this phone, then Startpage, DuckDuckGo, Bing and Mojeek). OpenRouter's paid fallback search is never used.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Aurora.InkFaint,
                )
            }
            Spacer(Modifier.width(10.dp))
            Switch(
                checked = native,
                onCheckedChange = onChange,
                colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = Aurora.Magenta, uncheckedTrackColor = Aurora.CodeBg),
            )
        }
    }
}

/** SearXNG on the phone: status (with the reason and log when it fails), the one-time Termux setup command, and its address. */
@Composable
private fun SearxngCard(url: String, onUrl: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    var checkKey by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf<com.aurora.agent.service.Searxng.Status?>(null) }
    // Checks again whenever the screen comes back (e.g. after running the setup command in Termux).
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) { checkKey++ }
    }
    LaunchedEffect(url, checkKey) {
        if (checkKey == 0) return@LaunchedEffect
        status = null
        status = com.aurora.agent.service.Searxng.ensureRunning(context, url, waitMs = 150_000, force = true)
    }
    var copied by remember { mutableStateOf(false) }
    var editing by remember(url) { mutableStateOf(url) }
    val st = status
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp), tint = 0.5f).padding(16.dp).animateContentSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Free web search: SearXNG first", style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink)
        Text(
            "Models without their own search use SearXNG running in Termux on this phone: it asks Google, Bing, DuckDuckGo, " +
                "Brave, Wikipedia and more at once, with no key, quota or bill. When it isn't reachable, Aurora searches " +
                "Startpage, then DuckDuckGo, then Bing, then Mojeek. Aurora starts SearXNG when it needs it and it stops itself after 10 idle minutes, " +
                "so it only uses memory while you search. It loads just a few engines to stay light.",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkFaint,
        )
        if (st == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Aurora.InkDim)
                Spacer(Modifier.width(10.dp))
                Text(
                    "Checking SearXNG, starting it if needed (the first start can take a minute or two)…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Aurora.Ink,
                )
            }
        } else {
            StatusLine(if (st.ok) "SearXNG is running" else "SearXNG isn't running", st.ok)
            if (!st.ok) {
                Text(st.message, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
                if (st.log.isNotBlank()) {
                    Text(
                        st.log.lines().takeLast(14).joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                        color = Aurora.InkFaint,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.Black.copy(alpha = 0.25f))
                            .padding(8.dp),
                    )
                }
                if (!st.installed) {
                    Text(
                        "1. Copy the setup command  2. Paste it into Termux and press Enter (native setup, with step time limits)  3. Come back here; it checks by itself.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.InkDim,
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
            PillButton("Check", { checkKey++ }, filled = false)
            PillButton(if (copied) "Copied" else "Copy setup command", {
                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("SearXNG setup", com.aurora.agent.service.Searxng.setupCommand(context)))
                copied = true
            })
        }
        OutlinedTextField(
            value = editing,
            onValueChange = { editing = it },
            label = { Text("SearXNG address") },
            singleLine = true,
            colors = fieldColors(),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.fillMaxWidth(),
        )
        if (editing.trim().trimEnd('/') != url) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                PillButton("Save address", { onUrl(editing) })
            }
        }
    }
}
