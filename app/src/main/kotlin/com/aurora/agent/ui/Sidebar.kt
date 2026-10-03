package com.aurora.agent.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.agent.ChatViewModel
import com.aurora.agent.data.AppGraph
import com.aurora.agent.data.Period
import com.aurora.agent.data.Project
import com.aurora.agent.data.periodStart
import com.aurora.agent.model.ChatSummary
import com.aurora.agent.model.formatUsd
import com.aurora.agent.model.groupChats
import com.aurora.agent.session.SessionActivity
import com.aurora.agent.ui.chat.PulseDot
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** How many recent chats the sidebar lists before pointing to the full chat list. */
private const val RECENT_LIMIT = 60

/** A project's color, stable for its id; read at call time so a plugin theme re-tints it too. */
fun projectColor(id: String): Color {
    val palette = listOf(Aurora.Magenta, Aurora.Cyan, Aurora.Violet, Aurora.Peach, Aurora.Mint, Aurora.Amber)
    return palette[Math.floorMod(id.hashCode(), palette.size)]
}

/**
 * The side panel: new chat, search, projects, recent chats with what they're doing right now, and
 * Usage and Settings at the bottom.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AuroraDrawer(
    vm: ChatViewModel,
    drawerState: DrawerState,
    onClose: () -> Unit,
    /** "chats", "usage:chat", "connectors" or "settings". */
    onNavigate: (String) -> Unit,
    onEditProject: (project: Project, isNew: Boolean) -> Unit,
) {
    val chats by vm.chats.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val projects by vm.projects.collectAsStateWithLifecycle()
    val activity by vm.activity.collectAsStateWithLifecycle()
    val wsState by vm.workspaces.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val usageLog = remember { AppGraph.usage(context) }
    val usage by usageLog.records.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { usageLog.load() } }

    var query by rememberSaveable { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf<ChatSummary?>(null) }
    val project = projects.firstOrNull { it.id == state.projectId }
    val projectById = remember(projects) { projects.associateBy { it.id } }
    val folderNames = remember(wsState) { wsState.workspaces.associate { it.id to it.name } }
    val groups = remember(chats, query) {
        val searching = query.isNotBlank()
        groupChats(if (searching) chats else chats.sortedByDescending { it.updatedAt }.take(RECENT_LIMIT), query)
    }
    val today = remember(usage) {
        val start = periodStart(Period.DAY)
        val recs = usage.filter { it.time >= start }
        recs.sumOf { it.costUsd ?: 0.0 } to recs.size
    }
    val working = activity.values.count { it.running }
    val waiting = activity.values.count { it.awaitingApproval }

    val width = min(332.dp, (LocalConfiguration.current.screenWidthDp * 0.86f).dp)
    // The drawer stays composed while closed; its content (live pulses, lists) is only built while any
    // of it is on screen, so a closed sidebar costs no frames.
    val widthPx = with(LocalDensity.current) { width.toPx() }
    val visible by remember(drawerState, widthPx) {
        derivedStateOf {
            val off = drawerState.currentOffset
            drawerState.isOpen || drawerState.isAnimationRunning || drawerState.targetValue == DrawerValue.Open ||
                (!off.isNaN() && off > -widthPx + 0.5f)
        }
    }
    // Kept outside the visibility gate so the list stays where you left it between openings.
    val listState = rememberLazyListState()
    val panelShape = RoundedCornerShape(topEnd = 30.dp, bottomEnd = 30.dp)
    val open: (() -> Unit) -> Unit = { action ->
        action()
        onClose()
    }

    Column(
        Modifier
            .width(width)
            .fillMaxHeight()
            .clip(panelShape)
            .background(Aurora.Bg.copy(alpha = 0.93f), panelShape)
            .background(
                Brush.verticalGradient(
                    0f to Aurora.Magenta.copy(alpha = 0.16f),
                    0.22f to Aurora.Violet.copy(alpha = 0.07f),
                    0.6f to Color.Transparent,
                    1f to Aurora.Cyan.copy(alpha = 0.07f),
                ),
                panelShape,
            )
            .border(
                1.dp,
                Brush.verticalGradient(listOf(Aurora.Magenta.copy(alpha = 0.45f), Color.White.copy(alpha = 0.08f), Aurora.Cyan.copy(alpha = 0.3f))),
                panelShape,
            )
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        if (visible) {
            // ---- brand
            Row(
                Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp, top = 14.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AuroraOrb(Modifier.size(36.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Aurora", style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm))
                    val status = buildList {
                        if (waiting > 0) add("$waiting need you")
                        if (working > 0) add("$working working")
                    }.joinToString(" · ").ifEmpty { if (chats.size == 1) "1 chat" else "${chats.size} chats" }
                    Text(status, style = MaterialTheme.typography.labelSmall, color = if (waiting > 0) Aurora.Amber else Aurora.InkFaint)
                }
                Box(Modifier.size(42.dp).clip(CircleShape).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Close, "Close sidebar", tint = Aurora.InkDim, modifier = Modifier.size(20.dp))
                }
            }

            // ---- new chat
            Row(
                Modifier
                    .padding(horizontal = 14.dp)
                    .fillMaxWidth()
                    .glass(RoundedCornerShape(18.dp), tint = 0.5f, glow = Aurora.Magenta)
                    .clickable { open { vm.newChat() } }
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(30.dp).clip(CircleShape).background(Aurora.Accent), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Add, null, tint = Color.White, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("New chat", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                    project?.let {
                        Text("in ◆ ${it.name}", style = MaterialTheme.typography.labelSmall, color = projectColor(it.id), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            // ---- search
            SearchPill(query, { query = it }, Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 4.dp))

            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = listState,
                contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (query.isBlank()) {
                    item(key = "h-projects") {
                        SectionHeader("Projects", actionLabel = "New project", onAction = {
                            onEditProject(Project(id = vm.newProjectId(), name = "", workspaceId = state.workspaceId), true)
                        })
                    }
                    if (projects.isEmpty()) {
                        item(key = "p-empty") {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp, vertical = 2.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable { onEditProject(Project(id = vm.newProjectId(), name = "", workspaceId = state.workspaceId), true) }
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "Give a set of chats its own folder, system prompt, model and subagent rules.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Aurora.InkFaint,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Create", style = MaterialTheme.typography.labelMedium, color = Aurora.Cyan)
                            }
                        }
                    } else {
                        items(projects, key = { "p-" + it.id }) { p ->
                            val count = chats.count { it.projectId == p.id }
                            val folder = p.workspaceId?.let { folderNames[it] ?: "missing folder" } ?: "no folder"
                            val live = activity.values.any { a -> a.running && chats.any { it.id == a.chatId && it.projectId == p.id } }
                            ProjectItem(
                                project = p,
                                subtitle = "$folder · " + (if (count == 1) "1 chat" else "$count chats") + (p.model?.let { " · ${it.name}" } ?: ""),
                                selected = p.id == state.projectId,
                                live = live,
                                onClick = { open { vm.selectProject(p.id) } },
                                onEdit = { onEditProject(p, false) },
                            )
                        }
                        if (project != null) {
                            item(key = "p-leave") {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 4.dp, vertical = 2.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { open { vm.selectProject(null) } }
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(Icons.Default.Close, null, tint = Aurora.InkFaint, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(10.dp))
                                    Text("New chat without a project", style = MaterialTheme.typography.labelMedium, color = Aurora.InkDim)
                                }
                            }
                        }
                    }
                }

                if (groups.isEmpty()) {
                    item(key = "c-empty") {
                        Text(
                            if (query.isBlank()) "No chats yet. Start one above." else "No chats match \"${query.trim()}\".",
                            style = MaterialTheme.typography.bodySmall,
                            color = Aurora.InkFaint,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 16.dp),
                        )
                    }
                }
                groups.forEach { g ->
                    item(key = "g-" + g.label) { SectionHeader(g.label) }
                    items(g.chats, key = { "c-" + it.id }) { c ->
                        val p = c.projectId?.let { projectById[it] }
                        ChatItem(
                            chat = c,
                            current = c.id == state.chatId,
                            live = activity[c.id],
                            projectTint = p?.let { projectColor(it.id) },
                            projectName = p?.name,
                            onOpen = { open { vm.openChat(c.id) } },
                            onDelete = { confirmDelete = c },
                        )
                    }
                }
                if (query.isBlank() && chats.isNotEmpty()) {
                    item(key = "all") {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp, start = 4.dp, end = 4.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { onNavigate("chats") }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                if (chats.size > RECENT_LIMIT) "All ${chats.size} chats" else "Manage chats",
                                style = MaterialTheme.typography.labelLarge,
                                color = Aurora.Cyan,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(Icons.Default.KeyboardArrowRight, null, tint = Aurora.Cyan, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }

            // ---- bottom
            Box(
                Modifier
                    .padding(horizontal = 18.dp)
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(Brush.horizontalGradient(listOf(Color.Transparent, Color.White.copy(alpha = 0.14f), Color.Transparent))),
            )
            Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                NavItem(
                    icon = { UsageGlyph(Modifier.size(20.dp)) },
                    label = "Usage",
                    trailing = if (today.second > 0) "${formatUsd(today.first)} today" else "No requests today",
                    onClick = { onNavigate("usage:chat") },
                )
                val connectorHub = remember { AppGraph.connectors(context) }
                val connectors by connectorHub.store.state.collectAsStateWithLifecycle()
                NavItem(
                    icon = { com.aurora.agent.ui.connectors.PlugGlyph(Modifier.size(18.dp)) },
                    label = "Connectors",
                    trailing = connectors.installed.count { it.enabled }.let { n ->
                        if (n == 0) "Add GitHub, Drive, Notion…" else if (n == 1) "1 connected" else "$n connected"
                    },
                    onClick = { onNavigate("connectors") },
                )
                val pluginRegistry = remember { AppGraph.plugins(context) }
                val pluginState by pluginRegistry.plugins.collectAsStateWithLifecycle()
                val pluginGrace by pluginRegistry.bootGrace.collectAsStateWithLifecycle()
                NavItem(
                    icon = { PluginsGlyph(Modifier.size(20.dp)) },
                    label = "Plugins",
                    trailing = if (pluginGrace > 0) {
                        "starting in ${pluginGrace}s"
                    } else {
                        pluginState.count { it.enabled }.let { n ->
                            if (n == 0) "None yet" else if (n == 1) "1 enabled" else "$n enabled"
                        }
                    },
                    onClick = { onNavigate("plugins") },
                )
                NavItem(
                    icon = { Icon(Icons.Default.Settings, null, tint = Aurora.InkDim, modifier = Modifier.size(20.dp)) },
                    label = "Settings",
                    trailing = settings.selectedModel?.name,
                    onClick = { onNavigate("settings") },
                )
            }
        }
    }

    confirmDelete?.let { c ->
        val live = activity[c.id]
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete chat?") },
            text = {
                Text(
                    "\"${c.title.take(80)}\" and its artifacts will be removed." +
                        if (live?.running == true || (live?.backgroundJobs ?: 0) > 0) " It's still working; that work stops." else "",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteChat(c.id)
                    confirmDelete = null
                }) { Text("Delete", color = Aurora.Danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
            containerColor = Aurora.Panel,
            titleContentColor = Aurora.Ink,
            textContentColor = Aurora.InkDim,
        )
    }
}

@Composable
private fun SearchPill(value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .glass(RoundedCornerShape(50), tint = 0.4f)
            .padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Search, null, tint = Aurora.InkFaint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
            if (value.isEmpty()) Text("Search chats", style = MaterialTheme.typography.bodyMedium, color = Aurora.InkFaint)
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = Aurora.Ink),
                cursorBrush = SolidColor(Aurora.Magenta),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        AnimatedVisibility(visible = value.isNotEmpty()) {
            Box(Modifier.size(34.dp).clip(CircleShape).clickable { onChange("") }, contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Close, "Clear search", tint = Aurora.InkDim, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 2.dp, top = 12.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title.uppercase(),
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.2.sp, fontWeight = FontWeight.SemiBold),
            color = Aurora.InkFaint,
            modifier = Modifier.weight(1f),
        )
        if (onAction != null) {
            Box(Modifier.size(32.dp).clip(CircleShape).clickable(onClick = onAction), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Add, actionLabel, tint = Aurora.InkDim, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun ProjectItem(project: Project, subtitle: String, selected: Boolean, live: Boolean, onClick: () -> Unit, onEdit: () -> Unit) {
    val tint = projectColor(project.id)
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (selected) Modifier.glass(shape, tint = 0.5f, glow = tint) else Modifier.clip(shape))
            .clickable(onClick = onClick)
            .padding(start = 10.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(Brush.linearGradient(listOf(tint.copy(alpha = 0.55f), tint.copy(alpha = 0.18f)))),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                project.name.trim().firstOrNull()?.uppercase() ?: "◆",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                color = Color.White,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    project.name.ifBlank { "Untitled project" },
                    style = MaterialTheme.typography.bodyLarge,
                    color = Aurora.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (live) {
                    Spacer(Modifier.width(8.dp))
                    PulseDot(Aurora.Cyan, Modifier.size(7.dp))
                }
            }
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onEdit), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Edit, "Edit project", tint = Aurora.InkFaint, modifier = Modifier.size(17.dp))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatItem(
    chat: ChatSummary,
    current: Boolean,
    live: SessionActivity?,
    projectTint: Color?,
    projectName: String?,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    val statusColor = when {
        live?.awaitingApproval == true -> Aurora.Amber
        live?.running == true -> Aurora.Cyan
        live != null && live.backgroundJobs > 0 -> Aurora.Violet
        else -> null
    }
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .then(if (current) Modifier.glass(shape, tint = 0.55f, glow = Aurora.Magenta) else Modifier.clip(shape))
                .combinedClickable(onClick = onOpen, onLongClick = { menu = true })
                .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(14.dp), contentAlignment = Alignment.CenterStart) {
                when {
                    statusColor != null -> PulseDot(statusColor, Modifier.size(8.dp))
                    projectTint != null -> Box(Modifier.size(7.dp).rotate(45f).background(projectTint.copy(alpha = 0.8f), RoundedCornerShape(1.5.dp)))
                }
            }
            Spacer(Modifier.width(6.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    chat.title.ifBlank { "New chat" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (current) Aurora.Ink else Aurora.Ink.copy(alpha = 0.88f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val sub = when {
                    live?.awaitingApproval == true -> "Needs your approval or answer"
                    live?.running == true -> live.status ?: "Working…"
                    live != null && live.backgroundJobs > 0 -> if (live.backgroundJobs == 1) "1 background job" else "${live.backgroundJobs} background jobs"
                    else -> null
                }
                if (sub != null) {
                    Text(sub, style = MaterialTheme.typography.labelSmall, color = statusColor ?: Aurora.InkFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else if (projectName != null) {
                    Text(projectName, style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(shortTime(chat.updatedAt), style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Aurora.Panel) {
            DropdownMenuItem(
                text = { Text("Open", color = Aurora.Ink) },
                onClick = {
                    menu = false
                    onOpen()
                },
            )
            DropdownMenuItem(
                text = { Text("Delete", color = Aurora.Danger) },
                leadingIcon = { Icon(Icons.Default.Delete, null, tint = Aurora.Danger, modifier = Modifier.size(18.dp)) },
                onClick = {
                    menu = false
                    onDelete()
                },
            )
        }
    }
}

@Composable
private fun NavItem(icon: @Composable () -> Unit, label: String, trailing: String?, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) { icon() }
        Spacer(Modifier.width(14.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink)
        Spacer(Modifier.width(10.dp))
        Text(
            trailing.orEmpty(),
            style = MaterialTheme.typography.labelSmall,
            color = Aurora.InkFaint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
        )
    }
}

/** The app mark: a soft conic swirl of the aurora colors. */
@Composable
private fun AuroraOrb(modifier: Modifier = Modifier) {
    Box(
        modifier
            .clip(CircleShape)
            .background(Brush.sweepGradient(listOf(Aurora.Magenta, Aurora.Violet, Aurora.Cyan, Aurora.Mint, Aurora.Peach, Aurora.Magenta))),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.9f), Aurora.Bg.copy(alpha = 0.0f)))),
        )
    }
}

/** A tile with two blocks, since the core icon set has no puzzle icon. */
@Composable
private fun PluginsGlyph(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawRoundRect(Aurora.InkDim, topLeft = Offset(w * 0.1f, h * 0.1f), size = Size(w * 0.8f, h * 0.8f), cornerRadius = CornerRadius(w * 0.2f))
        drawCircle(Aurora.Magenta, radius = w * 0.12f, center = Offset(w * 0.36f, h * 0.36f))
        drawCircle(Aurora.Cyan, radius = w * 0.12f, center = Offset(w * 0.64f, h * 0.64f))
    }
}

/** Three rising bars, since the core icon set has no chart icon. */
@Composable
private fun UsageGlyph(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val bar = w / 5f
        val heights = listOf(0.45f, 0.7f, 1f)
        val colors = listOf(Aurora.InkDim, Aurora.InkDim, Aurora.Magenta)
        heights.forEachIndexed { i, f ->
            val x = bar * (i * 2f) * 0.85f + bar * 0.3f
            val bh = h * 0.8f * f
            drawRoundRect(colors[i], topLeft = Offset(x, h * 0.9f - bh), size = Size(bar, bh), cornerRadius = CornerRadius(bar / 2f))
        }
    }
}

private fun shortTime(t: Long, now: Long = System.currentTimeMillis()): String {
    val c = Calendar.getInstance().apply { timeInMillis = now }
    val then = Calendar.getInstance().apply { timeInMillis = t }
    val sameDay = c.get(Calendar.YEAR) == then.get(Calendar.YEAR) && c.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    val pattern = when {
        sameDay -> "HH:mm"
        now - t < 6L * 86_400_000L -> "EEE"
        c.get(Calendar.YEAR) == then.get(Calendar.YEAR) -> "d MMM"
        else -> "d MMM yy"
    }
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(t))
}
