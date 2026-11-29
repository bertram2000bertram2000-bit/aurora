package com.aurora.agent.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.agent.data.AppGraph
import com.aurora.agent.data.Project
import com.aurora.agent.ui.chat.ProjectEditor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.aurora.agent.service.LocationAccess
import com.aurora.agent.service.BridgeStarter
import com.aurora.agent.service.TermuxRunner
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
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

    // Request the optional Termux permission once, after the notification prompt has finished.
    // Sending two Android permission requests at the same time can silently dismiss one.
    var notificationsResolved by rememberSaveable { mutableStateOf(false) }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationsResolved = true
    }
    val termuxPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) BridgeStarter.onTermuxPermissionGranted(context)
    }
    LaunchedEffect(Unit) {
        val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!granted) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else notificationsResolved = true
    }
    LaunchedEffect(notificationsResolved) {
        if (!notificationsResolved || !TermuxRunner.isInstalled(context) || TermuxRunner.hasPermission(context)) return@LaunchedEffect
        val prefs = context.getSharedPreferences("bridge_starter", android.content.Context.MODE_PRIVATE)
        // Never nag on every reopen. If Android can't show this custom permission, the user can
        // grant it at Aurora's App info → Permissions → Additional permissions.
        if (prefs.getBoolean("termuxPermissionAsked", false)) return@LaunchedEffect
        prefs.edit().putBoolean("termuxPermissionAsked", true).apply()
        termuxPermission.launch(TermuxRunner.PERMISSION)
    }

    // Location tools and the attach menu ask for the permission through LocationAccess; the dialog lives here.
    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        LocationAccess.result(result.values.any { it })
    }
    val locationPending by LocationAccess.pending.collectAsStateWithLifecycle()
    // Saved so a recreated activity doesn't open a second dialog for the same request (the result of
    // the first still arrives through the re-registered launcher).
    var locationAsked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(locationPending) {
        if (!locationPending) locationAsked = false
        if (locationPending && !locationAsked) {
            locationAsked = true
            runCatching {
                locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }.onFailure { LocationAccess.result(false) }
        }
    }

    // Tool cards ask for the Connectors screen ("Set up GitHub") through ConnectorNav.
    var connectorTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val connectorRequest by com.aurora.agent.connectors.ConnectorNav.open.collectAsStateWithLifecycle()
    LaunchedEffect(connectorRequest) {
        val r = connectorRequest ?: return@LaunchedEffect
        if (screen != "connectors") {
            connectorTarget = r
            screen = "connectors"
            com.aurora.agent.connectors.ConnectorNav.open.value = null
        }
    }

    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var editingProject by remember { mutableStateOf<Pair<Project, Boolean>?>(null) }
    val closeDrawer: () -> Unit = { scope.launch { drawer.close() } }

    Box(Modifier.fillMaxSize().background(Aurora.Bg)) {
        // Outside the drawer so the panel's translucent glass shows the moving aurora behind it.
        AuroraBackground()
        ModalNavigationDrawer(
            drawerState = drawer,
            // Swipe-to-open only on the chat itself; other screens have their own back arrows.
            gesturesEnabled = screen == "chat" || drawer.isOpen,
            scrimColor = Color.Black.copy(alpha = 0.55f),
            drawerContent = {
                AuroraDrawer(
                    vm = chatVm,
                    drawerState = drawer,
                    onClose = closeDrawer,
                    onNavigate = { target ->
                        if (target == "connectors") connectorTarget = null
                        screen = target
                        closeDrawer()
                    },
                    onEditProject = { p, isNew -> editingProject = p to isNew },
                )
            },
        ) {
            Screens(
                screen = screen,
                onScreen = { screen = it },
                chatVm = chatVm,
                onOpenDrawer = { scope.launch { drawer.open() } },
                connectorTarget = connectorTarget,
            )
        }
        // Registered last, so back closes the sidebar before it navigates anywhere.
        BackHandler(enabled = drawer.isOpen) { closeDrawer() }

        // The plugins' boot window: for the first seconds of a process nothing plugin-related is
        // active, and a plugin that misbehaves at startup can be stopped with one tap right here.
        val pluginRegistry = remember { AppGraph.plugins(context) }
        val pluginGrace by pluginRegistry.bootGrace.collectAsStateWithLifecycle()
        val pluginSafe by pluginRegistry.safeMode.collectAsStateWithLifecycle()
        val pluginList by pluginRegistry.plugins.collectAsStateWithLifecycle()
        // Plugin themes apply to the whole app; safe mode and the boot window restore stock colours.
        LaunchedEffect(pluginList, pluginSafe, pluginGrace) {
            Aurora.applyTheme(com.aurora.agent.ui.theme.PluginThemeResolver.resolve(pluginList, pluginSafe, pluginGrace))
        }
        if (pluginGrace > 0 && !pluginSafe) {
            Row(
                Modifier
                    .align(Alignment.TopCenter)
                    .systemBarsPadding()
                    .padding(top = 10.dp)
                    .background(Aurora.Violet, RoundedCornerShape(16.dp))
                    .padding(start = 14.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Plugins start in ${pluginGrace}s", style = MaterialTheme.typography.bodySmall, color = Aurora.Ink)
                TextButton(onClick = {
                    scope.launch { withContext(Dispatchers.IO) { pluginRegistry.setSafeMode(true) } }
                }) { Text("Keep them off", color = Aurora.Ink) }
            }
        }
    }

    editingProject?.let { (p, isNew) ->
        val settings by chatVm.settings.collectAsStateWithLifecycle()
        val wsState by chatVm.workspaces.collectAsStateWithLifecycle()
        val lists by chatVm.modelLists.collectAsStateWithLifecycle()
        ProjectEditor(
            initial = p,
            isNew = isNew,
            settings = settings,
            workspaces = wsState,
            lists = lists,
            onRefreshModels = chatVm::refreshModels,
            onSave = { saved ->
                editingProject = null
                chatVm.saveProject(saved)
                if (isNew) {
                    // A new project opens right away.
                    chatVm.selectProject(saved.id)
                    screen = "chat"
                    closeDrawer()
                }
            },
            onDelete = {
                editingProject = null
                chatVm.deleteProject(p.id)
            },
            onDismiss = { editingProject = null },
        )
    }
}

@Composable
private fun Screens(screen: String, onScreen: (String) -> Unit, chatVm: ChatViewModel, onOpenDrawer: () -> Unit, connectorTarget: String?) {
    val current = screen
    val backTo = when {
        current == "usage" -> "settings"
        current.startsWith("debug:") -> current.removePrefix("debug:")
        else -> "chat"
    }
    if (current != "chat") BackHandler { onScreen(backTo) }
    when {
        current == "settings" -> SettingsScreen(
            onBack = { onScreen("chat") },
            onOpenUsage = { onScreen("usage") },
            onOpenDebug = { onScreen("debug:settings") },
        )
        current.startsWith("debug:") -> DebugScreen(onBack = { onScreen(backTo) })
        // "usage" comes from Settings and goes back there; "usage:chat" comes from the sidebar.
        current == "usage" || current == "usage:chat" -> UsageScreen(onBack = { onScreen(backTo) })
        current == "chats" -> ChatsScreen(chatVm, onBack = { onScreen("chat") })
        current == "connectors" -> com.aurora.agent.ui.connectors.ConnectorsScreen(onBack = { onScreen("chat") }, initialId = connectorTarget)
        current == "plugins" -> com.aurora.agent.ui.PluginsScreen(
            onBack = { onScreen("chat") },
            onEditWithAI = { text ->
                chatVm.pendingDraft = text
                onScreen("chat")
            },
        )
        current.startsWith("activity:") -> ActivityLogScreen(current.removePrefix("activity:"), onBack = { onScreen("chat") })
        else -> ChatScreen(
            chatVm,
            onOpenSettings = { onScreen("settings") },
            onOpenChats = { onScreen("chats") },
            onOpenDrawer = onOpenDrawer,
            onOpenActivity = { id -> onScreen("activity:$id") },
            onOpenDebug = { onScreen("debug:chat") },
        )
    }
}
