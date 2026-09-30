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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aurora.agent.ChatViewModel
import com.aurora.agent.model.AttachCheck
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ChatUiState
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.Role
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.checkAttachment
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.AuroraBackground
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.flow.filter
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

/** Flattens messages into one row per block so long answers scroll smoothly. */
private fun buildRows(messages: List<ChatMessage>): List<ListRow> {
    val rows = mutableListOf<ListRow>()
    for (m in messages) {
        if (m.role == Role.USER) {
            rows += UserRow(m)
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
    }
    return rows
}

// ------------------------------------------------------------------ screen

@Composable
fun ChatScreen(vm: ChatViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var draft by rememberSaveable { mutableStateOf("") }
    var showPicker by remember { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        vm.addAttachments(uris.map { attachmentFromUri(context, it) })
    }

    val blocked = state.draftAttachments.any { checkAttachment(it, state.model) is AttachCheck.Blocked }
    val canSend = (draft.isNotBlank() || state.draftAttachments.isNotEmpty()) && !blocked

    Box(Modifier.fillMaxSize().background(Aurora.Bg)) {
        AuroraBackground()

        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
            Header(state.workspace, onNewChat = { vm.newChat(); draft = "" })

            Box(Modifier.weight(1f)) {
                if (state.messages.isEmpty()) {
                    EmptyState(state, onPick = { vm.send(it) })
                } else {
                    MessageList(state, onDecision = vm::decide)
                }
            }

            QueuePanel(
                queue = state.queue,
                onEdit = { id -> vm.takeQueuedForEdit(id)?.let { draft = it } },
                onCancel = vm::cancelQueued,
                modifier = Modifier.padding(bottom = 8.dp),
            )

            ComposerToolbar(
                model = state.model,
                mode = state.mode,
                onModel = { showPicker = true },
                onMode = vm::setMode,
            )

            InputBar(
                value = draft,
                onValueChange = { draft = it },
                attachments = state.draftAttachments,
                model = state.model,
                running = state.running,
                canSend = canSend,
                onAttach = { filePicker.launch(arrayOf("*/*")) },
                onRemoveAttachment = vm::removeAttachment,
                onSend = {
                    vm.send(draft)
                    draft = ""
                },
                onStop = vm::stop,
                modifier = Modifier.padding(bottom = 10.dp),
            )
        }

        if (showPicker) {
            ModelPickerSheet(
                current = state.model,
                onSelect = {
                    vm.selectModel(it)
                    showPicker = false
                },
                onDismiss = { showPicker = false },
            )
        }
    }
}

@Composable
private fun Header(workspace: String, onNewChat: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Aurora",
            style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm),
        )
        Spacer(Modifier.weight(1f))
        Row(
            Modifier
                .glass(RoundedCornerShape(50), tint = 0.5f)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StaticDot(Aurora.Mint, Modifier.size(8.dp))
            Spacer(Modifier.width(8.dp))
            Text(workspace, style = MaterialTheme.typography.labelMedium, color = Aurora.Ink)
        }
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable(onClick = onNewChat),
            contentAlignment = Alignment.Center,
        ) {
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
private fun ComposerToolbar(
    model: ModelInfo,
    mode: PermissionMode,
    onModel: () -> Unit,
    onMode: (PermissionMode) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Model chip opens the picker sheet.
        Row(
            Modifier
                .glass(RoundedCornerShape(50), tint = 0.6f)
                .clickable(onClick = onModel)
                .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(8.dp).background(Aurora.Accent, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(
                model.name,
                style = MaterialTheme.typography.labelMedium,
                color = Aurora.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 170.dp),
            )
            Icon(Icons.Default.KeyboardArrowDown, null, tint = Aurora.InkFaint, modifier = Modifier.size(18.dp))
        }

        // Permission mode chip: tap to switch instantly.
        Box {
            Row(
                Modifier
                    .glass(RoundedCornerShape(50), tint = 0.6f, glow = modeColor(mode))
                    .clickable { menu = true }
                    .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).background(modeColor(mode), CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(mode.label, style = MaterialTheme.typography.labelMedium, color = Aurora.Ink)
                Icon(Icons.Default.KeyboardArrowDown, null, tint = Aurora.InkFaint, modifier = Modifier.size(18.dp))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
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
                            menu = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyState(state: ChatUiState, onPick: (String) -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            "What shall we build?",
            style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm),
        )
        Spacer(Modifier.size(8.dp))
        Text(
            "Sandboxed to ${state.workspace}. ${state.mode.label} mode: ${state.mode.blurb.lowercase()}",
            style = MaterialTheme.typography.bodyMedium,
            color = Aurora.InkDim,
        )
        Spacer(Modifier.size(20.dp))
        listOf(
            "Explain what's in this workspace",
            "Find and fix a bug in the main file",
            "Summarise my notes and list the TODOs",
        ).forEach { s ->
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

@Composable
private fun MessageList(state: ChatUiState, onDecision: (String, Boolean) -> Unit) {
    val rows = remember(state.messages) { buildRows(state.messages) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var follow by remember { mutableStateOf(true) }

    // Stop following when the user scrolls away from the bottom; resume when they return.
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .filter { !it }
            .collect { follow = !listState.canScrollForward }
    }
    // Keep the newest streamed text in view while following.
    LaunchedEffect(state.revision, follow) {
        if (follow) listState.scrollBy(1_000_000f)
    }

    Box(Modifier.fillMaxSize()) {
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
                    is ToolsRow -> ToolGroup(row.blocks, onDecision)
                }
            }
        }

        AnimatedVisibility(
            visible = !follow,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
        ) {
            Box(
                Modifier
                    .size(42.dp)
                    .glass(CircleShape, tint = 0.8f)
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
                Text(
                    msg.text,
                    style = MaterialTheme.typography.bodyLarge.merge(TextStyle(color = Color.White)),
                )
            }
        }
    }
}
