package com.aurora.agent.ui.chat

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.aurora.agent.tools.BgScreen
import com.aurora.agent.ui.theme.Aurora
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** What the chat screen needs to show and drive background screens. */
interface ScreenControls {
    /** A small JPEG of screen [id], longest side about [edge] px; null when it can't be taken. */
    suspend fun preview(id: Int, edge: Int): ByteArray?
    fun tap(id: Int, x: Int, y: Int)
    fun key(id: Int, code: Int)
    fun stop(id: Int)
}

/**
 * Live thumbnails of the background screens, stacked under the context ring: the user watches what the agent is playing or
 * testing without leaving Aurora. Refreshes about once a second, only while Aurora is on screen.
 */
@Composable
fun BackgroundScreensStrip(screens: List<BgScreen>, controls: ScreenControls, modifier: Modifier = Modifier) {
    if (screens.isEmpty()) return
    var open by remember { mutableStateOf<Int?>(null) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) {
        for (s in screens) {
            androidx.compose.runtime.key(s.id) { Thumb(s, controls, onClick = { open = s.id }) }
        }
    }
    // A screen closed by the agent while its sheet is open simply makes the sheet go away.
    LaunchedEffect(screens) { if (open != null && screens.none { it.id == open }) open = null }
    val shown = open?.let { id -> screens.firstOrNull { it.id == id } }
    if (shown != null) ScreenSheet(shown, controls, onDismiss = { open = null })
}

/** Polls [controls] for pictures of [id] every [periodMs] while the activity is resumed. */
@Composable
private fun livePicture(id: Int, edge: Int, periodMs: Long, controls: ScreenControls): ImageBitmap? {
    var picture by remember(id) { mutableStateOf<ImageBitmap?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(id, edge, periodMs) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val bytes = controls.preview(id, edge)
                if (bytes != null) {
                    val img = withContext(Dispatchers.Default) {
                        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
                    }
                    if (img != null) picture = img
                }
                delay(periodMs)
            }
        }
    }
    return picture
}

@Composable
private fun Thumb(s: BgScreen, controls: ScreenControls, onClick: () -> Unit) {
    val picture = livePicture(s.id, edge = 240, periodMs = 1000, controls = controls)
    val w = 44.dp
    val h = (44f * s.height / s.width.coerceAtLeast(1)).coerceIn(30f, 96f).dp
    Box(
        Modifier
            .size(w, h)
            .clip(RoundedCornerShape(8.dp))
            .background(Aurora.Panel.copy(alpha = 0.85f))
            .border(1.dp, Aurora.Cyan.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
            .clickable(onClickLabel = "Watch background screen ${s.id}", onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (picture != null) {
            Image(picture, contentDescription = "Background screen ${s.id}", contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        } else {
            Text("${s.id}", fontSize = 10.sp, color = Aurora.InkFaint)
        }
        Box(
            Modifier
                .align(Alignment.TopStart)
                .padding(3.dp)
                .size(6.dp)
                .background(if (s.pkg != null) Aurora.Mint else Aurora.Amber, CircleShape),
        )
    }
}

/** The big live view: watch, tap into it, press back or home, or close the screen. */
@Composable
private fun ScreenSheet(s: BgScreen, controls: ScreenControls, onDismiss: () -> Unit) {
    AuroraSheet(onDismiss = onDismiss, heightFraction = 0.9f) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(s.label, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "Background screen ${s.id} · ${s.width}x${s.height}" + (s.pkg?.let { " · $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            val picture = livePicture(s.id, edge = 720, periodMs = 250, controls = controls)
            var box by remember { mutableStateOf(IntSize.Zero) }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .aspectRatio(s.width.toFloat() / s.height.coerceAtLeast(1), matchHeightConstraintsFirst = s.height >= s.width)
                        .onSizeChanged { box = it }
                        .pointerInput(s.id, s.width, s.height) {
                            // A tap on the picture is a tap on the background screen, at the same spot.
                            detectTapGestures { p ->
                                if (box.width > 0 && box.height > 0) {
                                    val x = (p.x / box.width * s.width).toInt().coerceIn(0, s.width - 1)
                                    val y = (p.y / box.height * s.height).toInt().coerceIn(0, s.height - 1)
                                    controls.tap(s.id, x, y)
                                }
                            }
                        },
                ) {
                    if (picture != null) {
                        Image(picture, contentDescription = "Live view of background screen ${s.id}", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth())
                    } else {
                        Text("Waiting for a picture…", color = Aurora.InkFaint, modifier = Modifier.align(Alignment.Center))
                    }
                }
            }
            Text(
                "Live view. Tap the picture to tap the app; the agent keeps working on it meanwhile.",
                style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint,
                modifier = Modifier.padding(top = 6.dp),
            )
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { controls.key(s.id, 4) }) { Text("Back", color = Aurora.Cyan) }
                TextButton(onClick = { controls.key(s.id, 3) }) { Text("Home", color = Aurora.Cyan) }
                Spacer(Modifier.width(1.dp).weight(1f))
                TextButton(onClick = { controls.stop(s.id); onDismiss() }) { Text("Close screen", color = Aurora.Danger) }
            }
        }
    }
}
