package com.aurora.agent.ui.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.agent.ChatViewModel
import com.aurora.agent.data.Settings
import com.aurora.agent.model.AttachCheck
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ChatUiState
import com.aurora.agent.model.DemoModels
import com.aurora.agent.model.ErrorBlock
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.Providers
import com.aurora.agent.model.Role
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.Usage
import com.aurora.agent.model.Workspace
import com.aurora.agent.model.formatTokens
import com.aurora.agent.model.formatUsd
import com.aurora.agent.model.checkAttachment
import com.aurora.agent.session.SessionActivity
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.launch

// ------------------------------------------------------------------ list rows

private sealed interface ListRow {
    val key: String
}

private data class UserRow(val msg: ChatMessage) : ListRow {
    override val key: String get() = "u-${msg.id}"
}

private data class ThinkingRow(val block: ThinkingBlock) : ListRow {
    override val key: String get() = "t-${block.id}"
}

private data class TextRow(val block: TextBlock) : ListRow {
    override val key: String get() = "x-${block.id}"
}

private data class ToolsRow(val blocks: List<ToolBlock>) : ListRow {
    override val key: String get() = "g-${blocks.first().id}"
}

private data class ErrorRow(val block: ErrorBlock) : ListRow {
    override val key: String get() = "e-${block.id}"
}

private data class UsageRow(val messageId: String, val usage: Usage) : ListRow {
    override val key: String get() = "n-$messageId"
}

/** A message from the app to the model with no user text (a background job finished). */
private data class NoteRow(val msg: ChatMessage) : ListRow {
    override val key: String get() = "o-${msg.id}"
}

/** "[Note from Aurora: background job job1 (...) finished: ✓ pytest]" -> "background job job1 (...) finished: ✓ pytest". */
private fun noteText(note: String): String =
    note.lineSequence().map { it.trim().removePrefix("[Note from Aurora:").removeSuffix("]").trim() }
        .filter { it.isNotEmpty() }.joinToString("\n")

/** Flattens messages into one row per block so long answers scroll smoothly. */
private fun buildRows(messages: List<ChatMessage>): List<ListRow> {
    val rows = mutableListOf<ListRow>()
    for (m in messages) {
        if (m.role == Role.USER) {
            if (m.text.isBlank() && m.attachments.isEmpty()) {
                if (m.note != null) rows += NoteRow(m)
            } else {
                rows += UserRow(m)
            }
            continue
        }
        val blocks = m.blocks
        var i = 0
        while (i < blocks.size) {
            when (val b = blocks[i]) {
                is ThinkingBlock -> {
                    rows += ThinkingRow(b)
                    i++
                }
                is TextBlock -> {
                    rows += TextRow(b)
                    i++
                }
                is ErrorBlock -> {
                    rows += ErrorRow(b)
                    i++
                }
                is ToolBlock -> {
                    val group = mutableListOf(b)
                    var j = i + 1
                    while (j < blocks.size) {
                        val n = blocks[j]
                        if (n is ToolBlock && n.batch == b.batch) {
                            group += n
                            j++
                        } else {
                            break
                        }
                    }
                    rows += ToolsRow(group)
                    i = j
                }
            }
        }
        m.usage?.let { rows += UsageRow(m.id, it) }
    }
    return rows
}

// ------------------------------------------------------------------ screen

@Composable
fun ChatScreen(
    vm: ChatViewModel,
    onOpenSettings: () -> Unit,
    onOpenChats: () -> Unit,
    onOpenActivity: (String) -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val lists by vm.modelLists.collectAsStateWithLifecycle()
    val wsState by vm.workspaces.collectAsStateWithLifecycle()
    val demoMode by vm.demoMode.collectAsStateWithLifecycle()
    val activity by vm.activity.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Each chat keeps its own unsent text while you switch between them.
    var draft by remember(state.chatId) { mutableStateOf(vm.drafts[state.chatId].orEmpty()) }
    val setDraft: (String) -> Unit = {
        draft = it
        if (it.isEmpty()) vm.drafts.remove(state.chatId) else vm.drafts.put(state.chatId, it)
        Unit
    }
    var showPicker by remember { mutableStateOf(false) }
    var showWorkspaces by remember { mutableStateOf(false) }
    val model = state.modelOverride ?: settings.selectedModel
    val actions = remember(vm) {
        ToolActions(
            onDecision = vm::decide,
            onUndo = vm::undo,
            onControl = vm::control,
            onStopJob = vm::stopJob,
            onOpenAgent = vm::openChat,
        )
    }
    val workspace = wsState.workspaces.firstOrNull { it.id == state.workspaceId }
    val mode = workspace?.mode ?: demoMode
    val isDemo = model?.providerId == Providers.DEMO.id

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        vm.addAttachments(uris.map { attachmentFromUri(context, it) })
    }

    val blocked = state.draftAttachments.any { checkAttachment(it, model) is AttachCheck.Blocked }
    val canSend = model != null && (draft.isNotBlank() || state.draftAttachments.isNotEmpty()) && !blocked

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        Header(
            workspace = workspace,
            running = state.running,
            onWorkspace = { showWorkspaces = true },
            onChats = onOpenChats,
            onNewChat = { vm.newChat() },
            onOpenSettings = onOpenSettings,
        )

        state.parentChatId?.let { parent ->
            SubagentBar(model = model, onBack = { vm.openChat(parent) })
        }

        Box(Modifier.weight(1f)) {
            if (state.messages.isEmpty()) {
                EmptyState(
                    settings = settings,
                    workspace = workspace,
                    onPickWorkspace = { showWorkspaces = true },
                    onPick = { vm.send(it) },
                    onOpenSettings = onOpenSettings,
                    onUseDemo = { vm.selectModel(DemoModels.list.first()) },
                    onChooseModel = { showPicker = true },
                )
            } else {
                MessageList(state, actions, onRetry = vm::retryLast)
            }
        }

        ActivityBanner(
            activity = activity,
            currentId = state.chatId,
            titles = chatsTitles(vm),
            onOpen = vm::openChat,
            onOpenChats = onOpenChats,
        )

        state.retryStatus?.let { RetryLine(it) }

        QueuePanel(
            queue = state.queue,
            onEdit = { id -> vm.takeQueuedForEdit(id)?.let { setDraft(it) } },
            onCancel = vm::cancelQueued,
            modifier = Modifier.padding(bottom = 8.dp),
        )

        ComposerToolbar(
            model = model,
            settings = settings,
            mode = mode,
            showMode = workspace != null || isDemo,
            running = state.running,
            onModel = { showPicker = true },
            onMode = vm::setMode,
            onEmergencyStop = vm::emergencyStop,
            onPrompt = vm::setActivePrompt,
            onEditPrompts = onOpenSettings,
        )

        InputBar(
            value = draft,
            onValueChange = setDraft,
            attachments = state.draftAttachments,
            model = model,
            running = state.running,
            canSend = canSend,
            onAttach = { filePicker.launch(arrayOf("*/*")) },
            onRemoveAttachment = vm::removeAttachment,
            onSend = {
                vm.send(draft)
                setDraft("")
            },
            onStop = vm::stop,
            modifier = Modifier.padding(bottom = 10.dp),
        )
    }

    if (showWorkspaces) {
        WorkspaceSheet(
            state = wsState,
            currentId = state.workspaceId,
            running = false,
            onSelect = { id ->
                vm.selectWorkspace(id)
                showWorkspaces = false
            },
            onAdd = { uri -> vm.addWorkspace(uri) },
            onRemove = vm::removeWorkspace,
            onActivity = { id ->
                showWorkspaces = false
                onOpenActivity(id)
            },
            onDismiss = { showWorkspaces = false },
        )
    }

    if (showPicker) {
        ModelPickerSheet(
            settings = settings,
            lists = lists,
            current = model,
            onSelect = {
                vm.selectModel(it)
                showPicker = false
            },
            onRefresh = vm::refreshModels,
            onOpenSettings = {
                showPicker = false
                onOpenSettings()
            },
            onDismiss = { showPicker = false },
        )
    }
}

@Composable
private fun Header(
    workspace: Workspace?,
    running: Boolean,
    onWorkspace: () -> Unit,
    onChats: () -> Unit,
    onNewChat: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 4.dp, top = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(42.dp).clip(CircleShape).clickable(onClick = onChats), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Menu, "Chat history", tint = Aurora.Ink, modifier = Modifier.size(22.dp))
        }
        Text("Aurora", style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm))
        Spacer(Modifier.width(10.dp))
        Row(
            Modifier
                .weight(1f, fill = false)
                .glass(RoundedCornerShape(50), tint = 0.45f, glow = if (workspace != null) Aurora.Mint else null)
                .clickable(onClick = onWorkspace)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StaticDot(if (workspace != null) Aurora.Mint else Aurora.InkFaint, Modifier.size(7.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                workspace?.name ?: "No folder",
                style = MaterialTheme.typography.labelMedium,
                color = if (workspace != null) Aurora.Ink else Aurora.InkDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(Icons.Default.KeyboardArrowDown, null, tint = Aurora.InkFaint, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.weight(0.01f))
        Box(Modifier.size(42.dp).clip(CircleShape).clickable(onClick = onOpenSettings), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Settings, "Settings", tint = Aurora.Ink, modifier = Modifier.size(22.dp))
        }
        Box(Modifier.size(42.dp).clip(CircleShape).clickable(onClick = onNewChat), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Add, "New chat", tint = Aurora.Ink, modifier = Modifier.size(24.dp))
        }
    }
}

private fun modeColor(m: PermissionMode): Color = when (m) {
    PermissionMode.READ_ONLY -> Aurora.Cyan
    PermissionMode.ASK -> Aurora.Amber
    PermissionMode.AUTO_EDIT -> Aurora.Violet
    PermissionMode.FULL_AUTO -> Aurora.Danger
}

@Composable
private fun ToolbarChip(
    label: String,
    dot: Color,
    onClick: () -> Unit,
    glow: Color? = null,
    maxWidth: Int = 170,
) {
    Row(
        Modifier
            .glass(RoundedCornerShape(50), tint = 0.6f, glow = glow)
            .clickable(onClick = onClick)
            .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(dot, CircleShape))
        Spacer(Modifier.width(8.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = Aurora.Ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = maxWidth.dp),
        )
        Icon(Icons.Default.KeyboardArrowDown, null, tint = Aurora.InkFaint, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun ComposerToolbar(
    model: ModelInfo?,
    settings: Settings,
    mode: PermissionMode,
    showMode: Boolean,
    running: Boolean,
    onModel: () -> Unit,
    onMode: (PermissionMode) -> Unit,
    onEmergencyStop: () -> Unit,
    onPrompt: (String) -> Unit,
    onEditPrompts: () -> Unit,
) {
    var modeMenu by remember { mutableStateOf(false) }
    var promptMenu by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToolbarChip(
            label = model?.name ?: "Choose model",
            dot = if (model == null) Aurora.Amber else Aurora.Magenta,
            onClick = onModel,
            glow = if (model == null) Aurora.Amber else null,
        )

        Box {
            ToolbarChip(label = settings.activePrompt.name, dot = Aurora.Cyan, onClick = { promptMenu = true }, maxWidth = 120)
            DropdownMenu(expanded = promptMenu, onDismissRequest = { promptMenu = false }) {
                settings.prompts.forEach { p ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    p.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (p.id == settings.activePromptId) Aurora.Magenta else Aurora.Ink,
                                )
                                Text(
                                    p.text.lineSequence().firstOrNull().orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Aurora.InkDim,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        },
                        onClick = {
                            onPrompt(p.id)
                            promptMenu = false
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Edit system prompts…", color = Aurora.Cyan) },
                    onClick = {
                        promptMenu = false
                        onEditPrompts()
                    },
                )
            }
        }

        if (showMode) Box {
            ToolbarChip(label = mode.label, dot = modeColor(mode), onClick = { modeMenu = true }, glow = modeColor(mode))
            DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                if (running) {
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text("Emergency stop", style = MaterialTheme.typography.titleMedium, color = Aurora.Danger)
                                Text("Stop now and switch to Read-only", style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
                            }
                        },
                        onClick = {
                            onEmergencyStop()
                            modeMenu = false
                        },
                    )
                }
                PermissionMode.entries.forEach { m ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(m.label, style = MaterialTheme.typography.titleMedium, color = modeColor(m))
                                Text(m.blurb, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
                            }
                        },
                        onClick = {
                            onMode(m)
                            modeMenu = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyState(
    settings: Settings,
    workspace: Workspace?,
    onPickWorkspace: () -> Unit,
    onPick: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onUseDemo: () -> Unit,
    onChooseModel: () -> Unit,
) {
    val model = settings.selectedModel
    val hasRealProvider = Providers.all.any { settings.isConfigured(it) }
    Column(
        Modifier.fillMaxSize().padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("What shall we build?", style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm))
        Spacer(Modifier.size(10.dp))
        when {
            !hasRealProvider && model == null -> {
                Text(
                    "Add an API key to talk to a real model. Keys are encrypted with the Android Keystore " +
                        "and only ever sent to the provider they belong to.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Aurora.InkDim,
                )
                Spacer(Modifier.size(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton("Add API key", onOpenSettings)
                    PillButton("Try offline demo", onUseDemo, filled = false)
                }
            }
            model == null -> {
                Text("Pick a model to start.", style = MaterialTheme.typography.bodyMedium, color = Aurora.InkDim)
                Spacer(Modifier.size(18.dp))
                PillButton("Choose model", onChooseModel)
            }
            else -> {
                Text(
                    "${model.name} · prompt: ${settings.activePrompt.name}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Aurora.InkDim,
                )
                Spacer(Modifier.size(6.dp))
                Text(
                    if (workspace != null) {
                        "Working in \"${workspace.name}\". ${workspace.mode.label} mode: ${workspace.mode.blurb.lowercase()}"
                    } else {
                        "No folder attached, so the model can't see your files."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Aurora.InkFaint,
                )
                if (workspace == null && model.providerId != Providers.DEMO.id) {
                    Spacer(Modifier.size(10.dp))
                    PillButton("Attach a folder", onPickWorkspace, filled = false)
                }
                Spacer(Modifier.size(20.dp))
                val suggestions = when {
                    model.providerId == Providers.DEMO.id ->
                        listOf("Find and fix a bug in the main file", "Summarise my notes and list the TODOs")
                    workspace != null -> listOf(
                        "Give me an overview of this folder",
                        "Find TODOs and list them by file",
                        "Look for bugs in the main source file",
                    )
                    else -> listOf(
                        "Explain how HTTPS keeps my data safe",
                        "Write a Kotlin function that reverses the words in a sentence",
                        "Help me plan a productive week",
                    )
                }
                suggestions.forEach { s ->
                    Text(
                        s,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Aurora.Ink,
                        modifier = Modifier
                            .padding(bottom = 8.dp)
                            .glass(RoundedCornerShape(50), tint = 0.55f)
                            .clickable { onPick(s) }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageList(state: ChatUiState, actions: ToolActions, onRetry: () -> Unit) {
    val rows = remember(state.messages) { buildRows(state.messages) }
    // Only the newest error card, on a reply that is the last thing in the chat, can be retried.
    val retryableId = remember(state.messages, state.running) {
        val last = state.messages.lastOrNull()
        if (state.running || last == null || last.role != Role.ASSISTANT) null
        else last.blocks.lastOrNull { it is ErrorBlock }?.id
    }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    // Follow the stream until the user drags upward; resume once they're back at the bottom.
    var follow by remember { mutableStateOf(true) }
    val atBottom by remember { derivedStateOf { !listState.canScrollForward } }
    val dragWatcher = remember(listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f && listState.canScrollBackward) {
                    follow = false
                }
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(atBottom) {
        if (atBottom) follow = true
    }
    LaunchedEffect(state.revision, follow) {
        if (follow && rows.isNotEmpty()) listState.scrollBy(1_000_000f)
    }

    Box(Modifier.fillMaxSize().nestedScroll(dragWatcher)) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(rows, key = { it.key }) { row ->
                when (row) {
                    is UserRow -> UserBubble(row.msg)
                    is ThinkingRow -> ThinkingBlockView(row.block)
                    is TextRow -> Box(
                        Modifier
                            .fillMaxWidth()
                            .glass(RoundedCornerShape(20.dp), tint = 0.6f)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                    ) { RichText(row.block.text) }
                    is ToolsRow -> ToolGroup(row.blocks, actions)
                    is ErrorRow -> ErrorCard(row.block.message, onRetry = if (row.block.id == retryableId) onRetry else null)
                    is UsageRow -> UsageLine(row.usage)
                    is NoteRow -> NoteLine(noteText(row.msg.note.orEmpty()))
                }
            }
        }

        AnimatedVisibility(
            visible = !follow && !atBottom,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 12.dp),
        ) {
            Box(
                Modifier
                    .size(42.dp)
                    .glass(CircleShape, tint = 0.85f)
                    .clickable {
                        follow = true
                        scope.launch { listState.scrollBy(1_000_000f) }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.KeyboardArrowDown, "Jump to latest", tint = Aurora.Ink)
            }
        }
    }
}

/** "18.4K in · 96% cached · 812 out" under each reply, so cache hits are visible. */
@Composable
private fun UsageLine(u: Usage) {
    val pct = u.cachedPercent
    val color = when {
        u.cached == 0 -> Aurora.InkFaint
        pct >= 70 -> Aurora.Mint
        else -> Aurora.Amber
    }
    val parts = buildList {
        add("${formatTokens(u.input)} in")
        if (u.cached > 0) add("$pct% cached")
        if (u.cacheWrite > 0) add("${formatTokens(u.cacheWrite)} cache write")
        add("${formatTokens(u.output)} out")
        u.cost?.let { add((if (u.costEstimated) "≈" else "") + formatUsd(it)) }
    }
    Text(
        parts.joinToString(" · "),
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = Modifier.fillMaxWidth().padding(end = 6.dp),
        textAlign = TextAlign.End,
    )
}

@Composable
private fun ErrorCard(message: String, onRetry: (() -> Unit)?) {
    Column(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(16.dp), tint = 0.7f, glow = Aurora.Danger)
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(Icons.Default.Warning, null, tint = Aurora.Danger, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(message, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink)
        }
        if (onRetry != null) {
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.End) {
                PillButton("Retry", onRetry, filled = false, color = Aurora.Amber)
            }
        }
    }
}

/** A quiet line for app-to-model notes, e.g. a background job finishing and waking the agent. */
@Composable
private fun NoteLine(text: String) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StaticDot(Aurora.Violet, Modifier.size(6.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = Aurora.InkDim,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** "Rate limited · retrying in 5s (1/3)" while a failed request waits for its next attempt. */
@Composable
private fun RetryLine(text: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .glass(RoundedCornerShape(50), tint = 0.55f, glow = Aurora.Amber)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PulseDot(Aurora.Amber)
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = Aurora.Amber, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Shown in a subagent's chat: which model it runs on, and the way back to the chat that started it. */
@Composable
private fun SubagentBar(model: ModelInfo?, onBack: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .glass(RoundedCornerShape(14.dp), tint = 0.5f, glow = Aurora.Magenta)
            .clickable(onClick = onBack)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("↳", style = MaterialTheme.typography.titleMedium, color = Aurora.Magenta)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("Subagent chat", style = MaterialTheme.typography.labelMedium, color = Aurora.Ink)
            Text(
                (model?.name ?: "No model") + " · its final reply goes back to the lead agent",
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.InkDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text("Back to lead", style = MaterialTheme.typography.labelMedium, color = Aurora.Magenta)
    }
}

@Composable
private fun chatsTitles(vm: ChatViewModel): Map<String, String> {
    val chats by vm.chats.collectAsStateWithLifecycle()
    return remember(chats) { chats.associate { it.id to it.title } }
}

/**
 * What other chats are doing: one that waits for approval gets a prominent banner with a way to
 * jump there; chats that are just working show as a small pill.
 */
@Composable
private fun ActivityBanner(
    activity: Map<String, SessionActivity>,
    currentId: String,
    titles: Map<String, String>,
    onOpen: (String) -> Unit,
    onOpenChats: () -> Unit,
) {
    val others = activity.values.filter { it.chatId != currentId }
    if (others.isEmpty()) return
    val waiting = others.firstOrNull { it.awaitingApproval }
    if (waiting != null) {
        val who = when {
            waiting.isSubagent && waiting.parentChatId == currentId -> "A subagent of this chat"
            waiting.isSubagent -> "A subagent"
            else -> "\"" + (titles[waiting.chatId] ?: "Another chat").take(40) + "\""
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .glass(RoundedCornerShape(16.dp), tint = 0.65f, glow = Aurora.Amber)
                .clickable { onOpen(waiting.chatId) }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PulseDot(Aurora.Amber)
            Spacer(Modifier.width(10.dp))
            Text(
                "$who needs your approval",
                style = MaterialTheme.typography.labelMedium,
                color = Aurora.Ink,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text("Open", style = MaterialTheme.typography.labelMedium, color = Aurora.Amber)
        }
        return
    }
    val working = others.count { it.running }
    val jobs = others.sumOf { it.backgroundJobs }
    val label = buildList {
        if (working > 0) add(if (working == 1) "1 other chat working" else "$working other chats working")
        if (jobs > 0) add(if (jobs == 1) "1 background job" else "$jobs background jobs")
    }.joinToString(" · ")
    if (label.isEmpty()) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), horizontalArrangement = Arrangement.Center) {
        Row(
            Modifier
                .glass(RoundedCornerShape(50), tint = 0.5f)
                .clickable(onClick = onOpenChats)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PulseDot(Aurora.Cyan)
            Spacer(Modifier.width(8.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, color = Aurora.InkDim)
        }
    }
}

@Composable
private fun UserBubble(msg: ChatMessage) {
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SentAttachments(msg.attachments)
        if (msg.steer) {
            Text("STEER", style = MaterialTheme.typography.labelSmall, color = Aurora.Cyan)
        }
        if (msg.text.isNotBlank()) {
            val shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 6.dp, bottomStart = 20.dp)
            Box(
                Modifier
                    .widthIn(max = 320.dp)
                    .clip(shape)
                    .then(
                        if (msg.steer) {
                            Modifier
                                .background(Aurora.Panel.copy(alpha = 0.75f))
                                .border(1.dp, Aurora.Cyan.copy(alpha = 0.7f), shape)
                        } else {
                            Modifier.background(Aurora.Accent)
                        },
                    )
                    .padding(horizontal = 16.dp, vertical = 11.dp),
            ) {
                Text(msg.text, style = MaterialTheme.typography.bodyLarge.merge(TextStyle(color = Color.White)))
            }
        }
    }
}
