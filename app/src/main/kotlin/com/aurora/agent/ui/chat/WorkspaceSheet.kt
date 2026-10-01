package com.aurora.agent.ui.chat

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.List
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aurora.agent.data.WorkspaceState
import com.aurora.agent.model.Workspace
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass

/**
 * Pick which folder the chat is sandboxed to. Adding a folder opens Android's folder picker,
 * which grants the app that one folder and nothing else.
 */
@Composable
fun WorkspaceSheet(
    state: WorkspaceState,
    currentId: String?,
    running: Boolean,
    onSelect: (String?) -> Unit,
    onAdd: (Uri) -> String?,
    onRemove: (String) -> Unit,
    onActivity: (String) -> Unit,
    projectCount: Int,
    onOpenProjects: () -> Unit,
    onDismiss: () -> Unit,
) {
    var error by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf<Workspace?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val problem = onAdd(uri)
            if (problem == null) onDismiss() else error = problem
        }
    }

    AuroraSheet(onDismiss = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .glass(RoundedCornerShape(16.dp), tint = 0.45f, glow = Aurora.Magenta)
                    .clickable(onClick = onOpenProjects)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("◆ Projects", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                    Text(
                        if (projectCount == 0) "Folder + prompt + model + subagent rules, saved together"
                        else "$projectCount project" + (if (projectCount == 1) "" else "s"),
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.InkDim,
                    )
                }
            }
            Text("Workspace", style = MaterialTheme.typography.titleLarge, color = Aurora.Ink, modifier = Modifier.padding(start = 4.dp))
            Text(
                "The agent only sees the folder you pick here. Switching starts a new chat.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
                modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
            )
            if (running) {
                Text("Stop the current run to switch folders.", style = MaterialTheme.typography.bodySmall, color = Aurora.Amber)
            }

            WorkspaceRow(
                title = "No folder",
                subtitle = "Plain chat. The model can't touch any files.",
                selected = currentId == null,
                enabled = !running,
                onClick = { onSelect(null) },
                actions = {},
            )

            state.workspaces.forEach { ws ->
                WorkspaceRow(
                    title = ws.name,
                    subtitle = "${ws.mode.label} mode",
                    selected = ws.id == currentId,
                    enabled = !running,
                    onClick = { onSelect(ws.id) },
                    actions = {
                        IconAction(Icons.Default.List, "Activity log") { onActivity(ws.id) }
                        IconAction(Icons.Default.Delete, "Remove folder") { confirmRemove = ws }
                    },
                )
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .glass(RoundedCornerShape(16.dp), tint = 0.35f, glow = Aurora.Cyan)
                    .clickable(enabled = !running) { picker.launch(null) }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Add, null, tint = Aurora.Cyan, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("Add a folder", style = MaterialTheme.typography.titleMedium, color = Aurora.Cyan)
                    Text(
                        "Opens Android's folder picker. Access is limited to that folder.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.InkDim,
                    )
                }
            }
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Aurora.Danger) }
            Spacer(Modifier.size(12.dp))
        }
    }

    confirmRemove?.let { ws ->
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            containerColor = Color(0xFF140C28),
            titleContentColor = Aurora.Ink,
            textContentColor = Aurora.InkDim,
            title = { Text("Remove \"${ws.name}\"?") },
            text = { Text("Aurora forgets this folder and gives its access back to Android. Your files are not touched.") },
            confirmButton = {
                TextButton(onClick = {
                    onRemove(ws.id)
                    confirmRemove = null
                }) { Text("Remove", color = Aurora.Danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = null }) { Text("Cancel", color = Aurora.InkDim) }
            },
        )
    }
}

@Composable
private fun WorkspaceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    actions: @Composable () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(16.dp), tint = 0.55f, glow = if (selected) Aurora.Mint else null)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StaticDot(if (selected) Aurora.Mint else Aurora.InkFaint)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
        }
        actions()
    }
}

@Composable
private fun IconAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(42.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = Aurora.InkDim, modifier = Modifier.size(20.dp))
    }
}
