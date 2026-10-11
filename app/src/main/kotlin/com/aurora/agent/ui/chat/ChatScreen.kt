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
import com.aurora.agent.model.ReasoningLevel
import com.aurora.agent.model.apiFormatFor
import com.aurora.agent.provider.Reasoning
import com.aurora.agent.model.ReplyText
import com.aurora.agent.model.Role
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.Usage
import com.aurora.agent.model.Workspace
import com.aurora.agent.model.formatTokens
import com.aurora.agent.model.formatUsd
import com.aurora.agent.model.checkAttachment
import com.aurora.agent.model.contextStatsOf
import com.aurora.agent.session.SessionActivity
import com.aurora.agent.data.AppGraph
import com.aurora.agent.plugins.PluginPresets
import com.aurora.agent.ui.plugins.PluginCallHost
import com.aurora.agent.ui.plugins.PluginCallRequest
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.launch
import com.aurora.agent.data.Project
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.sp
import com.aurora.agent.model.Modality
import androidx.core.content.FileProvider
import androidx.activity.result.PickVisualMediaRequest
import android.net.Uri
import com.aurora.agent.session.ChatSession
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.selection.SelectionContainer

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

private data class TextRow(val block: TextBlock, val msg: ChatMessage) : ListRow {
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

/** Where /compact summarized everything before it; [summarized] is how many earlier messages it replaced. */
private data class CompactRow(val msg: ChatMessage, val summarized: Int) : ListRow {
    override val key: String get() = "c-${msg.id}"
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
    var sinceCompact = 0
    for (m in messages) {
        if (m.compact != null) {
            rows += CompactRow(m, sinceCompact)
            m.usage?.let { rows += UsageRow(m.id, it) }
            sinceCompact = 0
            continue
        }
        sinceCompact++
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
                    rows += TextRow(b, m)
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
    onOpenDrawer: () -> Unit,
    onOpenActivity: (String) -> Unit,
    onOpenDebug: () -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val lists by vm.modelLists.collectAsStateWithLifecycle()
    val wsState by vm.workspaces.collectAsStateWithLifecycle()
    val demoMode by vm.demoMode.collectAsStateWithLifecycle()
    val activity by vm.activity.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Each chat keeps its own unsent text while you switch between them.
    var draft by remember(state.chatId) { mutableStateOf(vm.pendingDraft?.also { vm.pendingDraft = null } ?: vm.drafts[state.chatId].orEmpty()) }
    val setDraft: (String) -> Unit = {
        // The first keystroke opens the connection to the model's server, so the reply doesn't wait for the handshake.
        if (draft.isEmpty() && it.isNotEmpty()) vm.warmUpConnection()
        draft = it
        if (it.isEmpty()) vm.drafts.remove(state.chatId) else vm.drafts.put(state.chatId, it)
        Unit
    }
    var showPicker by remember { mutableStateOf(false) }
    var showContext by remember { mutableStateOf(false) }
    var showWorkspaces by remember { mutableStateOf(false) }
    var rewinding by remember { mutableStateOf<Pair<ChatMessage, ChatSession.Rewind>?>(null) }
    var showProjects by remember { mutableStateOf(false) }
    var editingProject by remember { mutableStateOf<Pair<Project, Boolean>?>(null) }
    val projects by vm.projects.collectAsStateWithLifecycle()
    val project = projects.firstOrNull { it.id == state.projectId }
    val clipboard = LocalClipboardManager.current
    val model = state.modelOverride ?: settings.selectedModel
    // How full the model's context is, from what the provider reported for each request (see ContextStats).
    // The ring describes this chat: the model of its latest reply (its window size and prices), not whichever model is
    // selected now. Before the first reply, or when that model is no longer listed, the selected model stands in.
    val chatModelKey = remember(state.messages) { state.messages.lastOrNull { it.role == Role.ASSISTANT && it.modelKey != null }?.modelKey }
    val chatModel = remember(chatModelKey, lists, model) {
        chatModelKey?.let { key ->
            if (model != null && com.aurora.agent.model.modelKeyOf(model) == key) model
            else lists[key.substringBefore('|')]?.models?.firstOrNull { com.aurora.agent.model.modelKeyOf(it) == key }
        } ?: model
    }
    val contextStats = remember(state.messages, chatModel) { contextStatsOf(state.messages, chatModel) }
    val bgScreens by vm.backgroundScreens.collectAsStateWithLifecycle()
    val actions = remember(vm) {
        ToolActions(
            onDecision = vm::decide,
            onUndo = vm::undo,
            onControl = vm::control,
            onStopJob = vm::stopJob,
            onOpenAgent = vm::openChat,
            onAnswer = vm::answer,
        )
    }
    val workspace = wsState.workspaces.firstOrNull { it.id == state.workspaceId }
    val mode = workspace?.mode ?: demoMode
    val isDemo = model?.providerId == Providers.DEMO.id

    // Plugin surfaces: quick-action chips over the composer and the model-picker presets. Both read
    // the registry's live view, so the boot window and safe mode silence them exactly like tools.
    val pluginRegistry = remember { AppGraph.plugins(context) }
    val pluginList by pluginRegistry.plugins.collectAsStateWithLifecycle()
    val pluginSafe by pluginRegistry.safeMode.collectAsStateWithLifecycle()
    val pluginGrace by pluginRegistry.bootGrace.collectAsStateWithLifecycle()
    val quickActions = remember(pluginList, pluginSafe, pluginGrace) {
        pluginRegistry.enabled().flatMap { p ->
            p.manifest.contributes.ui?.quickActions.orEmpty().map { a -> ComposerAction(p.manifest.id, p.manifest.name, a) }
        }
    }
    val pluginPresets = remember(pluginList, pluginSafe, pluginGrace) {
        if (pluginSafe || pluginGrace > 0) emptyList() else PluginPresets.resolve(pluginList)
    }
    var activeCall by remember { mutableStateOf<PluginCallRequest?>(null) }
    val callWorkspacePath = remember(wsState, state.workspaceId) {
        state.workspaceId?.let { id ->
            wsState.workspaces.find { it.id == id }?.let { com.aurora.agent.tools.WorkspaceFs.realPathOf(it.treeUri) }
        }
    }

    var showAttach by remember { mutableStateOf(false) }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        vm.addAttachments(uris.map { attachmentFromUri(context, it) })
    }
    // Android's photo picker: recent photos and albums, no storage permission, no file browsing.
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        vm.addAttachments(uris.map { attachmentFromUri(context, it) })
    }
    // The camera app writes into a file only it and Aurora can reach (see res/xml/file_paths.xml).
    var cameraTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        val target = cameraTarget
        cameraTarget = null
        if (saved && target != null) vm.addAttachments(listOf(attachmentFromUri(context, Uri.parse(target))))
    }
    val takePhoto: () -> Unit = {
        runCatching {
            val dir = java.io.File(context.filesDir, "camera").apply { mkdirs() }
            val file = java.io.File(dir, "photo-" + System.currentTimeMillis() + ".jpg")
            val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
            cameraTarget = uri.toString()
            camera.launch(uri)
        }
    }
    val videoOk = model?.inputs?.contains(Modality.VIDEO) == true

    // Streaming text redraws the screen constantly; the moving background would add GPU heat on top.
    com.aurora.agent.ui.theme.PauseBackdropWhile(state.running)
    // Hidden screens running apps (and their live thumbnails) need the GPU more than the backdrop does.
    com.aurora.agent.ui.theme.PauseBackdropWhile(bgScreens.isNotEmpty())

    val blocked = state.draftAttachments.any { checkAttachment(it, model) is AttachCheck.Blocked }
    val canSend = model != null && (draft.isNotBlank() || state.draftAttachments.isNotEmpty()) && !blocked

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        Header(
            workspace = workspace,
            project = project,
            running = state.running,
            onWorkspace = { showWorkspaces = true },
            onProjects = { showProjects = true },
            onChats = onOpenDrawer,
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
                MessageList(
                    state,
                    actions,
                    onRetry = vm::retryLast,
                    onOpenDebug = onOpenDebug,
                    onSend = { vm.send(it) },
                    onCopyText = { clipboard.setText(AnnotatedString(it)) },
                    onMessageAction = { m, a ->
                        when (a) {
                            MessageAction.COPY -> clipboard.setText(AnnotatedString(m.text))
                            MessageAction.EDIT -> rewinding = m to ChatSession.Rewind.EDIT
                            MessageAction.RESEND -> rewinding = m to ChatSession.Rewind.RESEND
                            MessageAction.REVERT -> rewinding = m to ChatSession.Rewind.REVERT
                        }
                    },
                )
            }
            if (state.messages.isNotEmpty()) {
                ContextRing(
                    stats = contextStats,
                    onClick = { showContext = true },
                    modifier = Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 10.dp),
                )
            }
            // Live thumbnails of the hidden screens the agent is running apps on.
            BackgroundScreensStrip(
                screens = bgScreens,
                controls = vm.screenControls,
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 52.dp, end = 6.dp),
            )
        }

        ActivityBanner(
            activity = activity,
            currentId = state.chatId,
            titles = chatsTitles(vm),
            onOpen = vm::openChat,
            onOpenChats = onOpenDrawer,
        )

        state.retryStatus?.let { RetryLine(it) }
        state.notice?.let { NoticeLine(it, onDismiss = vm::clearNotice) }

        QueuePanel(
            queue = state.queue,
            onEdit = { id -> vm.takeQueuedForEdit(id)?.let { setDraft(it) } },
            onCancel = vm::cancelQueued,
            modifier = Modifier.padding(bottom = 8.dp),
        )

        AnimatedVisibility(visible = showAttach) {
            AttachTray(
                onPhotos = {
                    showAttach = false
                    photoPicker.launch(
                        PickVisualMediaRequest(
                            if (videoOk) ActivityResultContracts.PickVisualMedia.ImageAndVideo
                            else ActivityResultContracts.PickVisualMedia.ImageOnly,
                        ),
                    )
                },
                onCamera = {
                    showAttach = false
                    takePhoto()
                },
                onFiles = {
                    showAttach = false
                    filePicker.launch(arrayOf("*/*"))
                },
                onLocation = {
                    showAttach = false
                    vm.attachLocation()
                },
                onPaste = {
                    showAttach = false
                    val image = attachmentFromClipboard(context)
                    if (image != null) {
                        vm.addAttachments(listOf(image))
                    } else {
                        android.widget.Toast.makeText(context, "The clipboard has no image.", android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
                photosLabel = if (videoOk) "Media" else "Photos",
            )
        }

        ComposerToolbar(
            model = model,
            settings = settings,
            mode = mode,
            showMode = workspace != null || isDemo,
            running = state.running,
            onModel = { showPicker = true },
            reasoning = settings.reasoning,
            onReasoning = vm::setReasoning,
            onMode = vm::setMode,
            onEmergencyStop = vm::emergencyStop,
            onPrompt = vm::setActivePrompt,
            onEditPrompts = onOpenSettings,
            projectPrompt = project?.takeIf { it.customPrompt.isNotBlank() || it.promptId != null }?.promptLabel(settings),
            onEditProject = { project?.let { editingProject = it to false } },
        )

        // Slash commands: typing "/" offers /compact.
        if (draft.startsWith("/") && "/compact".startsWith(draft.trim().substringBefore(' ')) && !draft.startsWith("/compact ")) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .glass(RoundedCornerShape(14.dp), tint = 0.6f, glow = Aurora.Violet)
                    .clickable { setDraft("/compact ") }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("/compact", style = MaterialTheme.typography.labelLarge, color = Aurora.Ink)
                Spacer(Modifier.width(10.dp))
                Text(
                    "Summarize the chat into a handover and continue from it. Add words to say what to keep in detail.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Aurora.InkDim,
                )
            }
        }

        InputBar(
            value = draft,
            onValueChange = setDraft,
            attachments = state.draftAttachments,
            model = model,
            running = state.running,
            canSend = canSend,
            onAttach = { showAttach = !showAttach },
            onRemoveAttachment = vm::removeAttachment,
            onSend = {
                vm.send(draft)
                setDraft("")
            },
            onStop = vm::stop,
            onImages = { images -> vm.addAttachments(images) },
            quickActions = quickActions,
            onQuickAction = { a ->
                activeCall = PluginCallRequest(a.pluginId, a.action.tool, a.action.args?.toString() ?: "{}", "${a.pluginName}: ${a.action.name}")
            },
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
            projectCount = projects.size,
            onOpenProjects = {
                showWorkspaces = false
                showProjects = true
            },
            onDismiss = { showWorkspaces = false },
        )
    }

    if (showProjects) {
        ProjectSheet(
            projects = projects,
            currentId = state.projectId,
            workspaces = wsState,
            settings = settings,
            onSelect = { id ->
                showProjects = false
                vm.selectProject(id)
            },
            onEdit = { p ->
                showProjects = false
                editingProject = p to false
            },
            onNew = {
                showProjects = false
                editingProject = blankProject(vm.newProjectId(), state.workspaceId, null) to true
            },
            onDismiss = { showProjects = false },
        )
    }

    editingProject?.let { (p, isNew) ->
        ProjectEditor(
            initial = p,
            isNew = isNew,
            settings = settings,
            workspaces = wsState,
            lists = lists,
            onRefreshModels = vm::refreshModels,
            onSave = { saved ->
                editingProject = null
                vm.saveProject(saved)
                // A new project opens right away; edits apply to its chats from their next message.
                if (isNew) vm.selectProject(saved.id)
            },
            onDelete = {
                editingProject = null
                vm.deleteProject(p.id)
            },
            onDismiss = { editingProject = null },
        )
    }

    rewinding?.let { (m, rewindMode) ->
        val changes = remember(m.id) { vm.changesAfter(m.id) }
        RewindDialog(
            msg = m,
            mode = rewindMode,
            changes = changes,
            running = state.running,
            onConfirm = { newText, undo ->
                rewinding = null
                vm.rewind(m.id, rewindMode, newText, undo) { restored -> setDraft(restored) }
            },
            onDismiss = { rewinding = null },
        )
    }

    if (showContext) {
        ContextSheet(
            stats = contextStats,
            modelName = chatModel?.name ?: chatModelKey?.substringAfter('|'),
            cacheNote = state.cacheNote,
            cacheNoteAt = state.cacheNoteAt,
            onDismiss = { showContext = false },
            onCompact = if (state.running) null else ({ showContext = false; vm.compact() }),
        )
    }

    if (showPicker) {
        ModelPickerSheet(
            settings = settings,
            lists = lists,
            current = model,
            presets = pluginPresets,
            onReasoning = vm::setReasoning,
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

    PluginCallHost(pluginRegistry, { callWorkspacePath }, activeCall) { activeCall = null }
}

@Composable
private fun Header(
    workspace: Workspace?,
    project: Project?,
    running: Boolean,
    onWorkspace: () -> Unit,
    onProjects: () -> Unit,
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
            Icon(Icons.Default.Menu, "Open sidebar", tint = Aurora.Ink, modifier = Modifier.size(22.dp))
        }
        Text("Aurora", style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm))
        Spacer(Modifier.width(10.dp))
        Row(
            Modifier
                .weight(1f, fill = false)
                .glass(
                    RoundedCornerShape(50),
                    tint = 0.45f,
                    glow = when {
                        project != null -> Aurora.Magenta
                        workspace != null -> Aurora.Mint
                        else -> null
                    },
                )
                .clickable(onClick = if (project != null) onProjects else onWorkspace)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StaticDot(
                when {
                    project != null -> Aurora.Magenta
                    workspace != null -> Aurora.Mint
                    else -> Aurora.InkFaint
                },
                Modifier.size(7.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                when {
                    project != null -> "◆ " + project.name + (workspace?.let { " · " + it.name } ?: "")
                    else -> workspace?.name ?: "No folder"
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (workspace != null || project != null) Aurora.Ink else Aurora.InkDim,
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
    reasoning: ReasoningLevel,
    onReasoning: (ReasoningLevel) -> Unit,
    onMode: (PermissionMode) -> Unit,
    onEmergencyStop: () -> Unit,
    onPrompt: (String) -> Unit,
    onEditPrompts: () -> Unit,
    projectPrompt: String?,
    onEditProject: () -> Unit,
) {
    var modeMenu by remember { mutableStateOf(false) }
    var promptMenu by remember { mutableStateOf(false) }
    var reasoningMenu by remember { mutableStateOf(false) }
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

        // How hard the model thinks. Changes apply from the next message; each provider gets the fields its API calls this.
        if (model != null && model.providerId != Providers.DEMO.id) Box {
            ToolbarChip(
                label = "Reasoning: " + reasoning.label,
                dot = if (reasoning == ReasoningLevel.AUTO) Aurora.InkFaint else Aurora.Violet,
                onClick = { reasoningMenu = true },
                maxWidth = 200,
            )
            DropdownMenu(expanded = reasoningMenu, onDismissRequest = { reasoningMenu = false }) {
                ReasoningLevel.entries.forEach { l ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(l.label, style = MaterialTheme.typography.titleMedium, color = if (l == reasoning) Aurora.Magenta else Aurora.Ink)
                                Text(l.blurb, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
                            }
                        },
                        onClick = {
                            onReasoning(l)
                            reasoningMenu = false
                        },
                    )
                }
                DropdownMenuItem(
                    text = {
                        Text(
                            Reasoning.describe(reasoning, model, model.providerId, Providers.byId(model.providerId)?.let { apiFormatFor(it, model) }),
                            style = MaterialTheme.typography.bodySmall,
                            color = Aurora.InkFaint,
                            modifier = Modifier.widthIn(max = 260.dp),
                        )
                    },
                    onClick = {},
                    enabled = false,
                )
            }
        }

        Box {
            ToolbarChip(
                label = projectPrompt ?: settings.activePrompt.name,
                dot = if (projectPrompt != null) Aurora.Magenta else Aurora.Cyan,
                // A project's own prompt is changed in the project, not app-wide.
                onClick = { if (projectPrompt != null) onEditProject() else promptMenu = true },
                maxWidth = 120,
            )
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
private fun MessageList(
    state: ChatUiState,
    actions: ToolActions,
    onRetry: () -> Unit,
    onOpenDebug: () -> Unit,
    onMessageAction: (ChatMessage, MessageAction) -> Unit,
    onCopyText: (String) -> Unit,
    onSend: (String) -> Unit,
) {
    val rows = remember(state.messages) { buildRows(state.messages) }
    var actionsFor by remember { mutableStateOf<String?>(null) }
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

    CompositionLocalProvider(LocalChatId provides state.chatId, LocalSendMessage provides onSend) {
        Box(Modifier.fillMaxSize().nestedScroll(dragWatcher)) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(rows, key = { it.key }) { row ->
                    when (row) {
                        is UserRow -> UserBubble(
                            row.msg,
                            showActions = actionsFor == row.msg.id,
                            onToggle = { actionsFor = if (actionsFor == row.msg.id) null else row.msg.id },
                            onAction = { a ->
                                actionsFor = null
                                onMessageAction(row.msg, a)
                            },
                        )
                        is ThinkingRow -> ThinkingBlockView(row.block)
                        is TextRow -> {
                            val active = actionsFor == row.block.id
                            AnswerCard(
                                row.block.text,
                                showActions = active,
                                // Only worked out for the one card whose options are open.
                                canCopyWhole = active && ReplyText.textBlocks(row.msg.blocks) > 1,
                                onToggle = { actionsFor = if (actionsFor == row.block.id) null else row.block.id },
                                onCopy = { which ->
                                    onCopyText(
                                        when (which) {
                                            AnswerCopy.MARKDOWN -> ReplyText.markdown(row.block.text)
                                            AnswerCopy.PLAIN -> ReplyText.plain(row.block.text)
                                            AnswerCopy.WHOLE -> ReplyText.whole(row.msg.blocks)
                                        },
                                    )
                                },
                            )
                        }
                        is ToolsRow -> ToolGroup(row.blocks, actions)
                        is ErrorRow -> ErrorCard(row.block.message, onRetry = if (row.block.id == retryableId) onRetry else null, onDebug = onOpenDebug)
                        is UsageRow -> UsageLine(row.usage)
                        is NoteRow -> NoteLine(noteText(row.msg.note.orEmpty()))
                        is CompactRow -> CompactCard(row.msg.compact.orEmpty(), row.summarized)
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
}

/** What the options under an AI answer copy: this card as written, this card without Markdown marks, or every text card of the reply. */
private enum class AnswerCopy { MARKDOWN, PLAIN, WHOLE }

/**
 * One piece of an AI reply. Long-press selects any part of the text (the system Copy bar appears); a tap opens the same kind of
 * options a sent message has: Copy, Copy plain text, and, when the reply has several text pieces around its tool calls, Copy whole reply.
 */
@Composable
private fun AnswerCard(
    text: String,
    showActions: Boolean,
    canCopyWhole: Boolean,
    onToggle: () -> Unit,
    onCopy: (AnswerCopy) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .glass(RoundedCornerShape(20.dp), tint = 0.6f)
                .clickable(onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            SelectionContainer { RichText(text) }
        }
        AnimatedVisibility(visible = showActions) {
            var copied by remember { mutableStateOf<AnswerCopy?>(null) }
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                BubbleAction(if (copied == AnswerCopy.MARKDOWN) "Copied" else "Copy", if (copied == AnswerCopy.MARKDOWN) Aurora.Mint else Aurora.Ink) {
                    copied = AnswerCopy.MARKDOWN
                    onCopy(AnswerCopy.MARKDOWN)
                }
                BubbleAction(if (copied == AnswerCopy.PLAIN) "Copied" else "Copy plain text", if (copied == AnswerCopy.PLAIN) Aurora.Mint else Aurora.Ink) {
                    copied = AnswerCopy.PLAIN
                    onCopy(AnswerCopy.PLAIN)
                }
                if (canCopyWhole) {
                    BubbleAction(if (copied == AnswerCopy.WHOLE) "Copied" else "Copy whole reply", if (copied == AnswerCopy.WHOLE) Aurora.Mint else Aurora.Ink) {
                        copied = AnswerCopy.WHOLE
                        onCopy(AnswerCopy.WHOLE)
                    }
                }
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
        if (u.subscription) add(if ((u.cost ?: 0.0) > 0.0) "ClinePass · ≈${formatUsd(u.cost)} API value" else "ClinePass") else u.cost?.let { add((if (u.costEstimated) "≈" else "") + formatUsd(it)) }
        u.limits?.let { add("left: $it") }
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
private fun ErrorCard(message: String, onRetry: (() -> Unit)?, onDebug: () -> Unit) {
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
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            PillButton("Debug log", onDebug, filled = false, color = Aurora.InkDim)
            if (onRetry != null) PillButton("Retry", onRetry, filled = false, color = Aurora.Amber)
        }
    }
}

/** The /compact marker: from here on the model works from this handover summary. Tap to read it. */
@Composable
private fun CompactCard(summary: String, summarized: Int) {
    var open by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(16.dp), tint = 0.5f, glow = Aurora.Violet)
            .clickable { open = !open }
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StaticDot(Aurora.Violet, Modifier.size(7.dp))
            Spacer(Modifier.width(8.dp))
            Text("Chat compacted", style = MaterialTheme.typography.titleSmall, color = Aurora.Ink, modifier = Modifier.weight(1f))
            Text(if (open) "Hide summary" else "Show summary", style = MaterialTheme.typography.labelSmall, color = Aurora.Cyan)
        }
        Text(
            "The model now works from this handover summary instead of the $summarized earlier messages above (they stay here for you to read).",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkDim,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (open) {
            Spacer(Modifier.height(8.dp))
            SelectionContainer { RichText(summary) }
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
                "$who needs your approval or answer",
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

/** What can be done with a sent message from its bubble. */
enum class MessageAction { COPY, EDIT, RESEND, REVERT }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UserBubble(msg: ChatMessage, showActions: Boolean, onToggle: () -> Unit, onAction: (MessageAction) -> Unit) {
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
                    .combinedClickable(onClick = onToggle, onLongClick = onToggle)
                    .padding(horizontal = 16.dp, vertical = 11.dp),
            ) {
                Text(
                    remember(msg.text, msg.steer) { inlineFormat(msg.text, Color.White, onAccent = !msg.steer) },
                    style = MaterialTheme.typography.bodyLarge.merge(TextStyle(color = Color.White)),
                )
            }
        } else if (msg.attachments.isNotEmpty()) {
            Text(
                "Tap for options",
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.InkFaint,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onToggle).padding(4.dp),
            )
        }
        AnimatedVisibility(visible = showActions) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                BubbleAction("Copy") { onAction(MessageAction.COPY) }
                BubbleAction("Edit") { onAction(MessageAction.EDIT) }
                BubbleAction("Resend") { onAction(MessageAction.RESEND) }
                BubbleAction("Revert to here", Aurora.Amber) { onAction(MessageAction.REVERT) }
            }
        }
    }
}

@Composable
private fun BubbleAction(label: String, color: Color = Aurora.Ink, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = color,
        modifier = Modifier
            .glass(RoundedCornerShape(50), tint = 0.6f)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    )
}

/**
 * Confirms an edit, resend or revert. Shows how many file changes the agent made after that
 * message and lets the user restore them too (on by default).
 */
@Composable
private fun RewindDialog(
    msg: ChatMessage,
    mode: ChatSession.Rewind,
    changes: Int,
    running: Boolean,
    onConfirm: (newText: String?, undoFiles: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember(msg.id) { mutableStateOf(msg.text) }
    var undo by remember(msg.id) { mutableStateOf(true) }
    val title = when (mode) {
        ChatSession.Rewind.EDIT -> "Edit message"
        ChatSession.Rewind.RESEND -> "Send again?"
        ChatSession.Rewind.REVERT -> "Revert to this message?"
    }
    val body = when (mode) {
        ChatSession.Rewind.EDIT -> "Everything after this message is replaced by a new reply."
        ChatSession.Rewind.RESEND -> "Everything after this message is removed and the model answers it again."
        ChatSession.Rewind.REVERT -> "This message and everything after it are removed. Its text goes back into the message box."
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF140C28),
        titleContentColor = Aurora.Ink,
        textContentColor = Aurora.InkDim,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(body + if (running) " The current run is stopped first." else "", style = MaterialTheme.typography.bodyMedium)
                if (mode == ChatSession.Rewind.EDIT) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp, max = 280.dp),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Aurora.Ink),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Aurora.Magenta,
                            unfocusedBorderColor = Aurora.InkFaint.copy(alpha = 0.5f),
                            cursorColor = Aurora.Magenta,
                        ),
                    )
                }
                if (changes > 0) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { undo = !undo }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = undo,
                            onCheckedChange = { undo = it },
                            colors = CheckboxDefaults.colors(checkedColor = Aurora.Magenta, uncheckedColor = Aurora.InkDim),
                        )
                        Text(
                            "Also undo the $changes file change" + (if (changes == 1) "" else "s") +
                                " made after it (edits, new files, moves and deletes)",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Aurora.Ink,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(if (mode == ChatSession.Rewind.EDIT) text else null, undo && changes > 0) },
                enabled = mode != ChatSession.Rewind.EDIT || text.isNotBlank() || msg.attachments.isNotEmpty(),
            ) {
                Text(
                    when (mode) {
                        ChatSession.Rewind.EDIT -> "Send"
                        ChatSession.Rewind.RESEND -> "Send again"
                        ChatSession.Rewind.REVERT -> "Revert"
                    },
                    color = if (mode == ChatSession.Rewind.REVERT) Aurora.Amber else Aurora.Magenta,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Aurora.InkDim) } },
    )
}

/** Where an attachment comes from: the photo picker, the camera, or any file. */
@Composable
private fun AttachTray(
    onPhotos: () -> Unit,
    onCamera: () -> Unit,
    onFiles: () -> Unit,
    onLocation: () -> Unit,
    onPaste: () -> Unit,
    photosLabel: String,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AttachTile("🖼️", photosLabel, Aurora.Magenta, onPhotos, Modifier.weight(1f))
        AttachTile("📷", "Camera", Aurora.Cyan, onCamera, Modifier.weight(1f))
        AttachTile("📍", "Location", Aurora.Mint, onLocation, Modifier.weight(1f))
        AttachTile("📄", "Files", Aurora.Violet, onFiles, Modifier.weight(1f))
        AttachTile("📋", "Paste", Aurora.Amber, onPaste, Modifier.weight(1f))
    }
}

@Composable
private fun AttachTile(symbol: String, label: String, glow: Color, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier
            .glass(RoundedCornerShape(18.dp), tint = 0.6f, glow = glow)
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(symbol, fontSize = 22.sp)
        Spacer(Modifier.size(4.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = Aurora.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A short confirmation from the app, e.g. "Restored 3 file changes." Dismisses itself. */
@Composable
private fun NoticeLine(text: String, onDismiss: () -> Unit) {
    LaunchedEffect(text) {
        kotlinx.coroutines.delay(8000)
        onDismiss()
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .glass(RoundedCornerShape(50), tint = 0.55f, glow = Aurora.Mint)
            .clickable(onClick = onDismiss)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StaticDot(Aurora.Mint, Modifier.size(7.dp))
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = Aurora.Ink, modifier = Modifier.weight(1f))
        Icon(Icons.Default.Close, "Dismiss", tint = Aurora.InkFaint, modifier = Modifier.size(16.dp))
    }
}
