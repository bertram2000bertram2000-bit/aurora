package com.aurora.agent.ui.plugins

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.aurora.agent.model.ToolResult
import com.aurora.agent.plugins.PluginCall
import com.aurora.agent.plugins.PluginRegistry
import com.aurora.agent.ui.chat.AuroraSheet
import com.aurora.agent.ui.theme.Aurora
import kotlinx.coroutines.launch

/** One user-started plugin call: a quick-action chip or a page button. */
data class PluginCallRequest(val pluginId: String, val tool: String, val args: String, val label: String)

/** How much of a run's output the sheet shows. */
private const val OUTPUT_SHOWN = 20_000

/**
 * The shared host for a call the user started. It applies the same decisions the chat does
 * ([PluginCall.decide]): a disabled plugin, safe mode or the boot window show the reason; the first
 * run of an AI-authored plugin shows the same preview the chat's approval card shows and marks the
 * code approved when the user says run. The result sheet offers Copy, like a tool card.
 */
@Composable
fun PluginCallHost(
    registry: PluginRegistry,
    workspacePath: () -> String?,
    request: PluginCallRequest?,
    onDismiss: () -> Unit,
) {
    if (request == null) return
    val context = LocalContext.current
    val store = registry.store
    val calls = remember(registry) { PluginCall(context, registry, store, workspacePath) }
    val target = remember(request) { calls.find(request.pluginId, request.tool) }
    val scope = rememberCoroutineScope()

    var preview by remember(request) { mutableStateOf<List<String>>(emptyList()) }
    var asking by remember(request) { mutableStateOf(false) }
    var running by remember(request) { mutableStateOf(false) }
    var blocked by remember(request) { mutableStateOf<String?>(null) }
    var result by remember(request) { mutableStateOf<ToolResult?>(null) }

    val run: () -> Unit = {
        val t = target
        if (t == null) {
            blocked = "no such plugin tool"
        } else {
            asking = false
            running = true
            scope.launch {
                store.setApproved(request.pluginId)
                result = runCatching { calls.run(t, request.args) }.getOrElse {
                    ToolResult(output = "Error: ${it.message ?: it.javaClass.simpleName}", isError = true, summary = "Plugin tool failed")
                }
                running = false
            }
        }
    }

    LaunchedEffect(request) {
        when (val d = calls.decide(target)) {
            is PluginCall.Decision.Blocked -> blocked = d.reason
            is PluginCall.Decision.Ask -> {
                preview = target?.let { t -> calls.preview(t, request.args).map { it.text } } ?: emptyList()
                asking = true
            }
            is PluginCall.Decision.Run -> run()
        }
    }

    when {
        blocked != null -> AuroraSheet(onDismiss = onDismiss) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Can't run this", style = MaterialTheme.typography.titleMedium, color = Aurora.Amber)
                Text(blocked ?: "", style = MaterialTheme.typography.bodyMedium, color = Aurora.InkDim)
                TextButton(onClick = onDismiss) { Text("Close", color = Aurora.Cyan) }
            }
        }
        asking -> AuroraSheet(onDismiss = { if (!running) onDismiss() }) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Run \"${request.label}\"?", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                Text(
                    "This plugin's code has not run before. What it will run:",
                    style = MaterialTheme.typography.bodySmall,
                    color = Aurora.InkDim,
                )
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
                ) {
                    preview.forEach {
                        Text(it, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = Aurora.InkDim)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { run() }) { Text("Run", color = Aurora.Mint) }
                    TextButton(onClick = onDismiss) { Text("Cancel", color = Aurora.InkDim) }
                }
            }
        }
        running -> AuroraSheet(onDismiss = { }, dragToDismiss = false) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Running \"${request.label}\"…", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                CircularProgressIndicator(color = Aurora.Cyan)
            }
        }
        result != null -> {
            val r = result!!
            AuroraSheet(onDismiss = onDismiss) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (r.isError) "Failed: ${request.label}" else request.label,
                        style = MaterialTheme.typography.titleMedium,
                        color = if (r.isError) Aurora.Danger else Aurora.Mint,
                    )
                    val body = r.output.let { if (it.length > OUTPUT_SHOWN) it.take(OUTPUT_SHOWN) + "\n… (truncated)" else it }
                    SelectionContainer {
                        Text(
                            body,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = Aurora.Ink,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TextButton(onClick = {
                            val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clip?.setPrimaryClip(ClipData.newPlainText("Aurora", r.output))
                        }) { Text("Copy", color = Aurora.Cyan) }
                        TextButton(onClick = onDismiss) { Text("Close", color = Aurora.InkDim) }
                    }
                }
            }
        }
    }
}
