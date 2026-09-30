package com.aurora.agent.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.delay

/**
 * Collapsible reasoning block. Open while it streams, collapses to "Thought for Ns" when the
 * model moves on. Tapping overrides the automatic behaviour for that block.
 */
@Composable
fun ThinkingBlockView(block: ThinkingBlock, modifier: Modifier = Modifier) {
    // 0 = automatic, 1 = user opened, 2 = user closed
    var pref by rememberSaveable(block.id) { mutableIntStateOf(0) }
    val expanded = when (pref) {
        1 -> true
        2 -> false
        else -> block.streaming
    }

    val elapsedMs by produceState(
        initialValue = block.durationMs ?: (System.currentTimeMillis() - block.startedAt),
        block.streaming, block.durationMs,
    ) {
        if (block.streaming) {
            while (true) {
                value = System.currentTimeMillis() - block.startedAt
                delay(500)
            }
        } else {
            value = block.durationMs ?: value
        }
    }
    val seconds = (elapsedMs / 1000).toInt()
    val label = when {
        block.redacted != null -> "Thinking (encrypted by the provider)"
        block.streaming -> "Thinking… ${seconds}s"
        seconds < 1 -> "Thought briefly"
        else -> "Thought for ${seconds}s"
    }

    Column(
        modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(16.dp), tint = 0.45f, glow = if (block.streaming) Aurora.Violet else null)
            .animateContentSize(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { pref = if (expanded) 2 else 1 }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (block.streaming) {
                PulseDot(Aurora.Violet)
            } else {
                StaticDot(Aurora.InkFaint)
            }
            Spacer(Modifier.width(10.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = if (block.streaming) Aurora.Ink else Aurora.InkDim,
                modifier = Modifier.weight(1f),
            )
            Chevron(expanded)
        }
        if (expanded) {
            val scroll = rememberScrollState()
            LaunchedEffect(block.text.length, block.streaming) {
                if (block.streaming) scroll.scrollTo(scroll.maxValue)
            }
            Text(
                block.text,
                style = MaterialTheme.typography.bodySmall,
                fontStyle = FontStyle.Italic,
                color = Aurora.InkDim,
                modifier = Modifier
                    .padding(start = 14.dp, end = 14.dp, bottom = 12.dp)
                    .heightIn(max = 220.dp)
                    .verticalScroll(scroll),
            )
        }
    }
}
