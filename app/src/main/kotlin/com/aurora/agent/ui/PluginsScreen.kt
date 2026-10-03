package com.aurora.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.agent.data.AppGraph
import com.aurora.agent.plugins.PluginLimits
import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.plugins.PluginSettingField
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.plugins.PluginCallHost
import com.aurora.agent.ui.plugins.PluginCallRequest
import com.aurora.agent.ui.plugins.PluginPageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The largest file the on-phone editor takes (the store's own limit); bigger ones stop earlier. */
private const val EDIT_MAX_BYTES = PluginLimits.FILE_BYTES_MAX

/** Above this size the editor says it may be slow on a phone. */
private const val SLOW_EDIT_BYTES = 200_000

/** How much of a read-only file is shown on the phone. */
private const val VIEW_MAX_CHARS = 120_000

/**
 * The Plugins screen: everything the user can see and change about their plugins. A plugin is
 * created from the chat ("ask Aurora for a capability"); here it can be enabled, disabled, edited
 * with AI, rolled back to an earlier version, exported and deleted. Safe mode lives at the top:
 * it must stay reachable even when a plugin misbehaves.
 */
@Composable
fun PluginsScreen(onBack: () -> Unit, onEditWithAI: (String) -> Unit) {
    val context = LocalContext.current
    val registry = remember { AppGraph.plugins(context) }
    val plugins by registry.plugins.collectAsStateWithLifecycle()
    val safeMode by registry.safeMode.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf("") }
    var confirmDelete by rememberSaveable { mutableStateOf("") }
    // The file being read or edited (a path inside the plugin's files/), whether the manifest is
    // open, and whether the plugin's page is drawn. [filesNonce] makes the file list re-read after
    // a save, rename, delete or addition; [activeCall] is a running page-button call.
    var openFile by rememberSaveable { mutableStateOf("") }
    var openManifest by rememberSaveable { mutableStateOf(false) }
    var openPage by rememberSaveable { mutableStateOf(false) }
    var filesNonce by remember { mutableStateOf(0) }
    var activeCall by remember { mutableStateOf<PluginCallRequest?>(null) }
    val closeView: () -> Unit = { openFile = ""; openManifest = false; openPage = false }

    BackHandler {
        when {
            openFile.isNotEmpty() || openManifest || openPage -> closeView()
            selected.isNotEmpty() -> selected = ""
            else -> onBack()
        }
    }
    Box(Modifier.fillMaxSize().background(Aurora.Bg).systemBarsPadding()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = {
                    when {
                        openFile.isNotEmpty() || openManifest || openPage -> closeView()
                        selected.isNotEmpty() -> selected = ""
                        else -> onBack()
                    }
                }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Aurora.Ink)
                }
                Text(
                    when {
                        openManifest -> "plugin.json"
                        openPage -> "Page"
                        openFile.isNotEmpty() -> openFile
                        selected.isEmpty() -> "Plugins"
                        else -> plugins.find { it.manifest.id == selected }?.manifest?.name ?: "Plugin"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    color = Aurora.Ink,
                )
            }

            if (selected.isEmpty()) {
                SafeModeCard(safeMode, if (safeMode) registry.store.safeModeReason() else null) { on ->
                    scope.launch { withContext(Dispatchers.IO) { registry.setSafeMode(on) } }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search plugins") },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    singleLine = true,
                )
                val categories = plugins.map { it.manifest.category }.distinct().sorted()
                if (categories.size > 1) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChipText("All", category.isEmpty()) { category = "" }
                        for (c in categories) FilterChipText(c, category == c) { category = c }
                    }
                }
                val shown = plugins.filter { p ->
                    (category.isEmpty() || p.manifest.category == category) &&
                        (query.isBlank() || p.manifest.name.contains(query, true) || p.manifest.description.contains(query, true) || p.manifest.id.contains(query, true))
                }
                if (shown.isEmpty()) {
                    Text(
                        "No plugins yet. Ask Aurora for a capability and it can become one (" +
                            "“make me a tool that …”); the plugin then appears here.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Aurora.InkDim,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                }
                for (p in shown) {
                    PluginCard(
                        plugin = p,
                        onOpen = { selected = p.manifest.id },
                        onToggle = { on -> scope.launch { withContext(Dispatchers.IO) { registry.setEnabled(p.manifest.id, on) } } },
                    )
                }
            } else {
                plugins.find { it.manifest.id == selected }?.let { p ->
                    when {
                        openPage -> PageScreen(
                            plugin = p,
                            registry = registry,
                            onCall = { tool, args -> activeCall = PluginCallRequest(p.manifest.id, tool, args, "${p.manifest.name}: $tool") },
                        )
                        openManifest -> ManifestScreen(
                            plugin = p,
                            registry = registry,
                            onClose = { closeView() },
                            onSaved = { filesNonce++ },
                            onToast = { text ->
                                android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
                            },
                        )
                        openFile.isNotEmpty() -> FileScreen(
                            plugin = p,
                            path = openFile,
                            content = String(
                                runCatching { registry.store.readFile(p.manifest.id, openFile) }.getOrNull() ?: ByteArray(0),
                                Charsets.UTF_8,
                            ),
                            editable = true,
                            onSave = { text ->
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) {
                                        registry.store.writeFile(p.manifest.id, openFile, text.toByteArray(Charsets.UTF_8))
                                    }
                                    if (r.ok) {
                                        android.widget.Toast.makeText(context, "Saved $openFile.", android.widget.Toast.LENGTH_SHORT).show()
                                    } else {
                                        android.widget.Toast.makeText(context, r.error ?: "Could not save.", android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            onClose = { closeView(); filesNonce++ },
                            onToast = { text ->
                                android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
                            },
                        )
                        else -> PluginDetail(
                            plugin = p,
                            registry = registry,
                            onEditWithAI = onEditWithAI,
                            onOpenFile = { openFile = it },
                            onOpenManifest = { openManifest = true },
                            onOpenPage = { openPage = true },
                            onNewFile = { openFile = it },
                            filesNonce = filesNonce,
                            onFilesChanged = { filesNonce++ },
                            onDelete = { confirmDelete = p.manifest.id },
                            onToast = { text ->
                                android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(40.dp))
        }
    }

    // A page button's call: the same decisions, approval and result sheet as a quick action.
    PluginCallHost(registry, { null }, activeCall) { activeCall = null }

    confirmDelete.takeIf { it.isNotEmpty() }?.let { id ->
        val p = plugins.find { it.manifest.id == id }
        AlertDialog(
            onDismissRequest = { confirmDelete = "" },
            title = { Text("Delete plugin?") },
            text = { Text("\"${p?.manifest?.name ?: id}\" and all of its history will be removed.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch { withContext(Dispatchers.IO) { registry.delete(id) } }
                    confirmDelete = ""
                    selected = ""
                }) { Text("Delete", color = Aurora.Amber) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = "" }) { Text("Keep") } },
        )
    }
}

@Composable
private fun SafeModeCard(on: Boolean, reason: String?, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Safe mode", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
            Text(
                when (reason) {
                    "crash" -> "Turned on automatically: the app crashed while plugins were active. Turn it off when you trust them again."
                    else -> "Disables every plugin at once. Reachable even when a plugin misbehaves."
                },
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
            )
        }
        Switch(
            checked = on,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Aurora.Magenta, checkedTrackColor = Aurora.Violet),
        )
    }
}

@Composable
private fun FilterChipText(label: String, active: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .background(if (active) Aurora.Magenta.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.06f), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (active) Aurora.Ink else Aurora.InkDim)
    }
}

@Composable
private fun PluginCard(plugin: PluginRegistry.PluginInfo, onOpen: () -> Unit, onToggle: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .background(Color.White.copy(alpha = 0.05f), RoundedCornerShape(18.dp))
            .clickable(onClick = onOpen)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(plugin.manifest.name, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                Spacer(Modifier.width(8.dp))
                Text("v${plugin.manifest.version} · ${plugin.manifest.author}", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
            }
            Text(plugin.manifest.description, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim, maxLines = 2)
            Text(
                buildString {
                    append(plugin.manifest.category)
                    if (plugin.manifest.contributes.tools.isNotEmpty()) append(" · tools: ")
                    append(plugin.manifest.contributes.tools.joinToString(", ") { it.name })
                    if (plugin.manifest.permissions.isEmpty()) append(" · no permissions") else append(" · ").append(plugin.manifest.permissions.joinToString(", "))
                },
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.InkFaint,
                maxLines = 1,
            )
        }
        Switch(
            checked = plugin.enabled,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(checkedThumbColor = Aurora.Magenta, checkedTrackColor = Aurora.Violet),
        )
    }
}

/** One plugin's details: settings from its own schema, its files, its history and its actions. */
@Composable
private fun PluginDetail(
    plugin: PluginRegistry.PluginInfo,
    registry: PluginRegistry,
    onEditWithAI: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onOpenManifest: () -> Unit,
    onOpenPage: () -> Unit,
    onNewFile: (String) -> Unit,
    filesNonce: Int,
    onFilesChanged: () -> Unit,
    onDelete: () -> Unit,
    onToast: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val store = registry.store
    val settings = remember(plugin.manifest.id, plugin.revision) { store.readSettings(plugin.manifest.id) }
    val files = remember(plugin.manifest.id, plugin.revision, filesNonce) { store.listFiles(plugin.manifest.id) }
    val history = remember(plugin.manifest.id, plugin.revision) { store.historySlots(plugin.manifest.id) }
    var renameFrom by remember { mutableStateOf<String?>(null) }
    var deletePath by remember { mutableStateOf<String?>(null) }
    var addingFile by remember { mutableStateOf(false) }
    var newFilePath by remember { mutableStateOf("") }

    Column(Modifier.fillMaxWidth()) {
        Text(plugin.manifest.description, style = MaterialTheme.typography.bodyMedium, color = Aurora.InkDim)
        Text(
            "by ${plugin.manifest.author} · version ${plugin.manifest.version} · revision ${plugin.revision} · ${plugin.manifest.category}",
            style = MaterialTheme.typography.labelSmall,
            color = Aurora.InkFaint,
        )
        Text(
            "Permissions: ${plugin.manifest.permissions.joinToString(", ").ifEmpty { "none" }}",
            style = MaterialTheme.typography.labelSmall,
            color = Aurora.InkFaint,
        )

        if (plugin.manifest.contributes.settings.isNotEmpty()) {
            DetailLabel("Settings")
            for (field in plugin.manifest.contributes.settings) {
                SettingRow(
                    initial = settings.opt(field.key) ?: field.default,
                    field = field,
                    onSave = { value ->
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { store.writeSetting(plugin.manifest.id, field.key, value) }
                            r.error?.let { onToast(it) }
                        }
                    },
                )
            }
        }

        if (plugin.manifest.contributes.tools.isNotEmpty()) {
            DetailLabel("Tools")
            for (t in plugin.manifest.contributes.tools) {
                Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text("${t.name} (${t.kind})", style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink)
                    Text(
                        "${t.description} — ${t.run.runtime} ${t.run.entry}, limit ${t.run.timeoutSec} s",
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.InkDim,
                    )
                }
            }
        }

        DetailLabel("Files")
        Text(
            "Tap a file to read or edit it; saves go into the plugin's own folder and are audited. " +
                "plugin.json is editable too: Save runs the full validator and refuses a broken manifest with its problems. " +
                "A file that the manifest or the page still uses cannot be renamed or deleted — edit plugin.json first.",
            style = MaterialTheme.typography.labelSmall,
            color = Aurora.InkFaint,
        )
        val pagePath = plugin.manifest.contributes.ui?.page
        if (pagePath != null) {
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onOpenPage).padding(vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Page: $pagePath", style = MaterialTheme.typography.bodySmall, color = Aurora.Ink, modifier = Modifier.weight(1f))
                Text("draw", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
            }
        }
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onOpenManifest).padding(vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("plugin.json", style = MaterialTheme.typography.bodySmall, color = Aurora.Ink, modifier = Modifier.weight(1f))
            Text("manifest · editable", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
        }
        for (path in files) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    path,
                    style = MaterialTheme.typography.bodySmall,
                    color = Aurora.Ink,
                    modifier = Modifier.weight(1f).clickable { onOpenFile(path) }.padding(vertical = 4.dp),
                )
                TextButton(onClick = { renameFrom = path }) { Text("Rename", color = Aurora.Cyan) }
                TextButton(onClick = { deletePath = path }) { Text("Delete", color = Aurora.Amber) }
            }
        }
        TextButton(onClick = { newFilePath = ""; addingFile = true }) { Text("Add file…", color = Aurora.Cyan) }

        if (history.isNotEmpty()) {
            DetailLabel("History")
            for ((slot, version) in history) {
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Slot $slot — version $version", style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim, modifier = Modifier.weight(1f))
                    TextButton(onClick = { scope.launch { withContext(Dispatchers.IO) { registry.rollback(plugin.manifest.id, slot) } } }) {
                        Text("Restore", color = Aurora.Cyan)
                    }
                }
            }
        }

        DetailLabel("Actions")
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(onClick = {
                onEditWithAI("Read the plugin \"${plugin.manifest.id}\" with plugin_read and help me improve it.")
            }) { Text("Edit with AI", color = Aurora.Cyan) }
            TextButton(onClick = {
                scope.launch {
                    val zip = withContext(Dispatchers.IO) { store.exportZip(plugin.manifest.id) }
                    if (zip == null) {
                        onToast("Could not export this plugin.")
                    } else {
                        copyToClipboard(
                            context,
                            org.json.JSONObject().put("zip_base64", java.util.Base64.getEncoder().encodeToString(zip)).toString(),
                        )
                        onToast("Export copied to the clipboard.")
                    }
                }
            }) { Text("Export", color = Aurora.Cyan) }
            TextButton(onClick = onDelete) { Text("Delete", color = Aurora.Amber) }
        }
    }

    renameFrom?.let { from ->
        var to by remember(from) { mutableStateOf(from) }
        AlertDialog(
            onDismissRequest = { renameFrom = null },
            title = { Text("Rename file") },
            text = {
                Column {
                    Text("A path inside the plugin's files.", style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
                    OutlinedTextField(value = to, onValueChange = { to = it }, label = { Text("New path") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = to.trim()
                    renameFrom = null
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { registry.renameFile(plugin.manifest.id, from, target) }
                        if (!r.ok) onToast(r.error ?: "Could not rename.") else onFilesChanged()
                    }
                }) { Text("Rename", color = Aurora.Cyan) }
            },
            dismissButton = { TextButton(onClick = { renameFrom = null }) { Text("Cancel") } },
        )
    }

    deletePath?.let { path ->
        AlertDialog(
            onDismissRequest = { deletePath = null },
            title = { Text("Delete file?") },
            text = { Text("$path will be removed from the plugin. A file the manifest or page still uses is refused.") },
            confirmButton = {
                TextButton(onClick = {
                    deletePath = null
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { registry.deleteFile(plugin.manifest.id, path) }
                        if (!r.ok) onToast(r.error ?: "Could not delete.") else onFilesChanged()
                    }
                }) { Text("Delete", color = Aurora.Amber) }
            },
            dismissButton = { TextButton(onClick = { deletePath = null }) { Text("Keep") } },
        )
    }

    if (addingFile) {
        AlertDialog(
            onDismissRequest = { addingFile = false },
            title = { Text("New file") },
            text = {
                Column {
                    Text(
                        "A path inside the plugin's files, like scripts/run.py or ui/page.json. It opens in the editor; Save writes it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.InkDim,
                    )
                    OutlinedTextField(value = newFilePath, onValueChange = { newFilePath = it }, label = { Text("Path") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val path = newFilePath.trim()
                    addingFile = false
                    if (path.isNotEmpty()) onNewFile(path)
                }) { Text("Create", color = Aurora.Cyan) }
            },
            dismissButton = { TextButton(onClick = { addingFile = false }) { Text("Cancel") } },
        )
    }
}

/** plugin.json hand-edited: Save validates with the real built-in names, snapshots and keeps enabled. */
@Composable
private fun ManifestScreen(
    plugin: PluginRegistry.PluginInfo,
    registry: PluginRegistry,
    onClose: () -> Unit,
    onSaved: () -> Unit,
    onToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val content = remember(plugin.manifest.id, plugin.revision) {
        runCatching { plugin.manifest.toJson().toString(2) }.getOrDefault(plugin.manifest.toJson().toString())
    }
    var text by remember(plugin.manifest.id, plugin.revision) { mutableStateOf(content) }
    var baseline by remember(plugin.manifest.id, plugin.revision) { mutableStateOf(content) }
    var problems by remember { mutableStateOf<List<String>>(emptyList()) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val dirty = text != baseline
    val canEdit = content.toByteArray(Charsets.UTF_8).size <= EDIT_MAX_BYTES

    BackHandler { if (dirty) confirmDiscard = true else onClose() }

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Save runs the full validator and the file checks; a bad manifest is refused and nothing changes.",
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.InkFaint,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { copyToClipboard(context, text); onToast("Copied.") }) { Text("Copy", color = Aurora.Cyan) }
            TextButton(enabled = dirty && canEdit, onClick = {
                scope.launch {
                    val r = withContext(Dispatchers.IO) { registry.saveManifest(plugin.manifest.id, text) }
                    if (r.ok) {
                        baseline = text
                        problems = emptyList()
                        onSaved()
                        onToast("Saved plugin.json.")
                    } else {
                        problems = (r.error ?: "Could not save.").split("; ").map { it.trim() }.filter { it.isNotEmpty() }
                    }
                }
            }) { Text("Save", color = if (dirty && canEdit) Aurora.Cyan else Aurora.InkFaint) }
        }
        if (problems.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth().padding(vertical = 6.dp).background(Aurora.Danger.copy(alpha = 0.12f), RoundedCornerShape(12.dp)).padding(12.dp),
            ) {
                Text("Refused — nothing changed:", style = MaterialTheme.typography.labelMedium, color = Aurora.Danger)
                problems.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim) }
            }
        }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it; problems = emptyList() },
            modifier = Modifier.fillMaxWidth().height(460.dp),
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard changes?") },
            text = { Text("plugin.json has unsaved changes.") },
            confirmButton = { TextButton(onClick = { confirmDiscard = false; onClose() }) { Text("Discard", color = Aurora.Amber) } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } },
        )
    }
}

/** The plugin's page, drawn by the one renderer; buttons run plugin tools through the shared call path. */
@Composable
private fun PageScreen(
    plugin: PluginRegistry.PluginInfo,
    registry: PluginRegistry,
    onCall: (String, String) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            "Drawn from ${plugin.manifest.contributes.ui?.page ?: "a page"} by the app's renderer.",
            style = MaterialTheme.typography.labelSmall,
            color = Aurora.InkFaint,
        )
        PluginPageView(plugin = plugin, store = registry.store) { tool, args -> onCall(tool, args) }
    }
}

/** One plugin file: scripts and the page are edited and saved in place. */
@Composable
private fun FileScreen(
    plugin: PluginRegistry.PluginInfo,
    path: String,
    content: String,
    editable: Boolean,
    onSave: (String) -> Unit,
    onClose: () -> Unit,
    onToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val canEdit = editable && content.toByteArray(Charsets.UTF_8).size <= EDIT_MAX_BYTES
    var text by remember(plugin.manifest.id, path, plugin.revision) { mutableStateOf(content) }
    var baseline by remember(plugin.manifest.id, path, plugin.revision) { mutableStateOf(content) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val dirty = canEdit && text != baseline

    BackHandler { if (dirty) confirmDiscard = true else onClose() }

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    !editable -> "Read-only."
                    !canEdit -> "Over ${EDIT_MAX_BYTES / 1024} KB: too large to edit on the phone."
                    content.toByteArray(Charsets.UTF_8).size > SLOW_EDIT_BYTES -> "Large file: opening and saving may be slow. Saves into the plugin's own folder."
                    else -> "Edits save into the plugin's own folder."
                },
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.InkFaint,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { copyToClipboard(context, text); onToast("Copied.") }) { Text("Copy", color = Aurora.Cyan) }
            if (canEdit) {
                TextButton(enabled = dirty, onClick = { onSave(text); baseline = text }) {
                    Text("Save", color = if (dirty) Aurora.Cyan else Aurora.InkFaint)
                }
            }
        }
        if (canEdit) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth().height(460.dp),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
        } else {
            val shown = if (text.length > VIEW_MAX_CHARS) text.take(VIEW_MAX_CHARS) else text
            SelectionContainer {
                Text(
                    shown,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = Aurora.Ink,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                )
            }
            if (text.length > VIEW_MAX_CHARS) {
                Text("… (showing the first part)", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard changes?") },
            text = { Text("$path has unsaved changes.") },
            confirmButton = { TextButton(onClick = { confirmDiscard = false; onClose() }) { Text("Discard", color = Aurora.Amber) } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } },
        )
    }
}

@Composable
private fun DetailLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = Aurora.InkFaint, modifier = Modifier.padding(top = 14.dp, bottom = 4.dp))
}

/** One setting from the plugin's own schema; the value only ever lives in the plugin's folder. */
@Composable
private fun SettingRow(initial: Any?, field: PluginSettingField, onSave: (Any?) -> Unit) {
    var value by remember(field.key, initial) { mutableStateOf(initial?.toString() ?: "") }
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(field.label, style = MaterialTheme.typography.bodySmall, color = Aurora.Ink, modifier = Modifier.width(120.dp))
        when (field.type) {
            "bool" -> Switch(
                checked = value == "true",
                onCheckedChange = { value = it.toString(); onSave(it) },
                colors = SwitchDefaults.colors(checkedThumbColor = Aurora.Magenta, checkedTrackColor = Aurora.Violet),
            )
            "int" -> {
                OutlinedTextField(value = value, onValueChange = { value = it }, modifier = Modifier.weight(1f), singleLine = true)
                TextButton(onClick = { onSave(value.toIntOrNull() ?: field.default) }) { Text("Save", color = Aurora.Cyan) }
            }
            else -> {
                OutlinedTextField(value = value, onValueChange = { value = it }, modifier = Modifier.weight(1f), singleLine = true)
                TextButton(onClick = { onSave(value.take(PluginLimits.SETTINGS_STRING_DEFAULT_MAX)) }) { Text("Save", color = Aurora.Cyan) }
            }
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clip?.setPrimaryClip(ClipData.newPlainText("Aurora", text))
}
