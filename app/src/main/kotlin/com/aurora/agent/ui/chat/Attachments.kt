package com.aurora.agent.ui.chat

import android.content.Context
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aurora.agent.model.AttachCheck
import com.aurora.agent.model.Attachment
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.checkAttachment
import com.aurora.agent.model.classifyAttachment
import com.aurora.agent.model.formatBytes
import com.aurora.agent.model.newId
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Reads name, size and type for a picked file. No size or count limit is applied here. */
fun attachmentFromUri(context: Context, uri: Uri): Attachment {
    val resolver = context.contentResolver
    try {
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (_: Exception) {
        // Not every provider offers persistable access; the temporary grant still works this session.
    }
    var name = uri.lastPathSegment ?: "file"
    var size = 0L
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val s = c.getColumnIndex(OpenableColumns.SIZE)
            if (n >= 0 && !c.isNull(n)) name = c.getString(n)
            if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
        }
    }
    val mime = resolver.getType(uri) ?: "application/octet-stream"
    return Attachment(newId(), uri.toString(), name, mime, size, classifyAttachment(name, mime))
}

/**
 * An image from the clipboard, copied into the app's files so it stays readable after the clipboard changes. Null when the
 * clipboard holds no image with a readable address.
 */
fun attachmentFromClipboard(context: Context): Attachment? {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return null
    val clip = cm.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    val src = clip.getItemAt(0).uri ?: return null
    return attachmentFromContentUri(context, src, clip.description.getMimeType(0))
}

/**
 * An image behind a content URI (the clipboard, or the keyboard's own image paste), copied into the app's files so it stays
 * readable after the other app's permission ends. [fallbackMime] is used when the provider doesn't say what the file is.
 * Null when the content isn't an image or can't be read.
 */
fun attachmentFromContentUri(context: Context, src: Uri, fallbackMime: String? = null): Attachment? {
    val resolver = context.contentResolver
    val mime = (resolver.getType(src) ?: fallbackMime)?.takeIf { it.startsWith("image/") } ?: return null
    val ext = when (mime) {
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        else -> "jpg"
    }
    val dir = java.io.File(context.filesDir, "pasted").apply { mkdirs() }
    val file = java.io.File(dir, "pasted-${newId()}.$ext")
    val copied = runCatching {
        resolver.openInputStream(src)?.use { input -> file.outputStream().use { input.copyTo(it) } }
    }.getOrNull()
    if (copied == null) {
        file.delete()
        return null
    }
    return Attachment(newId(), Uri.fromFile(file).toString(), file.name, mime, file.length(), classifyAttachment(file.name, mime))
}

private fun kindLabel(k: AttachmentKind): String = when (k) {
    AttachmentKind.TEXT -> "TXT"
    AttachmentKind.IMAGE -> "IMG"
    AttachmentKind.PDF -> "PDF"
    AttachmentKind.AUDIO -> "AUD"
    AttachmentKind.VIDEO -> "VID"
    AttachmentKind.OTHER -> "FILE"
}

/** The small label on a file chip: the extension for files Aurora opens with read_attachment (ZIP, DOCX…), else the kind. */
private fun chipLabel(a: Attachment): String {
    if (a.kind != AttachmentKind.OTHER) return kindLabel(a.kind)
    val ext = a.name.substringAfterLast('.', "").uppercase()
    return if (ext.isNotEmpty() && ext.length <= 4) ext else "FILE"
}

@Composable
private fun rememberThumbnail(uri: String, enabled: Boolean): State<ImageBitmap?> {
    val context = LocalContext.current
    return produceState<ImageBitmap?>(initialValue = null, uri, enabled) {
        value = if (!enabled) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    val src = ImageDecoder.createSource(context.contentResolver, Uri.parse(uri))
                    ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                        val longest = maxOf(info.size.width, info.size.height).coerceAtLeast(1)
                        val scale = (160f / longest).coerceAtMost(1f)
                        decoder.setTargetSize(
                            (info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1),
                        )
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }.asImageBitmap()
                }.getOrNull()
            }
        }
    }
}

/** Chip for one attached file. Shows a thumbnail for images and a red warning when the model can't take it. */
@Composable
fun AttachmentChip(
    attachment: Attachment,
    model: ModelInfo?,
    onRemove: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val check = if (model == null) AttachCheck.Ok else checkAttachment(attachment, model)
    val blocked = check is AttachCheck.Blocked
    val thumb = rememberThumbnail(attachment.uri, attachment.kind == AttachmentKind.IMAGE)

    Column(modifier.widthIn(max = 220.dp)) {
        Row(
            Modifier
                .glass(RoundedCornerShape(14.dp), tint = 0.55f, glow = if (blocked) Aurora.Danger else null)
                .padding(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Aurora.CodeBg),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = thumb.value
                if (bmp != null) {
                    Image(bmp, null, contentScale = ContentScale.Crop, modifier = Modifier.size(38.dp))
                } else if (blocked) {
                    Icon(Icons.Default.Warning, null, tint = Aurora.Danger, modifier = Modifier.size(18.dp))
                } else {
                    Text(chipLabel(attachment), style = MaterialTheme.typography.labelSmall, color = Aurora.Cyan)
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f, fill = false)) {
                Text(
                    attachment.name,
                    style = MaterialTheme.typography.labelMedium,
                    color = Aurora.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    formatBytes(attachment.sizeBytes),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (blocked) Aurora.Danger else Aurora.InkFaint,
                )
            }
            if (onRemove != null) {
                Spacer(Modifier.width(4.dp))
                Box(
                    Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onRemove),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Close, "Remove", tint = Aurora.InkDim, modifier = Modifier.size(15.dp))
                }
            }
        }
        if (check is AttachCheck.Blocked && onRemove != null) {
            Text(
                check.reason,
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.Danger,
                modifier = Modifier.padding(start = 6.dp, top = 3.dp),
            )
        }
    }
}

/** Horizontal strip of draft attachments above the input. Scrolls; there is no cap on the count. */
@Composable
fun AttachmentStrip(
    attachments: List<Attachment>,
    model: ModelInfo?,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (attachments.isEmpty()) return
    LazyRow(
        modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(attachments, key = { it.id }) { a ->
            AttachmentChip(a, model, onRemove = { onRemove(a.id) })
        }
    }
}

/** Attachments inside a sent message bubble (read-only). */
@Composable
fun SentAttachments(attachments: List<Attachment>, modifier: Modifier = Modifier) {
    if (attachments.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) {
        attachments.forEach { AttachmentChip(it, model = null, onRemove = null) }
    }
}
