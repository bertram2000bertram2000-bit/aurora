package com.aurora.agent.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.aurora.agent.data.ModelListState
import com.aurora.agent.data.Settings
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.service.TermuxRunner
import com.aurora.agent.ui.chat.CodeSurface
import com.aurora.agent.ui.chat.ModelPickerSheet
import com.aurora.agent.ui.chat.PillButton
import com.aurora.agent.ui.chat.StaticDot
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable
private fun SettingSwitch(title: String, body: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
            Text(body, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = Aurora.Magenta, checkedThumbColor = Color.White),
        )
    }
}

/** A seconds field that only saves values inside [min]..[max], so typing "1" on the way to "120" is harmless. */
@Composable
private fun SecondsField(label: String, help: String, initial: Int, min: Int, max: Int, onValid: (Int) -> Unit, modifier: Modifier = Modifier) {
    var text by remember { mutableStateOf(initial.toString()) }
    val n = text.toIntOrNull()
    val ok = n != null && n in min..max
    OutlinedTextField(
        value = text,
        onValueChange = { v ->
            text = v.filter { it.isDigit() }.take(5)
            text.toIntOrNull()?.takeIf { it in min..max }?.let(onValid)
        },
        label = { Text(label) },
        supportingText = { Text(if (ok) help else "$min to $max seconds", color = if (ok) Aurora.InkFaint else Aurora.Danger) },
        isError = !ok,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        colors = fieldColors(),
        modifier = modifier,
    )
}

/** Time limits for tool calls, and the Termux setup that gives the agent a real terminal. */
@Composable
fun ToolsCard(settings: Settings, onTimeouts: (Int, Int, Int) -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    // Re-checked whenever the screen comes back, e.g. after installing Termux or granting the permission.
    var checkKey by remember { mutableIntStateOf(0) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { checkKey++ }
    }
    val installed = remember(checkKey) { TermuxRunner.isInstalled(context) }
    val permitted = remember(checkKey) { TermuxRunner.hasPermission(context) }
    // Android only shows the permission dialog when it knows Termux's permission. If Termux was
    // installed after Aurora, or the dialog was dismissed before, the request is refused silently;
    // then the switch in App info → Permissions → Additional permissions is the way.
    var needsManualGrant by remember { mutableStateOf(false) }
    val grant = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        checkKey++
        if (!granted) needsManualGrant = true
    }
    val openAppInfo = {
        runCatching {
            context.startActivity(
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        Unit
    }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp), tint = 0.55f).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Time limits", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        Text(
            "Every tool call stops at its limit. The agent can ask for more per call (up to the maximum), " +
                "run slow work as a background job, and you can background or stop any running call from its card.",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkDim,
        )
        var tool by remember { mutableIntStateOf(settings.toolTimeoutSec) }
        var command by remember { mutableIntStateOf(settings.commandTimeoutSec) }
        var max by remember { mutableIntStateOf(settings.maxTimeoutSec) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SecondsField("Files & web", "Default per call", tool, 5, max, {
                tool = it
                onTimeouts(tool, command, max)
            }, Modifier.weight(1f))
            SecondsField("Commands", "Default per command", command, 5, max, {
                command = it
                onTimeouts(tool, command, max)
            }, Modifier.weight(1f))
        }
        SecondsField("Maximum", "Largest limit any call or subagent may use", max, 30, 7200, {
            max = it
            onTimeouts(tool.coerceAtMost(it), command.coerceAtMost(it), it)
        }, Modifier.fillMaxWidth())

        Spacer(Modifier.size(2.dp))
        Text("Phone-wide reading & fast search", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        val fast = remember(checkKey) { com.aurora.agent.tools.DirectFiles.granted() }
        Text(
            "With Android's \"All files access\" the agent can read shared files on the phone (Download, Documents, DCIM, SD " +
                "cards), in every chat, without asking. Changing or deleting anything outside the chat's folder always waits " +
                "for your approval, even in Full auto, and can be undone. Workspace searches also read files directly: " +
                "typically 5 to 20 times faster. Other apps' private data still needs separate privileges. Aurora's own data (your keys) stays off limits to these file tools.",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkDim,
        )
        StatusLine("All files access", fast)
        if (!fast) {
            PillButton("Turn on", {
                runCatching {
                    context.startActivity(
                        Intent(
                            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.fromParts("package", context.packageName, null),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure {
                    runCatching {
                        context.startActivity(
                            Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
            }, filled = false)
        }

        Spacer(Modifier.size(2.dp))
        Text("Terminal (Termux)", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        Text(
            "run_command runs bash in Termux inside the workspace folder, so the agent can use Python, pip, git, " +
                "Node and anything else you install there. Commands always ask first unless the folder is in Full auto.",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkDim,
        )
        var bridge by remember { mutableStateOf<com.aurora.agent.service.BridgeHealth?>(null) }
        LaunchedEffect(checkKey) { bridge = com.aurora.agent.service.TermuxBridge.health(context) }
        val setup = remember { com.aurora.agent.service.TermuxBridge.setupCommand(context) }
        StatusLine("Termux installed", installed)
        StatusLine("Aurora bridge running in Termux" + (bridge?.let { " (v${it.version})" } ?: ""), bridge != null)
        if (bridge != null && bridge?.storage == false) {
            Text(
                "Termux can't see your phone's storage yet, so commands can't reach workspace folders. In Termux run: termux-setup-storage",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.Amber,
            )
        }

        if (!installed) {
            PillButton("Get Termux (F-Droid)", {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/com.termux/"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            })
            Text(
                "Use the F-Droid or GitHub build. The Play Store build is outdated.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkFaint,
            )
        } else {
            Text(
                if (bridge == null) {
                    "1. Copy the command  2. Paste it into Termux and press Enter (allow storage if asked)  3. Come back and tap Test. " +
                        "It installs a small bridge that only Aurora can use (secret token, this phone only). It starts by itself whenever Termux opens."
                } else {
                    "Connected. If Termux gets closed, just open it again and the bridge restarts."
                },
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
            )
            Box(Modifier.fillMaxWidth().heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
                CodeSurface(setup.lineSequence().first() + "\n… (" + setup.lines().size + " lines, copy to see all)")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                PillButton(if (copied) "Copied" else "Copy setup command", {
                    clipboard.setText(AnnotatedString(setup))
                    copied = true
                }, filled = bridge == null)
                PillButton(if (testing) "Testing…" else "Test", {
                    if (!testing) {
                        testing = true
                        testResult = null
                        scope.launch {
                            val r = withTimeoutOrNull(25_000) {
                                TermuxRunner.run(context, "echo ready; python3 --version 2>&1 || echo 'python3 missing'", null, 20)
                            }
                            testResult = when {
                                r == null -> "✗ No answer from Termux. Open Termux, paste the setup command, then test again."
                                r.error != null -> "✗ " + r.error
                                r.exitCode == 0 -> "✓ " + r.stdout.trim().replace("\n", " · ")
                                else -> "✗ exit ${r.exitCode}: " + (r.stderr.ifBlank { r.stdout }).trim().take(300)
                            }
                            testing = false
                            checkKey++
                        }
                    }
                }, filled = bridge != null)
            }
            testResult?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("✓")) Aurora.Mint else Aurora.Danger)
            }
            if (!permitted) {
                Text(
                    "Grant Termux's \"Run commands\" permission to restart the bridge automatically when Aurora opens. " +
                        "Android sometimes hides its prompt, especially when Termux was installed after Aurora. " +
                        "If so, open App settings → Permissions → Additional permissions.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Aurora.InkFaint,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton("Request permission", { grant.launch(TermuxRunner.PERMISSION) }, filled = false)
                    PillButton("App settings", openAppInfo, filled = false)
                }
                if (needsManualGrant) {
                    Text(
                        "Android refused without asking. Use the bridge above instead.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.Amber,
                    )
                }
            } else {
                StatusLine("Permission route (fallback)", true)
            }
        }
    }
}

@Composable
internal fun StatusLine(label: String, ok: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StaticDot(if (ok) Aurora.Mint else Aurora.Amber, Modifier.size(8.dp))
        Spacer(Modifier.width(10.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink, modifier = Modifier.weight(1f))
        Text(if (ok) "Yes" else "No", style = MaterialTheme.typography.labelMedium, color = if (ok) Aurora.Mint else Aurora.Amber)
    }
}

/**
 * Location tools and maps: the permission, and an optional Google Maps Platform key that switches
 * places, routes and the in-chat map from OpenStreetMap to Google.
 */
@Composable
fun LocationCard() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val store = remember { com.aurora.agent.data.AppGraph.store(context) }
    var checkKey by remember { mutableIntStateOf(0) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { checkKey++ }
    }
    val granted = remember(checkKey) { com.aurora.agent.service.LocationAccess.granted(context) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { checkKey++ }
    var saved by remember { mutableStateOf(store.apiKey(com.aurora.agent.session.GOOGLE_MAPS_KEY_ID).orEmpty()) }
    var key by remember { mutableStateOf(saved) }
    var reveal by remember { mutableStateOf(false) }
    var keyError by remember { mutableStateOf<String?>(null) }
    var cartoSaved by remember { mutableStateOf(store.apiKey(com.aurora.agent.service.MapTiles.CARTO_KEY_ID).orEmpty()) }
    var cartoKey by remember { mutableStateOf(cartoSaved) }
    var cartoReveal by remember { mutableStateOf(false) }
    val usingGoogle = saved.isNotBlank() && com.aurora.agent.session.isGoogleMapsKey(saved)

    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp), tint = 0.55f).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "The agent can get your location, find places near you and show routes on a map in the chat. " +
                "Every one of those calls waits for your approval, in every mode. You can also attach your location " +
                "to a message from the + menu. Tapping a map opens Google Maps.",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkDim,
        )
        StatusLine("Location permission", granted)
        if (!granted) {
            PillButton("Allow location", {
                runCatching {
                    ask.launch(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION))
                }
            }, filled = false)
        }

        Text("Google Maps key (optional)", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        Text(
            "Without a key, places come from OpenStreetMap and routes from OSRM (free, no account), drawn on a dark " +
                "OpenStreetMap map. With a Google Maps Platform key, places and routes come from Google and the map in the " +
                "chat is Google's own. Enable Places API (New), Routes API and Maps Embed API for the key, and don't " +
                "restrict it to Android apps (the embedded map loads like a web page).",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkDim,
        )
        OutlinedTextField(
            value = key,
            onValueChange = {
                key = it.trim()
                keyError = null
            },
            label = { Text("Google Maps API key") },
            singleLine = true,
            visualTransformation = if (reveal) androidx.compose.ui.text.input.VisualTransformation.None
            else androidx.compose.ui.text.input.PasswordVisualTransformation(),
            trailingIcon = {
                Text(
                    if (reveal) "Hide" else "Show",
                    style = MaterialTheme.typography.labelMedium,
                    color = Aurora.InkDim,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { reveal = !reveal }.padding(8.dp),
                )
            },
            colors = fieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PillButton("Save", {
                if (key.isNotBlank() && !com.aurora.agent.session.isGoogleMapsKey(key) && com.aurora.agent.service.MapTiles.looksLikeCartoKey(key)) {
                    // A CARTO basemaps key: it belongs in the CARTO slot below.
                    store.setApiKey(com.aurora.agent.service.MapTiles.CARTO_KEY_ID, key)
                    com.aurora.agent.service.MapTiles.cartoKey = key
                    cartoSaved = key
                    cartoKey = key
                    key = saved
                    keyError = "That's a CARTO basemaps key, so it's saved as your CARTO key below."
                } else if (key.isNotBlank() && !com.aurora.agent.session.isGoogleMapsKey(key)) {
                    keyError = "That isn't a Google Maps Platform key (those start with \"AIza\" and are 39 characters). " +
                        "OpenStreetMap needs no key at all: leave this empty and Aurora uses OpenStreetMap for places, routes and the map."
                } else {
                    keyError = null
                    store.setApiKey(com.aurora.agent.session.GOOGLE_MAPS_KEY_ID, key.ifBlank { null })
                    saved = key
                }
            }, enabled = key != saved)
            if (saved.isNotBlank()) {
                PillButton("Remove", {
                    store.setApiKey(com.aurora.agent.session.GOOGLE_MAPS_KEY_ID, null)
                    saved = ""
                    key = ""
                }, filled = false, color = Aurora.Danger)
            }
            Spacer(Modifier.weight(1f))
            Text(
                if (usingGoogle) "Using Google" else "Using OpenStreetMap",
                style = MaterialTheme.typography.labelMedium,
                color = if (usingGoogle) Aurora.Mint else Aurora.InkDim,
            )
        }
        val problem = keyError ?: if (saved.isNotBlank() && !usingGoogle) {
            "The saved key isn't a Google Maps Platform key (those start with \"AIza\"), so Aurora ignores it and uses " +
                "OpenStreetMap, which needs no key. Remove it, or replace it with a Google key."
        } else null
        problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("That's a CARTO")) Aurora.Mint else Aurora.Amber) }

        Text("CARTO basemaps key (optional)", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        Text(
            "The dark map in the chat and the map views the agent looks at are CARTO basemaps. They work without a key; " +
                "a free key from carto.com/basemaps/apikey raises the monthly tile limit. Aurora adds it to every CARTO tile " +
                "request and falls back to the keyless tiles if the key is refused.",
            style = MaterialTheme.typography.bodySmall,
            color = Aurora.InkDim,
        )
        OutlinedTextField(
            value = cartoKey,
            onValueChange = { cartoKey = it.trim() },
            label = { Text("CARTO key") },
            singleLine = true,
            visualTransformation = if (cartoReveal) androidx.compose.ui.text.input.VisualTransformation.None
            else androidx.compose.ui.text.input.PasswordVisualTransformation(),
            trailingIcon = {
                Text(
                    if (cartoReveal) "Hide" else "Show",
                    style = MaterialTheme.typography.labelMedium,
                    color = Aurora.InkDim,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { cartoReveal = !cartoReveal }.padding(8.dp),
                )
            },
            colors = fieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PillButton("Save", {
                store.setApiKey(com.aurora.agent.service.MapTiles.CARTO_KEY_ID, cartoKey.ifBlank { null })
                com.aurora.agent.service.MapTiles.cartoKey = cartoKey.ifBlank { null }
                cartoSaved = cartoKey
            }, enabled = cartoKey != cartoSaved)
            if (cartoSaved.isNotBlank()) {
                PillButton("Remove", {
                    store.setApiKey(com.aurora.agent.service.MapTiles.CARTO_KEY_ID, null)
                    com.aurora.agent.service.MapTiles.cartoKey = null
                    cartoSaved = ""
                    cartoKey = ""
                }, filled = false, color = Aurora.Danger)
            }
            Spacer(Modifier.weight(1f))
            Text(
                if (cartoSaved.isNotBlank()) "Key in use" else "Keyless",
                style = MaterialTheme.typography.labelMedium,
                color = if (cartoSaved.isNotBlank()) Aurora.Mint else Aurora.InkDim,
            )
        }
    }
}

/** Subagents: on/off, which model and prompt they use by default, and how many may run at once. */
@Composable
fun SubagentsCard(
    settings: Settings,
    lists: Map<String, ModelListState>,
    onEnabled: (Boolean) -> Unit,
    onModel: (ModelInfo?) -> Unit,
    onPrompt: (String?) -> Unit,
    onMaxParallel: (Int) -> Unit,
    onRefresh: (String) -> Unit,
) {
    var picking by remember { mutableStateOf(false) }
    var promptMenu by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp), tint = 0.55f).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingSwitch(
            "Allow subagents",
            "The agent can hand self-contained tasks to subagents: separate agents with the same folder, tools " +
                "and permissions and a fresh context. Each one shows up as its own chat you can open.",
            settings.subagentsEnabled,
            onEnabled,
        )
        if (settings.subagentsEnabled) {
            ChoiceRow(
                title = "Default model",
                value = settings.subagentModel?.name ?: "Same as the chat",
                hint = "Used unless the agent names another model for a task.",
                onClick = { picking = true },
                onReset = if (settings.subagentModel != null) ({ onModel(null) }) else null,
            )
            Box {
                val current = settings.subagentPromptId?.let { id -> settings.prompts.firstOrNull { it.id == id } }
                ChoiceRow(
                    title = "System prompt",
                    value = current?.name ?: "Built-in subagent prompt",
                    hint = "Folder rules and tool instructions are always added.",
                    onClick = { promptMenu = true },
                    onReset = null,
                )
                DropdownMenu(expanded = promptMenu, onDismissRequest = { promptMenu = false }) {
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text("Built-in subagent prompt", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                                Text("Focused, reports back concisely", style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
                            }
                        },
                        onClick = {
                            onPrompt(null)
                            promptMenu = false
                        },
                    )
                    settings.prompts.forEach { p ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(p.name, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                                    Text(
                                        p.text.lineSequence().firstOrNull().orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Aurora.InkDim,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            },
                            onClick = {
                                onPrompt(p.id)
                                promptMenu = false
                            },
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Run at once", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                    Text(
                        "More start waiting for a free slot. Lower this if your provider rate-limits you.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.InkDim,
                    )
                }
                Stepper(settings.maxParallelSubagents, 1, 8, onMaxParallel)
            }
        }
    }

    if (picking) {
        ModelPickerSheet(
            settings = settings,
            lists = lists,
            current = settings.subagentModel,
            onSelect = {
                onModel(it)
                picking = false
            },
            onRefresh = onRefresh,
            onOpenSettings = { picking = false },
            onDismiss = { picking = false },
        )
    }
}

@Composable
private fun ChoiceRow(title: String, value: String, hint: String, onClick: () -> Unit, onReset: (() -> Unit)?) {
    Row(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(14.dp), tint = 0.4f)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = Aurora.InkDim)
            Text(value, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint)
        }
        if (onReset != null) ResetLink(onReset)
    }
}

@Composable
private fun ResetLink(onClick: () -> Unit) {
    Text(
        "Reset",
        style = MaterialTheme.typography.labelMedium,
        color = Aurora.Cyan,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(8.dp),
    )
}

@Composable
private fun Stepper(value: Int, min: Int, max: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StepButton("−", value > min) { onChange(value - 1) }
        Text(
            value.toString(),
            style = MaterialTheme.typography.titleMedium,
            color = Aurora.Ink,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        StepButton("+", value < max) { onChange(value + 1) }
    }
}

@Composable
private fun StepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(36.dp)
            .glass(CircleShape, tint = 0.5f)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium, color = if (enabled) Aurora.Ink else Aurora.InkFaint)
    }
}
