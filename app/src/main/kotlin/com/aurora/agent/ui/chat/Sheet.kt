package com.aurora.agent.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aurora.agent.ui.theme.Aurora

/**
 * A bottom panel that only closes when you mean it: tap outside, the back gesture, or a close
 * button. Unlike Material's ModalBottomSheet it has no drag-to-dismiss, so flinging a long list
 * never closes it, and no sheet nested-scroll in the way, so lists scroll at full speed.
 *
 * [heightFraction] makes it a fixed share of the screen (good for long lists); null sizes it to
 * its content, up to almost the whole screen.
 */
@Composable
fun AuroraSheet(
    onDismiss: () -> Unit,
    heightFraction: Float? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val appear = remember { MutableTransitionState(false).apply { targetState = true } }
        val noRipple = remember { MutableInteractionSource() }
        val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.94f).dp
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
                        .fillMaxWidth()
                        .then(if (heightFraction != null) Modifier.fillMaxHeight(heightFraction) else Modifier.heightIn(max = maxHeight))
                        .clip(panelShape)
                        .background(Color(0xFF0C0719), panelShape)
                        // Taps inside the panel must not reach the dismiss area behind it.
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                        .navigationBarsPadding()
                        .imePadding(),
                ) {
                    Box(
                        Modifier
                            .padding(top = 10.dp, bottom = 8.dp)
                            .size(width = 40.dp, height = 4.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Aurora.InkFaint.copy(alpha = 0.5f))
                            .align(Alignment.CenterHorizontally),
                    )
                    content()
                }
            }
        }
    }
}
