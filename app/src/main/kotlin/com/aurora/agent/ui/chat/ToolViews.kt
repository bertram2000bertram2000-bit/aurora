package com.aurora.agent.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.ToolStatus
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass

private const val OUTPUT_PREVIEW_CHARS = 900

private fun statusColor(s: ToolStatus): Color = when (s) {
    ToolStatus.RUNNING -> Aurora.Cyan
    ToolStatus.AWAITING_APPROVAL -> Aurora.Amber
    ToolStatus.DONE -> Aurora.Mint
    ToolStatus.ERROR -> Aurora.Danger
    ToolStatus.DENIED -> Aurora.Danger
}

@Composable
private fun StatusBadge(status: ToolStatus) {
    val c = statusColor(status)
    Box(
        Modifier
            .size(30.dp)
            .background(c.copy(alpha = 0.16f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        when (status) {
            ToolStatus.RUNNING -> CircularProgressIndicator(
                modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = c,
            )
            ToolStatus.AWAITING_APPROVAL -> Icon(Icons.Default.Lock, null, tint = c, modifier = Modifier.size(16.dp))
            ToolStatus.DONE -> Icon(Icons.Default.Check, null, tint = c, modifier = Modifier.size(17.dp))
            ToolStatus.ERROR -> Icon(Icons.Default.Warning, null, tint = c, modifier = Modifier.size(16.dp))
            ToolStatus.DENIED -> Icon(Icons.Default.Close, null, tint = c, modifier = Modifier.size(16.dp))
        }
    }
}

/** One tool call. Collapsed: name and one-line summary. Expanded: arguments, diff, output. */
@Composable
fun ToolCard(
    block: ToolBlock,
    onDecision: (String, Boolean) -> Unit,
    onUndo: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // 0 = automatic (open while waiting for approval), 1 = user opened, 2 = user closed
    var pref by rememberSaveable(block.id) { mutableIntStateOf(0) }
    val awaiting = block.status == ToolStatus.AWAITING_APPROVAL
    val expanded = when (pref) {
        1 -> true
        2 -> false
        else -> awaiting
    }

    Column(
        modifier
            .fillMaxWidth()
            .glass(
                RoundedCornerShape(16.dp),
                tint = 0.5f,
                glow = if (awaiting) Aurora.Amber else null,
            )
            .animateContentSize(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { pref = if (expanded) 2 else 1 }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusBadge(block.status)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    block.name,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = Aurora.Ink,
                )
                Text(
                    block.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = Aurora.InkDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Chevron(expanded)
        }

        if (expanded) {
            Column(
                Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SectionLabel("Arguments")
                CodeSurface(block.args)

                if (block.diff.isNotEmpty()) {
                    SectionLabel("Changes")
                    DiffView(block.diff)
                }

                if (block.output.isNotBlank()) {
                    SectionLabel("Output")
                    ExpandableOutput(block.output)
                }

                if (awaiting) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                    ) {
                        PillButton("Deny", { onDecision(block.id, false) }, filled = false)
                        PillButton("Approve", { onDecision(block.id, true) })
                    }
                }

                if (block.undoId != null && block.status == ToolStatus.DONE) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        if (block.undone) {
                            Text("Undone", style = MaterialTheme.typography.labelMedium, color = Aurora.InkFaint)
                        } else {
                            PillButton("Undo", { onUndo(block.id) }, filled = false, color = Aurora.Amber)
                        }
                    }
                }

                block.durationMs?.let {
                    Text(
                        "%.1f s".format(it / 1000.0),
                        style = MaterialTheme.typography.labelSmall,
                        color = Aurora.InkFaint,
                    )
                }
            }
        }
    }
}

@Composable
private fun ExpandableOutput(output: String) {
    var all by remember { mutableStateOf(false) }
    val long = output.length > OUTPUT_PREVIEW_CHARS
    val shown = if (all || !long) output else output.take(OUTPUT_PREVIEW_CHARS) + "\n…"
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CodeSurface(shown)
        if (long) {
            Text(
                if (all) "Show less" else "Show more",
                style = MaterialTheme.typography.labelMedium,
                color = Aurora.Cyan,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { all = !all }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun DiffView(lines: List<DiffLine>) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Aurora.CodeBg)
            .horizontalScroll(rememberScrollState()),
    ) {
        lines.forEach { l ->
            val (bg, fg, sign) = when (l.kind) {
                DiffLine.Kind.ADD -> Triple(Aurora.Mint.copy(alpha = 0.14f), Aurora.Mint, "+ ")
                DiffLine.Kind.REMOVE -> Triple(Aurora.Danger.copy(alpha = 0.14f), Aurora.Danger, "- ")
                DiffLine.Kind.CONTEXT -> Triple(Color.Transparent, Aurora.InkFaint, "  ")
                DiffLine.Kind.GAP -> Triple(Color.White.copy(alpha = 0.04f), Aurora.Violet, "")
            }
            Text(
                sign + l.text,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = fg,
                softWrap = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(bg)
                    .padding(horizontal = 10.dp, vertical = 2.dp),
            )
        }
    }
}

/** Tool calls from one model response. A single call is just a card; several share a header. */
@Composable
fun ToolGroup(
    blocks: List<ToolBlock>,
    onDecision: (String, Boolean) -> Unit,
    onUndo: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (blocks.size == 1) {
        ToolCard(blocks[0], onDecision, onUndo, modifier)
        return
    }
    val active = blocks.any { it.status == ToolStatus.RUNNING || it.status == ToolStatus.AWAITING_APPROVAL }
    val done = blocks.count { it.status == ToolStatus.DONE }
    var pref by rememberSaveable(blocks.first().id) { mutableIntStateOf(0) }
    val expanded = when (pref) {
        1 -> true
        2 -> false
        else -> active
    }

    Column(
        modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(18.dp), tint = 0.35f)
            .animateContentSize(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { pref = if (expanded) 2 else 1 }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (active) PulseDot(Aurora.Cyan) else StaticDot(Aurora.Mint)
            Spacer(Modifier.width(10.dp))
            Text(
                if (active) "${blocks.size} tool calls · $done done" else "Ran ${blocks.size} tools",
                style = MaterialTheme.typography.labelMedium,
                color = Aurora.Ink,
                modifier = Modifier.weight(1f),
            )
            Chevron(expanded)
        }
        if (expanded) {
            Column(
                Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                blocks.forEach { b -> key(b.id) { ToolCard(b, onDecision, onUndo) } }
            }
        }
    }
}
