package com.aurora.agent.ui.history

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material.icons.filled.Delete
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.agent.ChatViewModel
import com.aurora.agent.data.AppGraph
import com.aurora.agent.model.AuditEntry
import com.aurora.agent.ui.chat.PillButton
import com.aurora.agent.ui.chat.PulseDot
import com.aurora.agent.ui.chat.StaticDot
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
private fun TopBar(title: String, onBack: () -> Unit, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Aurora.Ink)
        }
        Spacer(Modifier.width(4.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        trailing()
    }
}

private fun formatTime(t: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(t))

/** Saved chats, newest first. Filtered to the current folder unless "All" is on. */
@Composable
fun ChatsScreen(vm: ChatViewModel, onBack: () -> Unit) {
    val chats by vm.chats.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val wsState by vm.workspaces.collectAsStateWithLifecycle()
    val activity by vm.activity.collectAsStateWithLifecycle()
    val projects by vm.projects.collectAsStateWithLifecycle()
    val projectNames = projects.associate { it.id to it.name }
    var showAll by remember { mutableStateOf(true) }
    var confirmDelete by remember { mutableStateOf<String?>(null) }
    val names = wsState.workspaces.associate { it.id to it.name }
    val shown = if (showAll) chats else chats.filter { it.workspaceId == state.workspaceId }

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        TopBar("Chats", onBack) {
            PillButton(if (showAll) "All folders" else "This folder", { showAll = !showAll }, filled = false)
        }
        if (activity.isNotEmpty()) {
            val working = activity.values.count { it.running }
            val waiting = activity.values.count { it.awaitingApproval }
            Text(
                buildList {
                    if (working > 0) add("$working working")
                    if (waiting > 0) add("$waiting waiting for approval")
                }.joinToString(" · ").ifEmpty { "Background jobs running" } + ". Chats keep running while you switch.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }
        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (shown.isEmpty()) {
                item(key = "empty") {
                    Text("No saved chats yet.", style = MaterialTheme.typography.bodyMedium, color = Aurora.InkFaint)
                }
            }
            items(shown, key = { it.id }) { c ->
                val current = c.id == state.chatId
                val live = activity[c.id]
                Row(
                    Modifier
                        .fillMaxWidth()
                        .glass(
                            RoundedCornerShape(16.dp),
                            tint = 0.55f,
                            glow = when {
                                live?.awaitingApproval == true -> Aurora.Amber
                                current -> Aurora.Magenta
                                live?.running == true -> Aurora.Cyan
                                else -> null
                            },
                        )
                        .clickable {
                            vm.openChat(c.id)
                            onBack()
                        }
                        .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(c.title, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val where = (c.projectId?.let { pid -> projectNames[pid]?.let { "◆ $it · " } } ?: "") +
                            (c.workspaceId?.let { names[it] ?: "removed folder" } ?: "no folder")
                        Text(
                            "${formatTime(c.updatedAt)} · $where · ${c.messageCount} messages",
                            style = MaterialTheme.typography.bodySmall,
                            color = Aurora.InkDim,
                        )
                        if (live != null) {
                            val (label, color) = when {
                                live.awaitingApproval -> "Needs you (approval or question)" to Aurora.Amber
                                live.running -> (live.status ?: "Working…") to Aurora.Cyan
                                else -> "${live.backgroundJobs} background job" + (if (live.backgroundJobs == 1) "" else "s") to Aurora.Violet
                            }
                            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                PulseDot(color)
                                Spacer(Modifier.width(6.dp))
                                Text(label, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Box(
                        Modifier.size(42.dp).clip(CircleShape).clickable { confirmDelete = c.id },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Default.Delete, "Delete chat", tint = Aurora.InkDim, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }

    confirmDelete?.let { id ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            containerColor = Color(0xFF140C28),
            titleContentColor = Aurora.Ink,
            textContentColor = Aurora.InkDim,
            title = { Text("Delete this chat?") },
            text = { Text("The conversation is removed from this phone. Files it changed stay as they are.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteChat(id)
                    confirmDelete = null
                }) { Text("Delete", color = Aurora.Danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel", color = Aurora.InkDim) } },
        )
    }
}

/** Every tool call made in one workspace, with export to a file of the user's choice. */
@Composable
fun ActivityLogScreen(workspaceId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val audit = remember { AppGraph.audit(context) }
    val wsState by AppGraph.workspaces(context).state.collectAsStateWithLifecycle()
    val name = wsState.workspaces.firstOrNull { it.id == workspaceId }?.name ?: "Workspace"
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<AuditEntry>>(emptyList()) }
    var reloadKey by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(workspaceId, reloadKey) {
        entries = withContext(Dispatchers.IO) { audit.read(workspaceId) }
    }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            scope.launch {
                message = withContext(Dispatchers.IO) {
                    runCatching {
                        val out = context.contentResolver.openOutputStream(uri) ?: error("Can't open the file")
                        audit.exportTo(workspaceId, out)
                        "Exported ${entries.size} entries."
                    }.getOrElse { "Export failed: ${it.message}" }
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        TopBar("Activity · $name", onBack)
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PillButton("Export", { exporter.launch("aurora-activity-$name.jsonl") }, enabled = entries.isNotEmpty())
            PillButton(
                "Clear",
                {
                    scope.launch {
                        withContext(Dispatchers.IO) { audit.clear(workspaceId) }
                        reloadKey++
                    }
                },
                filled = false,
                color = Aurora.Danger,
                enabled = entries.isNotEmpty(),
            )
        }
        message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = Aurora.Mint, modifier = Modifier.padding(horizontal = 20.dp))
        }
        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (entries.isEmpty()) {
                item(key = "empty") {
                    Text("No activity yet.", style = MaterialTheme.typography.bodyMedium, color = Aurora.InkFaint)
                }
            }
            items(entries) { e ->
                val color = when (e.status) {
                    "DONE" -> Aurora.Mint
                    "DENIED", "BLOCKED" -> Aurora.Amber
                    else -> Aurora.Danger
                }
                Row(
                    Modifier.fillMaxWidth().glass(RoundedCornerShape(14.dp), tint = 0.55f).padding(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    StaticDot(color, Modifier.padding(top = 5.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(e.tool, fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = Aurora.Ink, modifier = Modifier.weight(1f))
                            Text(e.status.lowercase(), style = MaterialTheme.typography.labelSmall, color = color)
                        }
                        Text(e.summary, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
                        Text(formatTime(e.time), style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
                    }
                }
            }
        }
    }
}
