package com.aurora.agent.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.aurora.agent.data.AppGraph
import com.aurora.agent.data.SystemRecoveryRecord
import com.aurora.agent.data.UndoRecord
import com.aurora.agent.service.SystemAccess
import com.aurora.agent.ui.chat.PillButton
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

@Composable
fun DeviceAccessCard() {
    val context = LocalContext.current
    val mgr = remember { AppGraph.sessions(context) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var refresh by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf(SystemAccess.status()) }
    var records by remember { mutableStateOf(emptyList<SystemRecoveryRecord>()) }
    var files by remember { mutableStateOf(emptyList<UndoRecord>()) }
    var message by remember { mutableStateOf<String?>(null) }
    var selectedSystem by remember { mutableStateOf<SystemRecoveryRecord?>(null) }
    var selectedFile by remember { mutableStateOf<UndoRecord?>(null) }
    var busy by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh++ }
        val received = Shizuku.OnBinderReceivedListener { refresh++ }
        val dead = Shizuku.OnBinderDeadListener { refresh++ }
        Shizuku.addRequestPermissionResultListener(permission)
        Shizuku.addBinderReceivedListener(received)
        Shizuku.addBinderDeadListener(dead)
        onDispose {
            Shizuku.removeRequestPermissionResultListener(permission)
            Shizuku.removeBinderReceivedListener(received)
            Shizuku.removeBinderDeadListener(dead)
        }
    }
    LaunchedEffect(lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { refresh++ } }
    LaunchedEffect(refresh) {
        status = SystemAccess.status()
        records = withContext(Dispatchers.IO) { mgr.systemTools().recovery.list() }
        files = withContext(Dispatchers.IO) { AppGraph.undo(context).list() }
    }
    Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp), tint = 0.55f).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Android system access", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        Text("Aurora now lists installed apps directly through Android. Termux remains the coding terminal. " +
            "Shizuku adds a separate Android terminal for apps, settings, diagnostics, screen capture and input. " +
            "On an unrooted phone it has ADB shell permissions; starting Shizuku with root gives root permissions. " +
            "ADB cannot read other apps' private data.", style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
        StatusLine("Shizuku running", status.running)
        StatusLine("Aurora authorized", status.permitted)
        Text(status.label, style = MaterialTheme.typography.labelMedium, color = Aurora.Mint)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PillButton("Open Shizuku", {
                runCatching {
                    val intent = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                        ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/"))
                    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { message = it.message }
            }, filled = false)
            if (status.running && !status.permitted) PillButton("Authorize", {
                runCatching { SystemAccess.requestPermission() }.onFailure { message = it.message }
            })
            PillButton("Refresh", { refresh++ }, filled = false)
        }
        if (status.permitted) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PillButton(if (busy) "Testing…" else "Test access", {
                    if (!busy) { busy = true; scope.launch {
                        message = runCatching {
                            val result = SystemAccess.run(context, com.aurora.agent.model.newId(), "id; cmd package list packages | wc -l", "/", 15)
                            if (result.has("error") || result.optInt("exit_code", -1) != 0) error(result.toString())
                            "Connected: " + result.optString("stdout").trim()
                        }.getOrElse { it.message ?: "Test failed" }
                        busy = false
                    } }
                }, enabled = !busy)
                PillButton("Stop system bridge", { scope.launch {
                    message = runCatching { SystemAccess.disconnect(); "System bridge stopped. Active system commands were stopped; access can reconnect on the next call." }
                        .getOrElse { it.message }
                } }, filled = false)
            }
        }
        Text("Recovery", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        Text("File backups and system rollback records are saved before changes and survive app restarts. " +
            "Deleted files stay in trash. Raw commands use the saved reverse command when supplied; " +
            "this cannot guarantee recovery for every command, sent message, uninstall or erased app data. " +
            "Review interrupted changes before restoring. Records are kept until restored.",
            style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Aurora.Amber) }
        val pendingSystem = records.filter { it.state != "restored" }
        Text("${files.size} file backups · ${pendingSystem.size} system records",
            style = MaterialTheme.typography.labelMedium, color = Aurora.InkDim)
        files.take(20).forEach { r ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${r.action}: ${r.path}", style = MaterialTheme.typography.bodySmall, color = Aurora.Ink)
                PillButton("Restore file", { selectedFile = r }, enabled = !busy, filled = false)
            }
        }
        pendingSystem.take(20).forEach { r ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${r.state} · UID ${r.uid} · ${r.command.take(160)}", style = MaterialTheme.typography.bodySmall, color = Aurora.Ink)
                if (r.undoCommand != null) PillButton("Restore system change", { selectedSystem = r }, enabled = !busy, filled = false)
                else Text("No automatic undo recorded", style = MaterialTheme.typography.labelSmall, color = Aurora.Amber)
            }
        }
        if (files.size > 20 || pendingSystem.size > 20) Text("Showing the newest 20 of each kind. Restore these to reveal older records; system_recovery can list older system records.",
            style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
    }
    if (selectedSystem != null || selectedFile != null) {
        val system = selectedSystem
        val file = selectedFile
        AlertDialog(onDismissRequest = { selectedSystem = null; selectedFile = null },
            title = { Text("Restore this change?") },
            text = { Text(if (system != null) "${system.command}\n\nSaved rollback (best effort):\n${system.undoCommand}"
                else "Restore the saved state of ${file?.path}. A later edit will be checked before overwriting.") },
            confirmButton = { TextButton(onClick = {
                selectedSystem = null; selectedFile = null; busy = true
                scope.launch {
                    message = runCatching {
                        if (system != null) mgr.systemTools().undo(system.id)
                        else mgr.restoreFile(file!!.workspaceId, file.id)
                    }.getOrElse { it.message ?: "Restore failed; backup retained." }
                    busy = false; refresh++
                }
            }) { Text("Restore") } },
            dismissButton = { TextButton(onClick = { selectedSystem = null; selectedFile = null }) { Text("Cancel") } })
    }
}
