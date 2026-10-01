package com.aurora.agent.ui.debug

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.agent.provider.DebugLog
import com.aurora.agent.ui.chat.PillButton
import com.aurora.agent.ui.chat.StaticDot
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class Filter(val label: String) { ALL("All"), PROBLEMS("Problems"), HTTP("Requests"), RETRY("Retries"), TOOLS("Tools") }

private fun levelColor(l: DebugLog.Level): Color = when (l) {
    DebugLog.Level.INFO -> Aurora.Cyan
    DebugLog.Level.WARN -> Aurora.Amber
    DebugLog.Level.ERROR -> Aurora.Danger
}

/**
 * The debug log: every model request (status, timing, request ids, raw errors, the request body
 * of failures), every retry and why, tool failures, Termux problems and crashes. Each entry can be
 * copied, and the whole log exported, for a bug report.
 */
@Composable
fun DebugScreen(onBack: () -> Unit) {
    val all by DebugLog.entries.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf(Filter.ALL) }
    var confirmClear by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val shown = remember(all, filter) {
        all.asReversed().filter { e ->
            when (filter) {
                Filter.ALL -> true
                Filter.PROBLEMS -> e.level != DebugLog.Level.INFO
                Filter.HTTP -> e.kind == "http" || e.kind == "stream" || e.kind == "models"
                Filter.RETRY -> e.kind == "retry" || e.kind == "run"
                Filter.TOOLS -> e.kind == "tool" || e.kind == "termux" || e.kind == "rewind"
            }
        }
    }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            scope.launch {
                message = withContext(Dispatchers.IO) {
                    runCatching {
                        val out = context.contentResolver.openOutputStream(uri) ?: error("Can't open the file")
                        out.use { it.write(DebugLog.format(all).toByteArray(Charsets.UTF_8)) }
                        "Exported ${all.size} entries."
                    }.getOrElse { "Export failed: ${it.message}" }
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Aurora.Ink)
            }
            Spacer(Modifier.width(4.dp))
            Text("Debug log", style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm), modifier = Modifier.weight(1f))
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PillButton("Copy shown", {
                clipboard.setText(AnnotatedString(DebugLog.format(shown.asReversed())))
                message = "Copied ${shown.size} entries."
            }, filled = false)
            PillButton("Export", { exporter.launch("aurora-debug.txt") }, filled = false)
            PillButton("Clear", { confirmClear = true }, filled = false, color = Aurora.Danger)
        }
        message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = Aurora.Mint, modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp))
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(Filter.entries.toList(), key = { it.name }) { f ->
                val selected = f == filter
                Text(
                    f.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) Color.White else Aurora.InkDim,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .then(if (selected) Modifier.background(Aurora.Accent) else Modifier.glass(RoundedCornerShape(50), tint = 0.4f))
                        .clickable { filter = f }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (shown.isEmpty()) {
                item(key = "empty") {
                    Text(
                        "Nothing logged yet. Requests, retries, tool failures and crashes appear here.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Aurora.InkFaint,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }
            items(shown, key = { it.id }) { e ->
                EntryCard(e, onCopy = {
                    clipboard.setText(AnnotatedString(DebugLog.format(listOf(e))))
                    message = "Copied entry."
                })
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = Color(0xFF140C28),
            titleContentColor = Aurora.Ink,
            textContentColor = Aurora.InkDim,
            title = { Text("Clear the debug log?") },
            text = { Text("All logged requests, retries and errors are deleted from this phone.") },
            confirmButton = {
                TextButton(onClick = {
                    DebugLog.clear()
                    confirmClear = false
                }) { Text("Clear", color = Aurora.Danger) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel", color = Aurora.InkDim) } },
        )
    }
}

private val timeFormat = SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault())

@Composable
private fun EntryCard(e: DebugLog.Entry, onCopy: () -> Unit) {
    var open by rememberSaveable(e.id) { mutableStateOf(false) }
    val color = levelColor(e.level)
    Column(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(14.dp), tint = 0.55f, glow = if (e.level == DebugLog.Level.ERROR) Aurora.Danger else null)
            .clickable { open = !open }
            .animateContentSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StaticDot(color, Modifier.size(8.dp))
            Spacer(Modifier.width(8.dp))
            Text(e.kind.uppercase(), style = MaterialTheme.typography.labelSmall, color = color)
            Spacer(Modifier.width(8.dp))
            Text(timeFormat.format(Date(e.time)), style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint, modifier = Modifier.weight(1f))
            if (open) {
                Text(
                    "Copy",
                    style = MaterialTheme.typography.labelMedium,
                    color = Aurora.Cyan,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onCopy).padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        Text(
            e.title,
            style = MaterialTheme.typography.bodyMedium,
            color = Aurora.Ink,
            maxLines = if (open) Int.MAX_VALUE else 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (open) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    e.fields.forEach { (k, v) ->
                        Row {
                            Text(k, style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint, modifier = Modifier.width(110.dp))
                            Text(v, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, color = Aurora.InkDim)
                        }
                    }
                    e.details?.let { d ->
                        Box(
                            Modifier
                                .padding(top = 6.dp)
                                .fillMaxWidth()
                                .heightIn(max = 420.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Aurora.CodeBg)
                                .verticalScroll(rememberScrollState())
                                .horizontalScroll(rememberScrollState())
                                .padding(10.dp),
                        ) {
                            Text(
                                if (d.length > 60_000) d.take(60_000) + "\n… (copy the entry for the rest)" else d,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = Aurora.Ink,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}
