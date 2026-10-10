package com.aurora.agent.ui.chat

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.widget.EditText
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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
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
    /** Images the keyboard or the system pasted into the text box, already copied into the app. */
    onImages: (List<Attachment>) -> Unit = {},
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
                AndroidView(
                    factory = { context -> ComposerField(context) },
                    update = { field ->
                        field.onText = onValueChange
                        field.onImages = onImages
                        if (field.text.toString() != value) {
                            // The state changed from outside (sent, edited, restored): show it without echoing it back.
                            field.syncing = true
                            field.setText(value)
                            field.setSelection(value.length)
                            field.syncing = false
                        }
                    },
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

/**
 * The composer's text box. A plain EditText, because only views can take images from the keyboard: the keyboard offers a
 * picture to the app through the view's content-receive listener, and Compose's text field never registers for that, so
 * keyboards such as Yandex's report "can't paste images in this app". Restricted to image MIME types so text keeps its usual path.
 */
private class ComposerField(context: Context) : EditText(context) {
    /** Called with the typed text on every change from the user. */
    var onText: (String) -> Unit = {}

    /** Called with images the user pasted from the keyboard. */
    var onImages: (List<Attachment>) -> Unit = {}

    /** True while the field is being filled from state, so that change is not reported back. */
    var syncing = false

    init {
        background = null
        setPadding(0, 0, 0, 0)
        setTextColor(Aurora.Ink.toArgb())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        maxLines = 6
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!syncing) onText(s?.toString().orEmpty())
            }
        })
        setOnReceiveContentListener(arrayOf("image/*")) { _, payload ->
            val clip = payload.clip
            val fallbackMime = clip.description.getMimeType(0)
            val images = (0 until clip.itemCount).mapNotNull { i ->
                clip.getItemAt(i).uri?.let { attachmentFromContentUri(context, it, fallbackMime) }
            }
            if (images.isNotEmpty()) onImages(images)
            // Whatever was not an image goes on to the field's usual paste handling.
            if (images.size == clip.itemCount) null else payload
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
fun QueuePanel(
    queue: List<QueuedSteer>,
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
