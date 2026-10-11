package com.aurora.agent.ui.chat

import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.ToolStatus
import com.aurora.agent.tools.ToolControl
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.delay

private const val OUTPUT_PREVIEW_CHARS = 900

/** Everything a tool card can ask the chat to do. */
class ToolActions(
    val onDecision: (String, Boolean) -> Unit,
    val onUndo: (String) -> Unit,
    val onControl: (String, ToolControl) -> Unit,
    val onStopJob: (String) -> Unit,
    val onOpenAgent: (String) -> Unit,
    /** Answer to an ask_user card (null = skip). */
    val onAnswer: (String, String?) -> Unit,
)

/** Job ids of calls whose tools can't be backgrounded (the job tools themselves). */
private val NOT_BACKGROUNDABLE = setOf("job_output", "stop_job", "list_jobs")

private fun jobRunning(b: ToolBlock) = b.status == ToolStatus.BACKGROUND && b.jobState == "running"

private fun statusColor(b: ToolBlock): Color = when (b.status) {
    ToolStatus.RUNNING -> Aurora.Cyan
    ToolStatus.AWAITING_APPROVAL -> Aurora.Amber
    ToolStatus.DONE -> Aurora.Mint
    ToolStatus.ERROR -> Aurora.Danger
    ToolStatus.DENIED -> Aurora.Danger
    ToolStatus.BACKGROUND -> when (b.jobState) {
        "running" -> Aurora.Violet
        "done" -> Aurora.Mint
        "failed" -> Aurora.Danger
        else -> Aurora.InkFaint
    }
}

@Composable
private fun StatusBadge(block: ToolBlock) {
    val c = statusColor(block)
    Box(
        Modifier
            .size(30.dp)
            .background(c.copy(alpha = 0.16f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        when (block.status) {
            ToolStatus.RUNNING -> CircularProgressIndicator(
                modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = c,
            )
            ToolStatus.AWAITING_APPROVAL -> Icon(Icons.Default.Lock, null, tint = c, modifier = Modifier.size(16.dp))
            ToolStatus.DONE -> Icon(Icons.Default.Check, null, tint = c, modifier = Modifier.size(17.dp))
            ToolStatus.ERROR -> Icon(Icons.Default.Warning, null, tint = c, modifier = Modifier.size(16.dp))
            ToolStatus.DENIED -> Icon(Icons.Default.Close, null, tint = c, modifier = Modifier.size(16.dp))
            ToolStatus.BACKGROUND -> when (block.jobState) {
                "running" -> CircularProgressIndicator(
                    modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = c,
                )
                "done" -> Icon(Icons.Default.Check, null, tint = c, modifier = Modifier.size(17.dp))
                "failed" -> Icon(Icons.Default.Warning, null, tint = c, modifier = Modifier.size(16.dp))
                else -> Icon(Icons.Default.Close, null, tint = c, modifier = Modifier.size(16.dp))
            }
        }
    }
}

/** Seconds since [startedAt], ticking while [active]. */
@Composable
private fun elapsedSeconds(startedAt: Long, active: Boolean): Long {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active, startedAt) {
        while (active) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    return if (startedAt > 0) ((now - startedAt) / 1000).coerceAtLeast(0) else 0
}

private fun clock(secs: Long): String = if (secs < 60) "${secs}s" else "${secs / 60}m ${secs % 60}s"

@Composable
private fun MiniAction(label: String, color: Color, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = color,
        modifier = Modifier
            .clip(shape)
            .border(1.dp, color.copy(alpha = 0.55f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

/** One tool call. Collapsed: name and one-line summary. Expanded: arguments, diff, output. */
@Composable
fun ToolCard(
    block: ToolBlock,
    actions: ToolActions,
    modifier: Modifier = Modifier,
) {
    // A finished artifact call is shown as the artifact itself.
    val artifactRef = block.artifactRef
    if (artifactRef != null && block.status == ToolStatus.DONE) {
        ArtifactCard(artifactRef, modifier)
        return
    }
    val onDecision = actions.onDecision
    val onUndo = actions.onUndo
    // 0 = automatic (open while waiting for approval), 1 = user opened, 2 = user closed
    var pref by rememberSaveable(block.id) { mutableIntStateOf(0) }
    val asking = isOpenQuestion(block)
    val awaiting = block.status == ToolStatus.AWAITING_APPROVAL || asking
    // An open question always shows its form: it can't be answered while collapsed.
    val expanded = asking || when (pref) {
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
            StatusBadge(block)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        block.name,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = Aurora.Ink,
                    )
                    if (block.status == ToolStatus.BACKGROUND && block.jobId != null) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "BG · ${block.jobId} · ${block.jobState ?: "running"}" + if (block.durable && block.jobState == "running") " · keeps running if you close Aurora" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = statusColor(block),
                            modifier = Modifier
                                .background(statusColor(block).copy(alpha = 0.14f), RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
                Text(
                    block.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = Aurora.InkDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val live = block.status == ToolStatus.RUNNING || jobRunning(block)
            if (live) {
                val secs = elapsedSeconds(block.startedAt, live)
                Text(
                    clock(secs),
                    style = MaterialTheme.typography.labelSmall,
                    color = Aurora.InkFaint,
                    modifier = Modifier.padding(end = 6.dp),
                )
            }
            Chevron(expanded)
        }

        // Controls stay visible without expanding: they matter most while something is slow.
        val running = block.status == ToolStatus.RUNNING
        val showControls = (running || jobRunning(block) || block.agentChatId != null) &&
            !(asking && block.status == ToolStatus.BACKGROUND) &&
            !block.id.startsWith("writing_")
        if (showControls) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 52.dp, end = 12.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                block.agentChatId?.let { chat -> MiniAction("Open subagent", Aurora.Magenta) { actions.onOpenAgent(chat) } }
                if (running && block.name !in NOT_BACKGROUNDABLE) {
                    MiniAction(if (asking) "Answer later" else "Background", Aurora.Violet) { actions.onControl(block.id, ToolControl.BACKGROUND) }
                }
                if (running && !asking) MiniAction("Stop", Aurora.Danger) { actions.onControl(block.id, ToolControl.STOP) }
                if (jobRunning(block)) block.jobId?.let { job -> MiniAction("Stop job", Aurora.Danger) { actions.onStopJob(job) } }
            }
        }

        // What the model was shown (satellite views, photos): the user sees the same pictures.
        if (block.images.isNotEmpty()) {
            ToolImages(block.images, Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp))
        }

        // Files the call shared with the user (show_file): embeds the user can open or share.
        if (block.files.isNotEmpty()) {
            FileEmbeds(block.files, Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp))
        }

        // An install waiting for credentials or a sign-in: one tap to the connector's setup page.
        if (block.name == "connector_install" && block.status == ToolStatus.RUNNING) {
            val context = LocalContext.current
            val hub = remember { com.aurora.agent.data.AppGraph.connectors(context) }
            val pending by hub.store.pendingSetups.collectAsStateWithLifecycle()
            val target = pending[block.id]
            if (target != null) {
                val label = hub.store.get(target)?.label ?: "connector"
                Row(
                    Modifier.fillMaxWidth().padding(start = 52.dp, end = 12.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MiniAction("Set up $label", Aurora.Amber) { com.aurora.agent.connectors.ConnectorNav.open.value = target }
                }
            }
        }

        // Reading outside the workspace needs Android's All files access: offer it right here.
        if (block.status == ToolStatus.ERROR && block.output.contains("All files access")) {
            val context = LocalContext.current
            Row(
                Modifier.fillMaxWidth().padding(start = 52.dp, end = 12.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MiniAction("Allow all files access", Aurora.Cyan) { openAllFilesAccess(context) }
            }
        }

        if (expanded) {
            Column(
                Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (asking) {
                    QuestionForm(block, actions.onAnswer)
                } else if (block.name == "ask_user") {
                    val qs = remember(block.args) { parseQuestions(block.args) }
                    qs.forEach { q -> Text("• " + q.question, style = MaterialTheme.typography.bodyMedium, color = Aurora.InkDim) }
                } else {
                    SectionLabel("Arguments")
                    // Stored as the model sent it (compact); indented here, only when the card is opened.
                    val shown = remember(block.args) { prettyJson(block.args) }
                    CodeSurface(shown)
                }

                if (block.diff.isNotEmpty()) {
                    SectionLabel("Changes")
                    DiffView(block.diff)
                }

                if (block.output.isNotBlank()) {
                    SectionLabel(if (block.status == ToolStatus.BACKGROUND) "Reported to the model" else "Output")
                    // What a background start tells the model is a sentence, not program output: let it wrap.
                    ExpandableOutput(block.output, wrap = block.status == ToolStatus.BACKGROUND)
                }

                block.jobOutput?.let { out ->
                    SectionLabel("Job output")
                    ExpandableOutput(out)
                }
                if (block.status == ToolStatus.BACKGROUND && block.jobState == "lost") {
                    Text(
                        "Aurora was closed while this job ran inside Aurora, so its result is gone. (Commands the AI starts in the background now keep running in Termux and are picked up again.)",
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.InkFaint,
                    )
                }

                // Only real permission prompts get Approve/Deny. An open question (ask_user) is answered
                // with its own form; approving or denying it did nothing, since nothing waits for a decision.
                if (block.status == ToolStatus.AWAITING_APPROVAL && !asking) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                    ) {
                        PillButton("Deny", { onDecision(block.id, false) }, filled = false)
                        // Connector actions can be allowed for good, like "Always allow" in other assistants.
                        if (block.name == "connector_call" || block.name == "connector_request") {
                            val context = LocalContext.current
                            PillButton("Always allow", {
                                val hub = com.aurora.agent.data.AppGraph.connectors(context)
                                com.aurora.agent.tools.ConnectorTools.targetOf(hub, block.name, block.args)?.let { (inst, action, _) ->
                                    hub.store.update(inst.id) { it.copy(toolPolicies = it.toolPolicies + (action to com.aurora.agent.connectors.Policy.ALLOW)) }
                                }
                                onDecision(block.id, true)
                            }, filled = false, color = Aurora.Cyan)
                        }
                        PillButton("Approve", { onDecision(block.id, true) })
                    }
                }

                if (block.undoId != null && (block.status == ToolStatus.DONE || (block.status == ToolStatus.BACKGROUND && block.jobState != "running"))) {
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
private fun ExpandableOutput(output: String, wrap: Boolean = false) {
    var all by remember { mutableStateOf(false) }
    val long = output.length > OUTPUT_PREVIEW_CHARS
    val shown = if (all || !long) output else output.take(OUTPUT_PREVIEW_CHARS) + "\n…"
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CodeSurface(shown, wrap = wrap)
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
    actions: ToolActions,
    modifier: Modifier = Modifier,
) {
    // Artifacts are the result, not a step: they always show in full, after the other calls.
    // Maps likewise: the call's line, then the map.
    val artifacts = blocks.filter { (it.artifactRef != null || it.map != null) && it.status == ToolStatus.DONE }
    if (artifacts.isNotEmpty()) {
        val rest = blocks - artifacts.toSet()
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (rest.isNotEmpty()) ToolGroup(rest, actions)
            artifacts.forEach { b ->
                key(b.id) {
                    val ref = b.artifactRef
                    val map = b.map
                    if (ref != null) {
                        ArtifactCard(ref)
                    } else if (map != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            ToolCard(b, actions)
                            MapCard(map, b.summary)
                        }
                    }
                }
            }
        }
        return
    }
    if (blocks.size == 1) {
        ToolCard(blocks[0], actions, modifier)
        return
    }
    val active = blocks.any { it.status == ToolStatus.RUNNING || it.status == ToolStatus.AWAITING_APPROVAL }
    val done = blocks.count { it.status == ToolStatus.DONE || it.status == ToolStatus.BACKGROUND }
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
            val bg = blocks.count { jobRunning(it) }
            Text(
                when {
                    active -> "${blocks.size} tool calls · $done done"
                    bg > 0 -> "Ran ${blocks.size} tools · $bg in background"
                    else -> "Ran ${blocks.size} tools"
                },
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
                blocks.forEach { b -> key(b.id) { ToolCard(b, actions) } }
            }
        }
    }
}

/** Opens Android's "All files access" page for Aurora (the general list if that page isn't available). */
fun openAllFilesAccess(context: android.content.Context) {
    runCatching {
        context.startActivity(
            android.content.Intent(
                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                android.net.Uri.fromParts("package", context.packageName, null),
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure {
        runCatching {
            context.startActivity(
                android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

/** A row of the pictures a tool produced, decoded off the main thread. */
@Composable
private fun ToolImages(images: List<com.aurora.agent.model.Attachment>, modifier: Modifier = Modifier) {
    var big by remember { mutableStateOf<String?>(null) }
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        images.forEach { a ->
            val bmp by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, a.uri) {
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        val path = android.net.Uri.parse(a.uri).path ?: return@runCatching null
                        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
                        android.graphics.BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
                    }.getOrNull()
                }
            }
            Box(
                Modifier.size(132.dp).clip(RoundedCornerShape(12.dp)).background(Aurora.CodeBg).clickable { big = a.uri },
                contentAlignment = Alignment.Center,
            ) {
                val b = bmp
                if (b != null) {
                    androidx.compose.foundation.Image(b, a.name, contentScale = androidx.compose.ui.layout.ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else {
                    Text("…", color = Aurora.InkFaint)
                }
            }
        }
    }
    big?.let { uri ->
        val full by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, uri) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { android.net.Uri.parse(uri).path?.let { android.graphics.BitmapFactory.decodeFile(it)?.asImageBitmap() } }.getOrNull()
            }
        }
        androidx.compose.ui.window.Dialog(onDismissRequest = { big = null }) {
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color.Black).clickable { big = null }, contentAlignment = Alignment.Center) {
                val f = full
                if (f != null) {
                    androidx.compose.foundation.Image(f, null, contentScale = androidx.compose.ui.layout.ContentScale.Fit, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

/** Indented JSON for reading, with "/" left as is (org.json writes it as "\/"). The text itself as it is when it isn't JSON. */
private fun prettyJson(raw: String): String =
    runCatching { org.json.JSONObject(raw.ifBlank { "{}" }).toString(2).replace("\\/", "/") }.getOrDefault(raw)
