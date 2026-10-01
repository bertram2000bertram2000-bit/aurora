package com.aurora.agent.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aurora.agent.ChatViewModel
import com.aurora.agent.ui.chat.ChatScreen
import com.aurora.agent.ui.debug.DebugScreen
import com.aurora.agent.ui.history.ActivityLogScreen
import com.aurora.agent.ui.history.ChatsScreen
import com.aurora.agent.ui.settings.SettingsScreen
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.AuroraBackground
import com.aurora.agent.ui.usage.UsageScreen

/** One animated background shared by every screen, so it doesn't restart on navigation. */
@Composable
fun AuroraApp() {
    // "chat", "settings", "usage", "chats", or "activity:<workspaceId>"
    var screen by rememberSaveable { mutableStateOf("chat") }
    val chatVm: ChatViewModel = viewModel()
    val context = LocalContext.current

    // Needed for the progress notification and approval alerts while the app is in the background.
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!granted) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    Box(Modifier.fillMaxSize().background(Aurora.Bg)) {
        AuroraBackground()
        val current = screen
        val backTo = when {
            current == "usage" -> "settings"
            current.startsWith("debug:") -> current.removePrefix("debug:")
            else -> "chat"
        }
        if (current != "chat") BackHandler { screen = backTo }
        when {
            current == "settings" -> SettingsScreen(
                onBack = { screen = "chat" },
                onOpenUsage = { screen = "usage" },
                onOpenDebug = { screen = "debug:settings" },
            )
            current.startsWith("debug:") -> DebugScreen(onBack = { screen = backTo })
            current == "usage" -> UsageScreen(onBack = { screen = "settings" })
            current == "chats" -> ChatsScreen(chatVm, onBack = { screen = "chat" })
            current.startsWith("activity:") -> ActivityLogScreen(current.removePrefix("activity:"), onBack = { screen = "chat" })
            else -> ChatScreen(
                chatVm,
                onOpenSettings = { screen = "settings" },
                onOpenChats = { screen = "chats" },
                onOpenActivity = { id -> screen = "activity:$id" },
                onOpenDebug = { screen = "debug:chat" },
            )
        }
    }
}
