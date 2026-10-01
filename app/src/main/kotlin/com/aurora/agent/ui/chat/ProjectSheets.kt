package com.aurora.agent.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import com.aurora.agent.data.ModelListState
import com.aurora.agent.data.Project
import com.aurora.agent.data.Settings
import com.aurora.agent.data.WorkspaceState
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass

/** Projects to start a chat in, plus "no project", with a way to create and edit them. */
@Composable
fun ProjectSheet(
    projects: List<Project>,
    currentId: String?,
    workspaces: WorkspaceState,
    settings: Settings,
    onSelect: (String?) -> Unit,
    onEdit: (Project) -> Unit,
    onNew: () -> Unit,
    onDismiss: () -> Unit,
) {
    AuroraSheet(onDismiss = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Projects", style = MaterialTheme.typography.titleLarge, color = Aurora.Ink, modifier = Modifier.padding(start = 4.dp))
            Text(
                "A project keeps its folder, system prompt, instructions, model and subagent rules together. " +
                    "Picking one starts a new chat in it; running chats keep going.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
                modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
            )
            ProjectRow(
                title = "No project",
                subtitle = "Plain chat with the app's settings",
                selected = currentId == null,
                onClick = { onSelect(null) },
                onEdit = null,
            )
            projects.forEach { p ->
                val folder = p.workspaceId?.let { id -> workspaces.workspaces.firstOrNull { it.id == id }?.name } ?: "no folder"
                ProjectRow(
                    title = p.name,
                    subtitle = "$folder · ${p.promptLabel(settings)}" + (p.model?.let { " · ${it.name}" } ?: ""),
                    selected = p.id == currentId,
                    onClick = { onSelect(p.id) },
                    onEdit = { onEdit(p) },
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .glass(RoundedCornerShape(16.dp), tint = 0.35f, glow = Aurora.Cyan)
                    .clickable(onClick = onNew)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Add, null, tint = Aurora.Cyan, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
                Text("New project", style = MaterialTheme.typography.titleMedium, color = Aurora.Cyan)
            }
            Spacer(Modifier.size(12.dp))
        }
    }
}

@Composable
private fun ProjectRow(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit, onEdit: (() -> Unit)?) {
    Row(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(16.dp), tint = 0.55f, glow = if (selected) Aurora.Magenta else null)
            .clickable(onClick = onClick)
            .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (onEdit != null) {
            Box(Modifier.size(42.dp).clip(CircleShape).clickable(onClick = onEdit), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Edit, "Edit project", tint = Aurora.InkDim, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/**
 * Creates or edits a project: name, folder, system prompt (the app's, a saved one, or its own),
 * instructions, default model, and subagent rules.
 */
@Composable
fun ProjectEditor(
    initial: Project,
    isNew: Boolean,
    settings: Settings,
    workspaces: WorkspaceState,
    lists: Map<String, ModelListState>,
    onRefreshModels: (String) -> Unit,
    onSave: (Project) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var p by remember(initial.id) { mutableStateOf(initial) }
    var folderMenu by remember { mutableStateOf(false) }
    var promptMenu by remember { mutableStateOf(false) }
    var subMenu by remember { mutableStateOf(false) }
    var pickModel by remember { mutableStateOf(false) }
    var pickSubModel by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    // "app" = active prompt, "saved" = promptId, "custom" = customPrompt
    var promptMode by remember(initial.id) {
        mutableStateOf(if (initial.customPrompt.isNotBlank()) "custom" else if (initial.promptId != null) "saved" else "app")
    }

    AuroraSheet(onDismiss = onDismiss, heightFraction = 0.94f) {
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(if (isNew) "New project" else "Edit project", style = MaterialTheme.typography.titleLarge, color = Aurora.Ink)
            Field("Name", p.name, singleLine = true) { p = p.copy(name = it) }

            Box {
                val folder = p.workspaceId?.let { id -> workspaces.workspaces.firstOrNull { it.id == id }?.name }
                Choice("Folder", folder ?: "None (plain chat)", "Add folders from the folder chip in the chat header.") { folderMenu = true }
                DropdownMenu(expanded = folderMenu, onDismissRequest = { folderMenu = false }) {
                    DropdownMenuItem(text = { Text("None (plain chat)") }, onClick = {
                        p = p.copy(workspaceId = null)
                        folderMenu = false
                    })
                    workspaces.workspaces.forEach { ws ->
                        DropdownMenuItem(text = { Text(ws.name + " · " + ws.mode.label) }, onClick = {
                            p = p.copy(workspaceId = ws.id)
                            folderMenu = false
                        })
                    }
                }
            }

            Box {
                val label = when (promptMode) {
                    "custom" -> "Written for this project"
                    "saved" -> settings.prompts.firstOrNull { it.id == p.promptId }?.name ?: "Saved prompt"
                    else -> "The app's active prompt (${settings.activePrompt.name})"
                }
                Choice("System prompt", label, null) { promptMenu = true }
                DropdownMenu(expanded = promptMenu, onDismissRequest = { promptMenu = false }) {
                    DropdownMenuItem(text = { Text("The app's active prompt") }, onClick = {
                        promptMode = "app"
                        p = p.copy(promptId = null, customPrompt = "")
                        promptMenu = false
                    })
                    settings.prompts.forEach { sp ->
                        DropdownMenuItem(text = { Text(sp.name) }, onClick = {
                            promptMode = "saved"
                            p = p.copy(promptId = sp.id, customPrompt = "")
                            promptMenu = false
                        })
                    }
                    DropdownMenuItem(text = { Text("Write one for this project…", color = Aurora.Cyan) }, onClick = {
                        promptMode = "custom"
                        p = p.copy(promptId = null, customPrompt = p.customPrompt.ifBlank { p.basePrompt(settings) })
                        promptMenu = false
                    })
                }
            }
            if (promptMode == "custom") {
                Field("Project system prompt", p.customPrompt, minHeight = 140) { p = p.copy(customPrompt = it) }
            }

            Field(
                "Project instructions",
                p.instructions,
                minHeight = 110,
                help = "Added after the system prompt in every chat of this project: conventions, goals, things to avoid.",
            ) { p = p.copy(instructions = it) }

            Choice(
                "Default model",
                p.model?.name ?: "The app's current model",
                "New chats in this project start with it. You can still switch per chat.",
                onReset = if (p.model != null) ({ p = p.copy(model = null) }) else null,
            ) { pickModel = true }

            Text("Subagents", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, modifier = Modifier.padding(top = 6.dp))
            Box {
                val label = when (p.subagentsEnabled) {
                    null -> "Follow Settings (" + (if (settings.subagentsEnabled) "on" else "off") + ")"
                    true -> "On"
                    false -> "Off"
                }
                Choice("Allowed", label, null) { subMenu = true }
                DropdownMenu(expanded = subMenu, onDismissRequest = { subMenu = false }) {
                    DropdownMenuItem(text = { Text("Follow Settings") }, onClick = {
                        p = p.copy(subagentsEnabled = null)
                        subMenu = false
                    })
                    DropdownMenuItem(text = { Text("On") }, onClick = {
                        p = p.copy(subagentsEnabled = true)
                        subMenu = false
                    })
                    DropdownMenuItem(text = { Text("Off") }, onClick = {
                        p = p.copy(subagentsEnabled = false)
                        subMenu = false
                    })
                }
            }
            Choice(
                "Subagent model",
                p.subagentModel?.name ?: (settings.subagentModel?.name?.let { "Settings default ($it)" } ?: "Same as the chat"),
                null,
                onReset = if (p.subagentModel != null) ({ p = p.copy(subagentModel = null) }) else null,
            ) { pickSubModel = true }
            Field(
                "Subagent rules",
                p.subagentInstructions,
                minHeight = 90,
                help = "Added to every subagent's prompt in this project, e.g. \"Never touch the tests folder\".",
            ) { p = p.copy(subagentInstructions = it) }
            Spacer(Modifier.size(4.dp))
        }
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!isNew) {
                PillButton("Delete", { confirmDelete = true }, filled = false, color = Aurora.Danger)
                Spacer(Modifier.weight(1f))
            }
            PillButton("Cancel", onDismiss, filled = false)
            PillButton("Save", { onSave(p.copy(name = p.name.trim().ifBlank { "Untitled project" })) })
        }
    }

    if (pickModel) {
        ModelPickerSheet(
            settings = settings, lists = lists, current = p.model,
            onSelect = {
                p = p.copy(model = it)
                pickModel = false
            },
            onRefresh = onRefreshModels, onOpenSettings = { pickModel = false }, onDismiss = { pickModel = false },
        )
    }
    if (pickSubModel) {
        ModelPickerSheet(
            settings = settings, lists = lists, current = p.subagentModel,
            onSelect = {
                p = p.copy(subagentModel = it)
                pickSubModel = false
            },
            onRefresh = onRefreshModels, onOpenSettings = { pickSubModel = false }, onDismiss = { pickSubModel = false },
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = Color(0xFF140C28),
            titleContentColor = Aurora.Ink,
            textContentColor = Aurora.InkDim,
            title = { Text("Delete \"${p.name}\"?") },
            text = { Text("Its chats stay and keep their folder; they just use the app's settings from now on.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) { Text("Delete", color = Aurora.Danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel", color = Aurora.InkDim) } },
        )
    }
}

@Composable
private fun Field(label: String, value: String, singleLine: Boolean = false, minHeight: Int = 0, help: String? = null, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        supportingText = if (help != null) {
            { Text(help, color = Aurora.InkFaint) }
        } else {
            null
        },
        singleLine = singleLine,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Aurora.Ink),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Aurora.Magenta,
            unfocusedBorderColor = Aurora.InkFaint.copy(alpha = 0.5f),
            focusedLabelColor = Aurora.Magenta,
            unfocusedLabelColor = Aurora.InkDim,
            cursorColor = Aurora.Magenta,
        ),
        modifier = Modifier.fillMaxWidth().heightIn(min = minHeight.dp),
    )
}

@Composable
private fun Choice(title: String, value: String, hint: String?, onReset: (() -> Unit)? = null, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(14.dp), tint = 0.4f)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = Aurora.InkDim)
            Text(value, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            hint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint) }
        }
        if (onReset != null) {
            Text(
                "Reset",
                style = MaterialTheme.typography.labelMedium,
                color = Aurora.Cyan,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onReset).padding(8.dp),
            )
        }
    }
}

/** A blank project to start the editor with. */
fun blankProject(id: String, workspaceId: String?, model: ModelInfo?): Project =
    Project(id = id, name = "", workspaceId = workspaceId, model = model)
