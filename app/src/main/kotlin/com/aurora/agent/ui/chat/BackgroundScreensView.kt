package com.aurora.agent.ui.chat

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the chat screen needs to show and drive background screens. */
interface ScreenControls {
    /** A small JPEG of screen [id], longest side about [edge] px; null when it can't be taken. */
    suspend fun preview(id: Int, edge: Int): ByteArray?
    /** A finger from (x1, y1) to (x2, y2) over [durationMs] on screen [id] (a tap when the points match). Null when sent, else why not. */
    suspend fun touch(id: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String?
    /** One key on screen [id] (4 = back). Null when sent, else why not. */
    suspend fun key(id: Int, code: Int): String?
    /** Stops the app on screen [id] and starts it again there. Null when done, else why not. */
    suspend fun restart(id: Int): String?
    /** Swaps screen [id]'s width and height (portrait <-> landscape). Null when done, else why not. */
    suspend fun rotate(id: Int): String?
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

/**
 * Polls [controls] for pictures of [id] every [periodMs] while the activity is resumed. [turn] rotates each picture a quarter
 * turn clockwise, so a landscape screen fills a portrait phone.
 */
@Composable
private fun livePicture(id: Int, edge: Int, periodMs: Long, controls: ScreenControls, turn: Boolean = false): ImageBitmap? {
    var picture by remember(id, turn) { mutableStateOf<ImageBitmap?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(id, edge, periodMs, turn) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val bytes = controls.preview(id, edge)
                if (bytes != null) {
                    val img = withContext(Dispatchers.Default) {
                        runCatching {
                            val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching null
                            val shown = if (turn) {
                                val m = android.graphics.Matrix().apply { postRotate(90f) }
                                android.graphics.Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true).also { if (it !== b) b.recycle() }
                            } else b
                            shown.asImageBitmap()
                        }.getOrNull()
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

/**
 * The big live view: watch, tap, long-press and swipe into it, press back, restart the app, turn the screen, or close it. A
 * landscape screen is shown turned a quarter, so it uses the whole height of the phone; touches are turned back to the screen's
 * own coordinates. Every input goes straight to the bridge, and a failure is shown under the picture instead of being lost.
 */
@Composable
private fun ScreenSheet(s: BgScreen, controls: ScreenControls, onDismiss: () -> Unit) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var problem by remember(s.id) { mutableStateOf<String?>(null) }
    var busy by remember(s.id) { mutableStateOf(false) }
    fun act(what: suspend () -> String?) {
        scope.launch {
            val why = runCatching { what() }.getOrElse { it.message ?: it.javaClass.simpleName }
            problem = why
        }
    }
    AuroraSheet(onDismiss = onDismiss, heightFraction = 0.94f) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 2.dp)) {
            Text(s.label, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "Screen ${s.id} · ${s.width}x${s.height}" + (s.pkg?.let { " · $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            val turn = s.width > s.height
            // What is drawn: the screen itself, or the screen turned a quarter clockwise.
            val shownW = if (turn) s.height else s.width
            val shownH = if (turn) s.width else s.height
            val picture = livePicture(s.id, edge = 1280, periodMs = 200, controls = controls, turn = turn)
            var box by remember { mutableStateOf(IntSize.Zero) }
            // From a point in the picture to the screen's own pixels.
            fun toScreen(p: androidx.compose.ui.geometry.Offset): Pair<Int, Int>? {
                if (box.width <= 0 || box.height <= 0) return null
                val u = p.x / box.width * shownW
                val v = p.y / box.height * shownH
                val x = if (turn) v else u
                val y = if (turn) s.height - 1 - u else v
                return x.toInt().coerceIn(0, s.width - 1) to y.toInt().coerceIn(0, s.height - 1)
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .aspectRatio(shownW.toFloat() / shownH.coerceAtLeast(1), matchHeightConstraintsFirst = shownH >= shownW)
                        .onSizeChanged { box = it }
                        .pointerInput(s.id, s.width, s.height) {
                            detectTapGestures(
                                onTap = { p -> toScreen(p)?.let { (x, y) -> act { controls.touch(s.id, x, y, x, y, 40) } } },
                                onLongPress = { p -> toScreen(p)?.let { (x, y) -> act { controls.touch(s.id, x, y, x, y, 700) } } },
                            )
                        }
                        .pointerInput(s.id, s.width, s.height) {
                            // A drag on the picture is a swipe on the screen, from where it started to where it ended.
                            var from = androidx.compose.ui.geometry.Offset.Zero
                            var to = androidx.compose.ui.geometry.Offset.Zero
                            var startedAt = 0L
                            detectDragGestures(
                                onDragStart = { p -> from = p; to = p; startedAt = System.currentTimeMillis() },
                                onDrag = { change, amount -> change.consume(); to += amount },
                                onDragEnd = {
                                    val a = toScreen(from)
                                    val b = toScreen(to)
                                    if (a != null && b != null) {
                                        val ms = (System.currentTimeMillis() - startedAt).toInt().coerceIn(80, 2000)
                                        act { controls.touch(s.id, a.first, a.second, b.first, b.second, ms) }
                                    }
                                },
                            )
                        },
                ) {
                    if (picture != null) {
                        Image(picture, contentDescription = "Live view of background screen ${s.id}", contentScale = ContentScale.FillBounds, modifier = Modifier.matchParentSize())
                    } else {
                        Text("Waiting for a picture…", color = Aurora.InkFaint, modifier = Modifier.align(Alignment.Center))
                    }
                }
            }
            Text(
                problem?.let { "Couldn't send that: $it" }
                    ?: "Tap, hold or swipe on the picture to play. The agent keeps working on it meanwhile.",
                style = MaterialTheme.typography.labelSmall,
                color = if (problem != null) Aurora.Danger else Aurora.InkFaint,
                maxLines = 3,
                modifier = Modifier.padding(top = 4.dp),
            )
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { act { controls.key(s.id, 4) } }) { Text("Back", color = Aurora.Cyan) }
                if (s.pkg != null) {
                    TextButton(enabled = !busy, onClick = { busy = true; act { try { controls.restart(s.id) } finally { busy = false } } }) {
                        Text("Restart app", color = Aurora.Cyan)
                    }
                }
                TextButton(enabled = !busy, onClick = { busy = true; act { try { controls.rotate(s.id) } finally { busy = false } } }) {
                    Text("Rotate", color = Aurora.Cyan)
                }
                Spacer(Modifier.width(1.dp).weight(1f))
                TextButton(onClick = { controls.stop(s.id); onDismiss() }) { Text("Close", color = Aurora.Danger) }
            }
        }
    }
}
