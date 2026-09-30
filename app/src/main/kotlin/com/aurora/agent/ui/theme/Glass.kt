package com.aurora.agent.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * Frosted-glass panel: dark tint for legibility, a faint white sheen on top, and a
 * gradient hairline border. [glow] tints the border for active or attention states.
 */
fun Modifier.glass(
    shape: Shape = RoundedCornerShape(20.dp),
    tint: Float = 0.62f,
    glow: Color? = null,
): Modifier = this
    .clip(shape)
    .background(Aurora.Panel.copy(alpha = tint), shape)
    .background(
        Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.085f), Color.White.copy(alpha = 0.02f))),
        shape,
    )
    .border(
        1.dp,
        if (glow != null) {
            Brush.verticalGradient(listOf(glow.copy(alpha = 0.75f), glow.copy(alpha = 0.22f)))
        } else {
            Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.20f), Color.White.copy(alpha = 0.05f)))
        },
        shape,
    )
