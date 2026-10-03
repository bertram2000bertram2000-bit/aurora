package com.aurora.agent.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.agent.model.Attachment
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.QueuedSteer
import com.aurora.agent.plugins.PluginQuickAction
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass

/** One quick-action chip a plugin adds above the composer. */
data class ComposerAction(val pluginId: String, val pluginName: String, val action: PluginQuickAction)

/**
 * Composer: quick-action chips, attachment strip, then [attach] [text] [stop] [send / steer].
 * While the agent runs, send becomes "Steer" and Stop appears next to it.
 */
@Composable
fun InputBar(
    value: String,
    onValueChange: (String) -> Unit,
    attachments: List<Attachment>,
    model: ModelInfo?,
    running: Boolean,
    canSend: Boolean,
    onAttach: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    quickActions: List<ComposerAction> = emptyList(),
    onQuickAction: (ComposerAction) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (quickActions.isNotEmpty()) QuickActionStrip(quickActions, onQuickAction)
        AttachmentStrip(attachments, model, onRemoveAttachment)

        Row(
            Modifier
                .padding(horizontal = 12.dp)
                .fillMaxWidth()
                .glass(RoundedCornerShape(28.dp), tint = 0.72f, glow = if (running) Aurora.Violet else null)
                .padding(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onAttach),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.Add, "Attach files", tint = Aurora.InkDim, modifier = Modifier.size(24.dp))
            }

            Box(
                Modifier
                    .weight(1f)
                    .padding(horizontal = 6.dp, vertical = 12.dp),
            ) {
                if (value.isEmpty()) {
                    Text(
                        when {
                            model == null -> "Choose a model first"
                            running -> "Steer the agent…"
                            else -> "Message ${model.name}…"
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = Aurora.InkFaint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    textStyle = TextStyle(color = Aurora.Ink, fontSize = 16.sp, lineHeight = 22.sp),
                    cursorBrush = SolidColor(Aurora.Magenta),
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (running) {
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .border(1.dp, Aurora.Danger.copy(alpha = 0.8f), CircleShape)
                        .clickable(onClick = onStop),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(14.dp).background(Aurora.Danger, RoundedCornerShape(3.dp)))
                }
                Spacer(Modifier.width(6.dp))
                PillButton("Steer", onSend, enabled = canSend, modifier = Modifier.padding(bottom = 2.dp))
            } else {
                Box(
                    Modifier
                        .size(44.dp)
                        .alpha(if (canSend) 1f else 0.35f)
                        .clip(CircleShape)
                        .background(Aurora.Accent, CircleShape)
                        .clickable(enabled = canSend, onClick = onSend),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.Send, "Send",
                        tint = Color.White, modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

/** The strip of plugin quick actions above the composer; tapping one runs its tool. */
@Composable
private fun QuickActionStrip(actions: List<ComposerAction>, onTap: (ComposerAction) -> Unit) {
    Row(
        Modifier
            .padding(horizontal = 12.dp)
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (a in actions) {
            Row(
                Modifier
                    .glass(RoundedCornerShape(50), tint = 0.5f, glow = Aurora.Cyan)
                    .clickable { onTap(a) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(a.action.name, style = MaterialTheme.typography.labelMedium, color = Aurora.Ink)
            }
        }
    }
}

/** Steers that are waiting for the current tool call to finish. Editable until delivered. */
@Composable
fun QueuePanel(    queue: List<QueuedSteer>,
    onEdit: (String) -> Unit,
    onCancel: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (queue.isEmpty()) return
    Column(modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        queue.forEach { q ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .glass(RoundedCornerShape(16.dp), tint = 0.6f, glow = Aurora.Cyan)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("QUEUED STEER", style = MaterialTheme.typography.labelSmall, color = Aurora.Cyan)
                    val body = buildString {
                        append(q.text)
                        if (q.attachments.isNotEmpty()) {
                            if (isNotEmpty()) append("  ")
                            append("+${q.attachments.size} file${if (q.attachments.size == 1) "" else "s"}")
                        }
                    }
                    Text(
                        body,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Aurora.Ink,
                        maxLines = 2,
                    )
                }
                Text(
                    "Edit",
                    style = MaterialTheme.typography.labelMedium,
                    color = Aurora.Cyan,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onEdit(q.id) }
                        .padding(8.dp),
                )
                Text(
                    "Cancel",
                    style = MaterialTheme.typography.labelMedium,
                    color = Aurora.Danger,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onCancel(q.id) }
                        .padding(8.dp),
                )
            }
        }
    }
}
