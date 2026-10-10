package com.aurora.agent.ui.chat

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.aurora.agent.model.Attachment
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.formatBytes
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The files a tool shared with the user, as embeds under its card. A picture shows as a preview; any other file as a card
 * with a coloured badge for its type, and Open and Share actions. Both hand the file to the system through FileProvider.
 */
@Composable
fun FileEmbeds(files: List<Attachment>, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        files.forEach { a ->
            if (a.kind == AttachmentKind.IMAGE) PictureEmbed(a) else FileEmbed(a)
        }
    }
}

/** Picks the badge colour from the file type, so archives, documents and sheets read at a glance. */
private fun accentFor(name: String): Color = when (extensionOf(name)) {
    "pdf" -> Aurora.Danger
    "zip", "tar", "gz", "tgz", "7z", "rar" -> Aurora.Violet
    "xlsx", "xls", "csv", "ods" -> Aurora.Mint
    "pptx", "ppt", "odp" -> Aurora.Magenta
    "docx", "doc", "odt", "txt", "md", "epub" -> Aurora.Cyan
    else -> Aurora.Accent
}

private fun extensionOf(name: String): String = name.substringAfterLast('.', "").lowercase()

@Composable
private fun FileEmbed(a: Attachment) {
    val context = LocalContext.current
    val accent = accentFor(a.name)
    Row(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(18.dp), tint = 0.62f, glow = accent)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(50.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                extensionOf(a.name).uppercase().take(4).ifEmpty { "FILE" },
                style = MaterialTheme.typography.labelMedium,
                color = accent,
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                a.name,
                style = MaterialTheme.typography.bodyMedium,
                color = Aurora.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                formatBytes(a.sizeBytes),
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.InkFaint,
            )
        }
        EmbedAction("Open", accent) { openFile(context, a) }
        Spacer(Modifier.width(6.dp))
        EmbedAction("Share", accent) { shareFile(context, a) }
    }
}

@Composable
private fun PictureEmbed(a: Attachment) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, a.uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val path = Uri.parse(a.uri).path ?: return@runCatching null
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
            }.getOrNull()
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(18.dp), tint = 0.62f, glow = Aurora.Cyan)
            .padding(8.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 140.dp, max = 300.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Aurora.CodeBg)
                .clickable { openFile(context, a) },
            contentAlignment = Alignment.Center,
        ) {
            val b = bitmap
            if (b != null) {
                Image(b, a.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth())
            } else {
                Text("…", color = Aurora.InkFaint)
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 8.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    a.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Aurora.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(formatBytes(a.sizeBytes), style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
            }
            EmbedAction("Open", Aurora.Cyan) { openFile(context, a) }
            Spacer(Modifier.width(6.dp))
            EmbedAction("Share", Aurora.Cyan) { shareFile(context, a) }
        }
    }
}

/** A small pill button on an embed. */
@Composable
private fun EmbedAction(label: String, tint: Color, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(tint.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = tint)
    }
}

/** The file's content URI through the app's FileProvider, or null when the file is not there any more. */
private fun contentUri(context: Context, a: Attachment): Uri? {
    val path = Uri.parse(a.uri).path ?: return null
    val file = File(path)
    if (!file.isFile) return null
    return runCatching { FileProvider.getUriForFile(context, context.packageName + ".files", file) }.getOrNull()
}

private fun openFile(context: Context, a: Attachment) {
    val uri = contentUri(context, a) ?: return notFound(context, a)
    val view = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, a.mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val started = runCatching { context.startActivity(Intent.createChooser(view, a.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    if (started.isFailure) Toast.makeText(context, "No app can open ${a.name}.", Toast.LENGTH_SHORT).show()
}

private fun shareFile(context: Context, a: Attachment) {
    val uri = contentUri(context, a) ?: return notFound(context, a)
    val send = Intent(Intent.ACTION_SEND)
        .setType(a.mime)
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, "Share ${a.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private fun notFound(context: Context, a: Attachment) {
    Toast.makeText(context, "${a.name} is no longer on the phone.", Toast.LENGTH_SHORT).show()
}
