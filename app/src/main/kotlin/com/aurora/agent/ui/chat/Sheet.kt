package com.aurora.agent.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aurora.agent.ui.theme.Aurora
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A bottom panel that closes with a swipe down, a tap outside, the back gesture, or a close button.
 *
 * Swiping down works from the handle, from any part of the panel that does not scroll, and from a list
 * that is already scrolled to its top (the panel follows the finger). A fling *inside* a long list never
 * closes it: only a finger that is dragging moves the panel, and the list's own momentum stops at the
 * top. Release past about a quarter of the panel (or 96 dp, whichever is smaller) or with a quick
 * downward flick and the panel slides away; otherwise it springs back.
 *
 * [heightFraction] makes it a fixed share of the screen (good for long lists); null sizes it to its
 * content, up to almost the whole screen. [dragToDismiss] false keeps it in place (a sheet that must
 * stay open while something runs).
 */
@Composable
fun AuroraSheet(
    onDismiss: () -> Unit,
    heightFraction: Float? = null,
    dragToDismiss: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val appear = remember { MutableTransitionState(false).apply { targetState = true } }
        val noRipple = remember { MutableInteractionSource() }
        val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.94f).dp
        val density = LocalDensity.current
        val scope = rememberCoroutineScope()
        val dismissNow by rememberUpdatedState(onDismiss)
        val canDrag by rememberUpdatedState(dragToDismiss)

        // How far the panel is pulled down, in pixels. 0 = resting.
        var pull by remember { mutableFloatStateOf(0f) }
        var panelHeight by remember { mutableIntStateOf(0) }
        var settleJob by remember { mutableStateOf<Job?>(null) }
        val flickVelocity = with(density) { 900.dp.toPx() }
        val maxThreshold = with(density) { 96.dp.toPx() }

        fun threshold(): Float = if (panelHeight > 0) minOf(maxThreshold, panelHeight * 0.25f) else maxThreshold

        fun settle(velocity: Float) {
            settleJob?.cancel()
            settleJob = scope.launch {
                val close = canDrag && pull > 0f && (pull > threshold() || velocity > flickVelocity)
                if (close) {
                    val target = max(panelHeight.toFloat(), pull + 1f)
                    animate(pull, target, initialVelocity = velocity.coerceAtLeast(0f), animationSpec = tween(180)) { v, _ -> pull = v }
                    dismissNow()
                    // A caller that refuses to close leaves the sheet composed: bring it back. A caller that
                    // closes removes it, which cancels this coroutine before the delay ends.
                    delay(250)
                }
                animate(pull, 0f, initialVelocity = velocity, animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)) { v, _ -> pull = v }
            }
        }

        fun dragBy(delta: Float) {
            if (!canDrag) return
            settleJob?.cancel()
            pull = (pull + delta).coerceAtLeast(0f)
        }

        val nested = remember {
            object : NestedScrollConnection {
                // Dragging back up while the panel is pulled down: lift the panel before the list scrolls.
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (source != NestedScrollSource.UserInput || available.y >= 0f || pull <= 0f) return Offset.Zero
                    val used = max(available.y, -pull)
                    dragBy(used)
                    return Offset(0f, used)
                }

                // The list is at its top and the finger keeps pulling down: the panel follows.
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    if (source != NestedScrollSource.UserInput || available.y <= 0f || !canDrag) return Offset.Zero
                    dragBy(available.y)
                    return Offset(0f, available.y)
                }

                // The finger lifted while the panel was pulled: decide here and keep the list from flinging.
                override suspend fun onPreFling(available: Velocity): Velocity {
                    if (pull <= 0f) return Velocity.Zero
                    settle(available.y)
                    return available
                }
            }
        }
        val dragState = rememberDraggableState { delta -> dragBy(delta) }

        Box(
            Modifier
                .fillMaxSize()
                .clickable(interactionSource = noRipple, indication = null, onClick = onDismiss)
                .statusBarsPadding(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            AnimatedVisibility(
                visibleState = appear,
                enter = slideInVertically(tween(220)) { it / 3 } + fadeIn(tween(180)),
            ) {
                val panelShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
                Column(
                    Modifier
                        .offset { IntOffset(0, pull.roundToInt()) }
                        .fillMaxWidth()
                        .then(if (heightFraction != null) Modifier.fillMaxHeight(heightFraction) else Modifier.heightIn(max = maxHeight))
                        .onSizeChanged { panelHeight = it.height }
                        .clip(panelShape)
                        .background(Color(0xFF0C0719), panelShape)
                        // Taps inside the panel must not reach the dismiss area behind it.
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                        // Lists inside report their leftover drag here, so pulling down at the top moves the panel.
                        .nestedScroll(nested)
                        // Drags on parts that do not scroll (the handle, titles, buttons) move the panel directly.
                        .draggable(
                            state = dragState,
                            orientation = Orientation.Vertical,
                            enabled = dragToDismiss,
                            onDragStopped = { velocity -> settle(velocity) },
                        )
                        .navigationBarsPadding()
                        .imePadding(),
                ) {
                    // A tall, full-width grab zone: the visible pill is small, the touch target is not.
                    Box(
                        Modifier.fillMaxWidth().height(28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .size(width = 44.dp, height = 5.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Aurora.InkFaint.copy(alpha = if (pull > 0f) 0.85f else 0.5f)),
                        )
                    }
                    content()
                }
            }
        }
    }
}
