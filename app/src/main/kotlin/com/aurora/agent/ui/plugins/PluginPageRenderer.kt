package com.aurora.agent.ui.plugins

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.aurora.agent.plugins.PluginPage
import com.aurora.agent.plugins.PluginPageNode
import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.plugins.PluginSettingField
import com.aurora.agent.plugins.PluginStore
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The one function that draws a plugin page. It walks the validated vocabulary from [PluginPage]
 * and nothing else: settings bind through [PluginStore.writeSetting] (so the schema still checks
 * every write), buttons go through [onCallTool] (the shared call path, with its approval floor),
 * and a page that fails its own validation shows the problem list instead of drawing.
 */
@Composable
fun PluginPageView(
    plugin: PluginRegistry.PluginInfo,
    store: PluginStore,
    onCallTool: (tool: String, argsJson: String) -> Unit,
) {
    val pagePath = plugin.manifest.contributes.ui?.page
    if (pagePath == null) {
        Text("This plugin has no page.", style = MaterialTheme.typography.bodyMedium, color = Aurora.InkDim)
        return
    }
    val bytes = remember(plugin.manifest.id, plugin.revision, pagePath) { store.readFile(plugin.manifest.id, pagePath) }
    if (bytes == null) {
        PageError("The page file \"$pagePath\" is missing from the plugin.", emptyList())
        return
    }
    val text = String(bytes, Charsets.UTF_8)
    val doc = remember(text, plugin.manifest.id, plugin.revision) { PluginPage.parse(text, plugin.manifest) }
    if (!doc.ok) {
        PageError("This page can't be drawn: its file does not match the page rules.", doc.problems)
        return
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (node in doc.nodes) NodeView(plugin, store, node, onCallTool)
    }
}

@Composable
private fun PageError(title: String, problems: List<String>) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 8.dp).glass(RoundedCornerShape(16.dp), tint = 0.5f, glow = Aurora.Danger).padding(14.dp),
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = Aurora.Danger)
        for (p in problems.take(12)) {
            Text("• $p", style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
        }
        if (problems.size > 12) Text("… and ${problems.size - 12} more", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
    }
}

@Composable
private fun NodeView(
    plugin: PluginRegistry.PluginInfo,
    store: PluginStore,
    node: PluginPageNode,
    onCallTool: (String, String) -> Unit,
) {
    when (node.type) {
        "card" -> Column(
            Modifier.fillMaxWidth().padding(vertical = 4.dp).glass(RoundedCornerShape(16.dp), tint = 0.45f).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            node.text?.let { Text(it, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink) }
            for (child in node.children) NodeView(plugin, store, child, onCallTool)
        }
        "row" -> Row(
            Modifier.fillMaxWidth().padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (child in node.children) Box(Modifier.weight(1f)) { NodeView(plugin, store, child, onCallTool) }
        }
        "text" -> Text(
            node.text ?: "",
            style = when (node.style) {
                "title" -> MaterialTheme.typography.titleMedium
                "label" -> MaterialTheme.typography.labelMedium
                "mono" -> MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                "dim" -> MaterialTheme.typography.bodySmall
                else -> MaterialTheme.typography.bodyMedium
            },
            color = if (node.style == "dim") Aurora.InkDim else Aurora.Ink,
        )
        "list" -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            node.items.forEachIndexed { i, item ->
                Text(
                    (if (node.ordered) "${i + 1}. " else "• ") + item,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Aurora.InkDim,
                )
            }
        }
        "divider" -> Box(Modifier.fillMaxWidth().height(1.dp).background(Aurora.InkFaint.copy(alpha = 0.25f)))
        "switch" -> SettingSwitch(plugin, store, node)
        "text_field" -> SettingField(plugin, store, node)
        "dropdown" -> SettingDropdown(plugin, store, node)
        "button" -> Box(
            Modifier
                .clip(RoundedCornerShape(50))
                .background(Aurora.Accent)
                .clickable { onCallTool(node.tool ?: return@clickable, node.args?.toString() ?: "{}") }
                .padding(horizontal = 16.dp, vertical = 9.dp),
        ) {
            Text(node.text ?: "Run", style = MaterialTheme.typography.labelMedium, color = Color.White)
        }
        "table" -> Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).glass(RoundedCornerShape(12.dp), tint = 0.35f).padding(10.dp)) {
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
                node.columns.forEach { c -> Text(c, style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint, modifier = Modifier.weight(1f)) }
            }
            for (row in node.rows) {
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    for ((i, cell) in row.withIndex()) {
                        Text(cell, style = MaterialTheme.typography.bodySmall, color = if (i == 0) Aurora.Ink else Aurora.InkDim, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
        "image" -> PageImage(plugin, store, node)
    }
}

@Composable
private fun field(plugin: PluginRegistry.PluginInfo, key: String?): PluginSettingField? =
    remember(plugin.manifest.id, plugin.revision, key) {
        key?.let { k -> plugin.manifest.contributes.settings.find { it.key == k } }
    }

@Composable
private fun savedValue(plugin: PluginRegistry.PluginInfo, store: PluginStore, key: String, fallback: Any?): Any? {
    val settings = remember(plugin.manifest.id, plugin.revision) { store.readSettings(plugin.manifest.id) }
    val v = settings.opt(key)
    return if (settings.isNull(key)) fallback else v
}

@Composable
private fun SettingSwitch(plugin: PluginRegistry.PluginInfo, store: PluginStore, node: PluginPageNode) {
    val key = node.setting ?: return
    val initial = savedValue(plugin, store, key, field(plugin, key)?.default) as? Boolean ?: false
    var checked by remember(plugin.manifest.id, plugin.revision, key) { mutableStateOf(initial) }
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(node.text ?: field(plugin, key)?.label ?: key, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = { on ->
                checked = on
                scope.launch { withContext(Dispatchers.IO) { store.writeSetting(plugin.manifest.id, key, on) } }
            },
            colors = SwitchDefaults.colors(checkedThumbColor = Aurora.Magenta, checkedTrackColor = Aurora.Violet),
        )
    }
}

@Composable
private fun SettingField(plugin: PluginRegistry.PluginInfo, store: PluginStore, node: PluginPageNode) {
    val key = node.setting ?: return
    val f = field(plugin, key)
    val initial = savedValue(plugin, store, key, f?.default)
    var text by remember(plugin.manifest.id, plugin.revision, key) { mutableStateOf(initial?.toString() ?: "") }
    val scope = rememberCoroutineScope()
    var saved by remember(plugin.manifest.id, plugin.revision, key) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(node.text ?: f?.label ?: key, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, modifier = Modifier.width(110.dp))
        OutlinedTextField(value = text, onValueChange = { text = it; saved = false }, modifier = Modifier.weight(1f), singleLine = true)
        TextButton(onClick = {
            val value: Any? = if (f?.type == "int") text.toIntOrNull() else text.take(2_000)
            scope.launch {
                val r = withContext(Dispatchers.IO) { store.writeSetting(plugin.manifest.id, key, value) }
                saved = r.ok
            }
        }) { Text(if (saved) "Saved" else "Save", color = if (saved) Aurora.Mint else Aurora.Cyan) }
    }
}

@Composable
private fun SettingDropdown(plugin: PluginRegistry.PluginInfo, store: PluginStore, node: PluginPageNode) {
    val key = node.setting ?: return
    val f = field(plugin, key)
    val initial = savedValue(plugin, store, key, f?.default)?.toString() ?: node.options.firstOrNull().orEmpty()
    var selected by remember(plugin.manifest.id, plugin.revision, key) { mutableStateOf(initial) }
    var expanded by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(node.text ?: f?.label ?: key, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, modifier = Modifier.width(110.dp))
        Box {
            Row(
                Modifier.clip(RoundedCornerShape(10.dp)).glass(RoundedCornerShape(10.dp), tint = 0.45f).clickable { expanded = true }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(selected.ifBlank { "Choose" }, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink)
                Spacer(Modifier.width(6.dp))
                Text("▾", style = MaterialTheme.typography.labelMedium, color = Aurora.InkDim)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, containerColor = Aurora.Panel) {
                for (option in node.options) {
                    DropdownMenuItem(
                        text = { Text(option, color = Aurora.Ink) },
                        onClick = {
                            expanded = false
                            selected = option
                            scope.launch { withContext(Dispatchers.IO) { store.writeSetting(plugin.manifest.id, key, option) } }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun PageImage(plugin: PluginRegistry.PluginInfo, store: PluginStore, node: PluginPageNode) {
    val file = node.file ?: return
    val bitmap = remember(plugin.manifest.id, plugin.revision, file) {
        val bytes = store.readFile(plugin.manifest.id, file) ?: return@remember null
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
    }
    if (bitmap == null) {
        Text("Image \"$file\" could not be loaded.", style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint)
    } else {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = file,
            modifier = Modifier.fillMaxWidth().then(node.height?.let { Modifier.height(it.dp) } ?: Modifier),
        )
    }
}
