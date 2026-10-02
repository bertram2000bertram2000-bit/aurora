package com.aurora.agent.ui.connectors

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import com.aurora.agent.connectors.ActionKind
import com.aurora.agent.connectors.Category
import com.aurora.agent.connectors.ConnectorAction
import com.aurora.agent.connectors.ConnectorCatalog
import com.aurora.agent.connectors.ConnectorDef
import com.aurora.agent.connectors.ConnectorHub
import com.aurora.agent.connectors.ConnectorNav
import com.aurora.agent.connectors.Field
import com.aurora.agent.connectors.Installed
import com.aurora.agent.connectors.Net
import com.aurora.agent.connectors.Policy
import com.aurora.agent.connectors.TokenPages
import com.aurora.agent.data.AppGraph
import com.aurora.agent.ui.chat.AuroraSheet
import com.aurora.agent.ui.chat.PillButton
import com.aurora.agent.ui.chat.SectionLabel
import com.aurora.agent.ui.chat.StaticDot
import com.aurora.agent.ui.settings.fieldColors
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass

/**
 * Connectors: the installed list with tool counts and the discovery and override switches,
 * a catalog to browse, and a page per connector with setup and per-tool permissions.
 */
@Composable
fun ConnectorsScreen(onBack: () -> Unit, initialId: String? = null) {
    val context = LocalContext.current
    val hub = remember { AppGraph.connectors(context) }
    // "list", "browse" or "detail:<instanceId>"
    var page by rememberSaveable { mutableStateOf(if (initialId.isNullOrBlank()) "list" else "detail:$initialId") }
    LaunchedEffect(initialId) { if (!initialId.isNullOrBlank()) page = "detail:$initialId" }
    // Requests from tool cards while this screen is already open.
    val navRequest by ConnectorNav.open.collectAsStateWithLifecycle()
    LaunchedEffect(navRequest) {
        val r = navRequest ?: return@LaunchedEffect
        page = if (r.isBlank()) "list" else "detail:$r"
        ConnectorNav.open.value = null
    }

    BackHandler(enabled = page != "list") { page = "list" }

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        when {
            page == "browse" -> BrowsePage(hub, onBack = { page = "list" }, onOpen = { page = "detail:$it" })
            page.startsWith("detail:") -> DetailPage(hub, page.removePrefix("detail:"), onBack = { page = "list" })
            else -> ListPage(hub, onBack = onBack, onBrowse = { page = "browse" }, onOpen = { page = "detail:$it" })
        }
    }
}

// ==================================================================== list

@Composable
private fun ListPage(hub: ConnectorHub, onBack: () -> Unit, onBrowse: () -> Unit, onOpen: (String) -> Unit) {
    val st by hub.store.state.collectAsStateWithLifecycle()
    TopBar("Connectors", onBack) {
        IconCircle(Icons.Default.Add, "Add connector", onBrowse)
    }
    LazyColumn(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "discovery") {
            ToggleCard(
                icon = { PlugGlyph(Modifier.size(22.dp)) },
                title = "Connector discovery",
                text = "The AI can search the catalog, suggest connectors and install them for you. Every install still waits for your approval.",
                checked = st.agentCanInstall,
                onChange = { hub.store.setAgentCanInstall(it) },
            )
        }
        item(key = "override") {
            ToggleCard(
                icon = { Icon(Icons.Default.Check, null, tint = if (st.allowAll) Aurora.Amber else Aurora.InkDim, modifier = Modifier.size(22.dp)) },
                title = "Permission override",
                text = "Run every connector action without asking. Tools set to Never stay blocked, and Read-only mode still blocks changes.",
                checked = st.allowAll,
                onChange = { hub.store.setAllowAll(it) },
                accent = Aurora.Amber,
            )
        }
        if (st.installed.isEmpty()) {
            item(key = "empty") {
                Column(
                    Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp), tint = 0.45f).clickable(onClick = onBrowse).padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("No connectors yet", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                    Spacer(Modifier.size(6.dp))
                    Text(
                        "Link GitHub, Google Drive, Gmail, Notion, Slack, Discord, Spotify, Home Assistant, MCP servers and ${ConnectorCatalog.all.size - 8}+ more.",
                        style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim, textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.size(12.dp))
                    PillButton("Browse connectors", onBrowse)
                }
            }
        } else {
            item(key = "installed") {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    st.installed.forEach { inst ->
                        InstalledRow(hub, inst, onClick = { onOpen(inst.id) })
                    }
                }
            }
        }
        item(key = "browse") {
            Row(
                Modifier.fillMaxWidth().glass(RoundedCornerShape(18.dp), tint = 0.35f).clickable(onClick = onBrowse).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Add, null, tint = Aurora.Cyan, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Text("Browse all ${ConnectorCatalog.all.size} connectors or add your own", style = MaterialTheme.typography.labelLarge, color = Aurora.Cyan, modifier = Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Aurora.Cyan)
            }
        }
    }
}

@Composable
private fun InstalledRow(hub: ConnectorHub, inst: Installed, onClick: () -> Unit) {
    val def = hub.store.def(inst)
    val busy by hub.busy.collectAsStateWithLifecycle()
    val ready = hub.store.isReady(inst)
    val count = hub.actions(inst).size
    val viaName = inst.via.takeIf { it.isNotBlank() }?.let { hub.store.get(it)?.label }
    val sub = when {
        inst.id in busy -> "Connecting…"
        !inst.enabled -> "Off"
        viaName != null && !ready -> "Through $viaName"
        !ready && inst.statusOk == false && inst.status.isNotBlank() -> inst.status
        !ready -> "Needs setup"
        inst.statusOk == false -> inst.status.ifBlank { "Problem" }
        def?.isMcp == true && inst.tools.isEmpty() -> "Tap to load tools"
        else -> null
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(Aurora.Panel.copy(alpha = 0.72f))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ConnectorTile(def, 36.dp, dim = !inst.enabled)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(inst.label, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp), color = if (inst.enabled) Aurora.Ink else Aurora.InkFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub != null) {
                Text(
                    sub, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (viaName != null && !ready) Aurora.Mint else if (!ready || inst.statusOk == false) Aurora.Amber else Aurora.InkFaint,
                )
            }
        }
        if (inst.id in busy) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Aurora.Cyan)
        } else if (count > 0) {
            Box(
                Modifier.heightIn(min = 30.dp).clip(CircleShape).background(Color(0xFF0B2A55)).border(1.dp, Color(0xFF2E6BD8).copy(alpha = 0.6f), CircleShape)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("$count", style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = Color(0xFF7FB2FF))
            }
        }
    }
}

// ==================================================================== browse

@Composable
private fun BrowsePage(hub: ConnectorHub, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val st by hub.store.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<ConnectorDef?>(null) }
    var custom by remember { mutableStateOf(false) }
    val cat = category?.let { c -> Category.entries.firstOrNull { it.name == c } }
    val results = remember(query, cat) { ConnectorCatalog.search(query, cat) }
    val installedDefs = st.installed.map { it.defId }.toSet()

    TopBar("Add connectors", onBack)
    SearchField(query, { query = it }, "Search ${ConnectorCatalog.all.size} connectors", Modifier.padding(horizontal = 16.dp))
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Chip("All", cat == null) { category = null }
        Category.entries.filter { c -> c != Category.CUSTOM && ConnectorCatalog.all.any { it.category == c } }.forEach { c ->
            Chip(c.label, cat == c) { category = if (cat == c) null else c.name }
        }
    }
    LazyColumn(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (query.isBlank() && cat == null) {
            item(key = "custom") {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 10.dp).glass(RoundedCornerShape(18.dp), tint = 0.45f, glow = Aurora.Violet)
                        .clickable { custom = true }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(Aurora.Accent), contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Add, null, tint = Color.White)
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Add custom connector", style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink)
                        Text("Any remote MCP server URL or REST API", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Aurora.InkDim)
                }
            }
        }
        if (results.isEmpty()) {
            item(key = "none") {
                Text(
                    "Nothing matches \"${query.trim()}\". Add it as a custom connector: most services have an API or an MCP server.",
                    style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint, modifier = Modifier.padding(12.dp),
                )
            }
        }
        val grouped = results.groupBy { it.category }
        Category.entries.forEach { c ->
            val list = grouped[c] ?: return@forEach
            item(key = "h-" + c.name) { SectionLabel(c.label, Modifier.padding(start = 4.dp, top = 14.dp, bottom = 6.dp)) }
            items(list, key = { "d-" + it.id }) { d ->
                val added = d.id in installedDefs
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Aurora.Panel.copy(alpha = 0.55f))
                        .clickable { preview = d }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ConnectorTile(d, 34.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(d.name, style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            if (d.isMcp) {
                                Spacer(Modifier.width(6.dp))
                                Text("MCP", style = MaterialTheme.typography.labelSmall, color = Aurora.Violet,
                                    modifier = Modifier.background(Aurora.Violet.copy(alpha = 0.15f), RoundedCornerShape(5.dp)).padding(horizontal = 5.dp, vertical = 1.dp))
                            }
                        }
                        Text(d.tagline, style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.width(8.dp))
                    if (added) {
                        Icon(Icons.Default.Check, "Added", tint = Aurora.Mint, modifier = Modifier.size(20.dp))
                    } else {
                        Icon(Icons.Default.Add, "Add", tint = Aurora.InkDim, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }

    preview?.let { d ->
        val existing = st.installed.firstOrNull { it.defId == d.id }
        PreviewSheet(
            def = d,
            installed = existing != null,
            onDismiss = { preview = null },
            onAdd = { another ->
                val inst = hub.store.install(d.id, by = "you", allowDuplicate = another)
                preview = null
                onOpen(inst.id)
            },
            onOpen = {
                preview = null
                existing?.let { onOpen(it.id) }
            },
        )
    }
    if (custom) {
        CustomSheet(
            onDismiss = { custom = false },
            onAdd = { def ->
                val inst = hub.store.install(def.id, by = "you", custom = def)
                custom = false
                onOpen(inst.id)
            },
        )
    }
}

@Composable
private fun PreviewSheet(def: ConnectorDef, installed: Boolean, onDismiss: () -> Unit, onAdd: (another: Boolean) -> Unit, onOpen: () -> Unit) {
    val context = LocalContext.current
    AuroraSheet(onDismiss = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ConnectorTile(def, 48.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(def.name, style = MaterialTheme.typography.titleLarge, color = Aurora.Ink)
                    Text(def.category.label + if (def.isMcp) " · MCP server" else " · API", style = MaterialTheme.typography.labelMedium, color = Aurora.InkFaint)
                }
            }
            Text(def.description, style = MaterialTheme.typography.bodyMedium, color = Aurora.InkDim)
            if (def.capabilities.isNotEmpty()) {
                SectionLabel("What the AI can do")
                def.capabilities.forEach { c ->
                    Row(verticalAlignment = Alignment.Top) {
                        Text("•", color = Aurora.Magenta, modifier = Modifier.width(14.dp))
                        Text(c, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink)
                    }
                }
            }
            val host = Net.hostOf(def.baseUrl.replace(Regex("\\{[^}]+\\}"), "your-server")) ?: "your server"
            InfoLine("Sends data to", if (def.baseUrl.startsWith("{")) "the URL you enter" else host)
            val auth = def.auths.firstOrNull()
            InfoLine("Sign-in", if (auth == null || auth.none) "None needed" else def.auths.joinToString(" or ") { it.label })
            val actions = com.aurora.agent.connectors.RestActions.forDef(def.id)
            if (actions.isNotEmpty()) InfoLine("Tools", actions.size.toString() + " ready-made + raw API requests")
            Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
                if (def.docsUrl.isNotBlank()) PillButton("Docs", { openUrl(context, def.docsUrl) }, filled = false)
                if (installed) {
                    PillButton("Add another account", { onAdd(true) }, filled = false)
                    PillButton("Open", onOpen)
                } else {
                    PillButton("Add connector", { onAdd(false) })
                }
            }
        }
    }
}

@Composable
private fun CustomSheet(onDismiss: () -> Unit, onAdd: (ConnectorDef) -> Unit) {
    var mcp by remember { mutableStateOf(true) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var auth by remember { mutableStateOf(ConnectorCatalog.CustomAuth.NONE) }
    var authName by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf("") }
    var graphql by remember { mutableStateOf(false) }
    val urlOk = url.trim().startsWith("https://") || url.trim().startsWith("http://")
    AuroraSheet(onDismiss = onDismiss, heightFraction = 0.9f) {
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Custom connector", style = MaterialTheme.typography.titleLarge, color = Aurora.Ink)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("MCP server", mcp) { mcp = true }
                Chip("REST API", !mcp) {
                    mcp = false
                    if (auth == ConnectorCatalog.CustomAuth.OAUTH) auth = ConnectorCatalog.CustomAuth.BEARER
                }
            }
            Text(
                if (mcp) "A remote MCP server over Streamable HTTP, e.g. https://example.com/mcp. Its tools appear here and the AI can use them."
                else "Any HTTP API. The AI sends requests relative to the base URL; Aurora adds the credentials and only talks to that host.",
                style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint,
            )
            Field2("Name", name, { name = it })
            Field2(if (mcp) "Server URL" else "API base URL", url, { url = it }, placeholder = "https://…", mono = true)
            Field2("What is it for? (shown to the AI)", description, { description = it }, singleLine = false)
            SectionLabel("Sign-in")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ConnectorCatalog.CustomAuth.entries.filter { mcp || it != ConnectorCatalog.CustomAuth.OAUTH }.forEach { a ->
                    Chip(a.label, auth == a) { auth = a }
                }
            }
            if (auth == ConnectorCatalog.CustomAuth.HEADER || auth == ConnectorCatalog.CustomAuth.QUERY) {
                Field2(if (auth == ConnectorCatalog.CustomAuth.HEADER) "Header name" else "Query parameter", authName, { authName = it },
                    placeholder = if (auth == ConnectorCatalog.CustomAuth.HEADER) "X-API-Key" else "api_key", mono = true)
            }
            if (auth == ConnectorCatalog.CustomAuth.OAUTH) {
                Text("Aurora discovers the server's sign-in and registers itself automatically (MCP authorization).", style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint)
            }
            if (!mcp) {
                Field2("API notes for the AI (optional)", hint, { hint = it }, singleLine = false, placeholder = "Key endpoints, pagination, quirks…")
                ToggleRow("GraphQL endpoint", "POSTs count as reads unless they're mutations.", graphql) { graphql = it }
            }
            Text("You enter the token or key on the next page; it's stored encrypted.", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
            Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
                PillButton("Cancel", onDismiss, filled = false)
                PillButton("Add", {
                    onAdd(ConnectorCatalog.custom(mcp, name, url, description, auth, authName, hint, graphql))
                }, enabled = urlOk)
            }
        }
    }
}

// ==================================================================== detail

@Composable
private fun DetailPage(hub: ConnectorHub, id: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val st by hub.store.state.collectAsStateWithLifecycle()
    val busy by hub.busy.collectAsStateWithLifecycle()
    val inst = st.installed.firstOrNull { it.id == id }
    if (inst == null) {
        TopBar("Connector", onBack)
        Text("This connector was removed.", color = Aurora.InkDim, modifier = Modifier.padding(20.dp))
        return
    }
    val def = hub.store.def(inst)
    if (def == null) {
        TopBar(inst.label, onBack)
        Text("This connector isn't in this version's catalog anymore. Remove it and add it again.", color = Aurora.InkDim, modifier = Modifier.padding(20.dp))
        return
    }
    val working = inst.id in busy
    var confirmRemove by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }

    // Load an MCP server's tools the first time its page opens.
    LaunchedEffect(inst.id) {
        if (def.isMcp && inst.tools.isEmpty() && hub.store.isReady(inst) && inst.enabled) hub.launch(inst.id) { hub.test(inst.id) }
    }

    TopBar(inst.label, onBack, tile = def) {
        if (def.isMcp && hub.store.isReady(inst)) IconCircle(Icons.Default.Refresh, "Reload tools") { hub.launch(inst.id) { hub.test(inst.id) } }
    }
    LazyColumn(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "about") {
            Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp), tint = 0.5f).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (def.description.isNotBlank()) Text(def.description, style = MaterialTheme.typography.bodyMedium, color = Aurora.InkDim)
                InfoLine("Sends data to", hub.hostLabel(inst))
                val ready = hub.store.isReady(inst)
                // An app reached through a hub (Rube, Zapier) has no token of its own: show the hub's status instead.
                val viaActive = inst.via.isNotBlank() && !ready && inst.status.isNotBlank()
                val failedSetup = !ready && inst.statusOk == false && inst.status.isNotBlank()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val color = when {
                        working -> Aurora.Cyan
                        failedSetup -> Aurora.Danger
                        viaActive -> Aurora.Mint
                        !ready -> Aurora.Amber
                        inst.statusOk == false -> Aurora.Danger
                        inst.statusOk == true -> Aurora.Mint
                        else -> Aurora.InkFaint
                    }
                    if (working) CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 2.dp, color = color) else StaticDot(color)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            working -> inst.status.ifBlank { "Working…" }
                            failedSetup || viaActive -> inst.status
                            !ready -> "Needs setup: " + hub.store.missing(inst).joinToString()
                            inst.status.isNotBlank() -> inst.status
                            else -> "Ready"
                        },
                        style = MaterialTheme.typography.labelMedium, color = color,
                    )
                }
                if (inst.installedBy == "agent") Text("Added by the AI with your approval.", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
                ToggleRow("Enabled", "When off, the AI can't use it.", inst.enabled) { on -> hub.store.update(inst.id) { it.copy(enabled = on) } }
            }
        }
        if (def.auths.any { !it.none } || def.config.isNotEmpty() || def.baseUrl.contains("{")) {
            item(key = "setup-" + inst.authIndex) { SetupCard(hub, inst, def, working) }
        }
        item(key = "tools") { ToolsCard(hub, inst, def) }
        item(key = "danger") {
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PillButton("Rename", { renaming = true }, filled = false)
                if (def.docsUrl.isNotBlank()) PillButton("Docs", { openUrl(context, def.docsUrl) }, filled = false)
                Spacer(Modifier.weight(1f))
                PillButton("Remove", { confirmRemove = true }, filled = false, color = Aurora.Danger)
            }
        }
    }

    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove ${inst.label}?") },
            text = { Text("Its saved credentials and permissions are deleted from this phone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    hub.cancelSetup(inst.id)
                    hub.forget(inst.id)
                    hub.store.uninstall(inst.id)
                    onBack()
                }) { Text("Remove", color = Aurora.Danger) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } },
            containerColor = Aurora.Panel, titleContentColor = Aurora.Ink, textContentColor = Aurora.InkDim,
        )
    }
    if (renaming) {
        var name by remember { mutableStateOf(inst.label) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Name") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, colors = fieldColors()) },
            confirmButton = {
                TextButton(onClick = {
                    renaming = false
                    if (name.isNotBlank()) hub.store.update(inst.id) { it.copy(label = name.trim()) }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("Cancel") } },
            containerColor = Aurora.Panel, titleContentColor = Aurora.Ink, textContentColor = Aurora.InkDim,
        )
    }
}

@Composable
private fun SetupCard(hub: ConnectorHub, inst: Installed, def: ConnectorDef, working: Boolean) {
    val context = LocalContext.current
    val store = hub.store
    val auth = store.auth(inst)
    val oauth = auth.oauth
    // Typed values; secrets start empty (a saved one is shown as a placeholder) so they're never displayed.
    val edits = remember(inst.id, inst.authIndex) { mutableStateMapOf<String, String>() }
    val fields: List<Field> = def.config + auth.fields
    val values = store.values(inst)
    var advanced by remember { mutableStateOf(inst.urlOverride.isNotBlank()) }
    var manual by remember(inst.id, inst.authIndex) { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val signInLinks by hub.signInLinks.collectAsStateWithLifecycle()
    val appLinks by hub.appLinks.collectAsStateWithLifecycle()

    fun save(thenTest: Boolean) {
        val cfg = inst.config.toMutableMap()
        fields.filter { !it.secret }.forEach { f -> edits[f.key]?.let { v -> cfg[f.key] = v.trim().trimEnd('/') } }
        fields.filter { it.secret }.forEach { f -> edits[f.key]?.takeIf { it.isNotBlank() }?.let { v -> store.setSecret(inst.id, f.key, v) } }
        if (oauth != null && !oauth.discover) {
            store.setOAuthClient(inst, edits["__client_id"]?.takeIf { it.isNotBlank() }, edits["__client_secret"]?.takeIf { it.isNotBlank() })
        }
        val url = edits["__url"]
        store.update(inst.id) { it.copy(config = cfg, urlOverride = url?.trim() ?: it.urlOverride, status = "", statusOk = null) }
        edits.keys.filter { k -> fields.any { it.secret && it.key == k } || k == "__client_secret" }.forEach { edits.remove(it) }
        hub.forget(inst.id)
        if (thenTest) hub.launch(inst.id) { hub.test(inst.id) }
    }

    // ---- Connect: the one button that does the right thing for this connector.
    val clientId = if (oauth != null && !oauth.discover) store.oauthClient(inst).first else null
    val secretField = auth.fields.firstOrNull { it.secret }
    val mode = when {
        oauth != null && (oauth.discover || !clientId.isNullOrBlank()) -> "signin"
        oauth != null -> "needs_app"
        secretField != null -> "token"
        else -> "none"
    }
    // Non-secret settings that must be filled before connecting (a site, a server, an email).
    val missingSettings = fields.filter { f -> !f.secret && !f.optional && (edits[f.key] ?: inst.config[f.key] ?: f.default).isBlank() }

    // Token flow: open the service's token page; when the user comes back with a token copied,
    // take it from the clipboard, save it and test the connection.
    var awaitingPaste by remember(inst.id) { mutableStateOf<String?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, inst.id, awaitingPaste) {
        val before = awaitingPaste ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Android only lets the app read the clipboard once its window has focus again.
            delay(450)
            val text = clipboardText(context)?.trim()
            val field = secretField ?: return@repeatOnLifecycle
            val isUrl = field.key == "url" || field.label.contains("URL", ignoreCase = true)
            if (text != null && text != before && TokenPages.looksLikeSecret(text, isUrl)) {
                awaitingPaste = null
                edits[field.key] = text
                save(thenTest = true)
                message = "Got the ${field.label.lowercase()} from your clipboard and connected."
            }
        }
    }

    // Just added (by you or the AI): go straight to the service's sign-in or token page.
    var autoStarted by rememberSaveable(inst.id) { mutableStateOf(false) }
    LaunchedEffect(inst.id, mode) {
        val fresh = System.currentTimeMillis() - inst.installedAt < 6_000
        if (autoStarted || !fresh || store.isReady(inst) || missingSettings.isNotEmpty()) return@LaunchedEffect
        autoStarted = true
        when (mode) {
            "signin" -> hub.launch(inst.id) { hub.signIn(inst.id) }
            "token" -> {
                val page = TokenPages.url(def.id, store.values(inst))
                awaitingPaste = clipboardText(context)?.trim().orEmpty()
                openUrl(context, page ?: def.docsUrl.ifBlank { "https://www.google.com/search?q=" + Net.enc(def.name + " API token") })
            }
        }
    }

    Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp), tint = 0.5f).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Connect", style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
        if (working) {
            Text(inst.status.ifBlank { "Connecting…" } + "\nCancel is always available. Each browser step waits up to 2 minutes; connection tests stop after 30 seconds.",
                style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (working) PillButton("Cancel", { hub.cancelSetup(inst.id); awaitingPaste = null }, filled = false)
            PillButton("Reset connection", {
                hub.resetConnection(inst.id)
                awaitingPaste = null
                message = "Reset. You can sign in again now."
            }, filled = false)
        }
        signInLinks[inst.id]?.let { link ->
            PillButton("Open sign-in page", { openUrl(context, link) }, filled = false)
        }
        if (def.auths.size > 1) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                def.auths.forEachIndexed { i, a ->
                    Chip(a.label, i == inst.authIndex) {
                        if (i != inst.authIndex) {
                            hub.cancelSetup(inst.id)
                            hub.forget(inst.id)
                            store.update(inst.id) { it.copy(authIndex = i, status = "", statusOk = null) }
                        }
                    }
                }
            }
        }

        // Settings the connection needs first (server address, site, email).
        missingSettings.forEach { f ->
            Field2(f.label, edits[f.key] ?: "", { edits[f.key] = it }, placeholder = f.hint, mono = true)
        }
        if (missingSettings.isNotEmpty()) {
            Text("Fill this in, then connect.", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
        }

        when (mode) {
            "signin" -> {
                val signedIn = !values["access_token"].isNullOrBlank()
                Text(
                    if (signedIn) "Signed in." else "Opens ${def.name}'s sign-in page in your browser. Approve access, then tap \"Open Aurora\" or come back.",
                    style = MaterialTheme.typography.bodySmall, color = if (signedIn) Aurora.Mint else Aurora.InkDim,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    if (working) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Aurora.Cyan)
                    if (signedIn) {
                        PillButton("Sign out", {
                            store.clearTokens(inst.id)
                            hub.forget(inst.id)
                            store.update(inst.id) { it.copy(status = "Signed out", statusOk = null) }
                        }, filled = false)
                    }
                    PillButton(if (signedIn) "Sign in again" else "Sign in with ${def.name}", {
                        save(thenTest = false)
                        hub.launch(inst.id) { hub.signIn(inst.id) }
                    }, enabled = !working && missingSettings.isEmpty())
                }
            }
            "token" -> {
                val field = secretField!!
                val page = TokenPages.url(def.id, store.values(inst) + edits.filterValues { it.isNotBlank() })
                val saved = store.hasSecret(inst.id, field.key)
                Text(
                    when {
                        awaitingPaste != null -> "Copy the ${field.label.lowercase()} on ${def.name}'s page and come back: Aurora fills it in and connects."
                        saved -> "Connected with a saved ${field.label.lowercase()}."
                        else -> "Opens ${def.name} where you create a ${field.label.lowercase()}. Copy it and come back; Aurora picks it up from the clipboard and connects."
                    },
                    style = MaterialTheme.typography.bodySmall, color = if (saved && awaitingPaste == null) Aurora.Mint else Aurora.InkDim,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    if (working) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Aurora.Cyan)
                    PillButton("Paste", {
                        val text = clipboardText(context)?.trim()
                        if (!text.isNullOrBlank()) {
                            edits[field.key] = text
                            save(thenTest = true)
                            message = "Pasted and connecting…"
                        } else {
                            message = "The clipboard is empty."
                        }
                    }, filled = false)
                    PillButton(if (saved) "Get a new one" else "Get ${field.label.lowercase()}", {
                        save(thenTest = false)
                        awaitingPaste = clipboardText(context)?.trim().orEmpty()
                        openUrl(context, page ?: def.docsUrl.ifBlank { "https://www.google.com/search?q=" + Net.enc(def.name + " " + field.label) })
                    }, enabled = missingSettings.isEmpty())
                }
            }
            "needs_app" -> {
                val easier = def.auths.withIndex().firstOrNull { (_, a) -> a.oauth?.discover == true || (a.oauth == null && a.fields.any { it.secret }) }
                val viaName = inst.via.takeIf { it.isNotBlank() }?.let { store.get(it)?.label }
                Text(
                    "${def.name} only lets apps sign in after a one-time app registration (that's ${def.name}'s rule, not Aurora's). " +
                        (if (easier != null) "Faster: use \"${easier.value.label}\"."
                        else "Faster: pick Rube or Zapier, which are already registered. Aurora signs you in to it once, then opens the ${def.name} approval page, all from here."),
                    style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim,
                )
                if (viaName != null) {
                    Text(
                        "Reached through $viaName. Ask the AI to use ${def.name}; it works with $viaName's tools.",
                        style = MaterialTheme.typography.bodySmall, color = Aurora.Mint,
                    )
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    if (working) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Aurora.Cyan)
                    if (easier != null) {
                        PillButton("Use ${easier.value.label}", {
                            hub.forget(inst.id)
                            store.update(inst.id) { it.copy(authIndex = easier.index, status = "", statusOk = null) }
                        })
                    } else {
                        // The whole path runs here: hub sign-in, then the app's own approval page.
                        PillButton("Connect via Rube", {
                            hub.launch(inst.id, timeoutMs = 360_000) { hub.connectThroughHub(inst.id, "rube-mcp") }
                        }, enabled = !working)
                        PillButton("Connect via Zapier", {
                            hub.launch(inst.id, timeoutMs = 360_000) { hub.connectThroughHub(inst.id, "zapier-oauth") }
                        }, filled = false, enabled = !working)
                    }
                    PillButton(if (manual) "Hide app setup" else "Register app", { manual = !manual }, filled = false)
                }
                appLinks[inst.id]?.let { link ->
                    PillButton("Open approval page", { openUrl(context, link) }, filled = false)
                }
            }
            else -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    if (working) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Aurora.Cyan)
                    PillButton("Connect", { save(thenTest = true) }, enabled = !working && missingSettings.isEmpty())
                }
            }
        }
        message?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = Aurora.Cyan) }

        // Everything by hand: the fields, the OAuth app, the server URL.
        val showManual = manual || mode == "needs_app" && manual
        Text(
            if (showManual) "Hide manual setup" else "Enter it yourself",
            style = MaterialTheme.typography.labelMedium, color = Aurora.InkFaint,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { manual = !manual }.padding(vertical = 4.dp),
        )
        if (showManual) {
            if (auth.setup.isNotBlank()) Text(auth.setup, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
            fields.filter { f -> f.secret || f !in missingSettings }.forEach { f ->
                val saved = if (f.secret) store.hasSecret(inst.id, f.key) else false
                val current = edits[f.key] ?: if (f.secret) "" else (inst.config[f.key] ?: f.default)
                Field2(
                    label = f.label + if (f.optional) " (optional)" else "",
                    value = current,
                    onChange = { edits[f.key] = it },
                    placeholder = when {
                        saved -> "Saved · type to replace"
                        f.hint.isNotBlank() -> f.hint
                        else -> ""
                    },
                    secret = f.secret,
                    mono = true,
                )
            }
            if (oauth != null && !oauth.discover) {
                if (oauth.group != null) Text("Shared by all ${oauth.group.replaceFirstChar { it.uppercase() }} connectors: register once.", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
                val (cid, csec) = store.oauthClient(inst)
                Field2("Client ID", edits["__client_id"] ?: cid.orEmpty(), { edits["__client_id"] = it }, mono = true)
                if (oauth.usesSecret) {
                    Field2("Client secret", edits["__client_secret"] ?: "", { edits["__client_secret"] = it },
                        placeholder = if (!csec.isNullOrBlank()) "Saved · type to replace" else "", secret = true, mono = true)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Redirect URI", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
                        Text(oauth.redirectUri(), fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Aurora.Ink)
                    }
                    PillButton("Copy", { copy(context, oauth.redirectUri()) }, filled = false)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
                    if (oauth.consoleUrl.isNotBlank()) PillButton("Open console", { openUrl(context, oauth.consoleUrl) }, filled = false)
                    PillButton("Save & sign in", {
                        save(thenTest = false)
                        hub.launch(inst.id) { hub.signIn(inst.id) }
                    }, enabled = !working)
                }
            }
            Text(if (advanced) "Hide server URL" else "Change server URL", style = MaterialTheme.typography.labelMedium, color = Aurora.InkFaint,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { advanced = !advanced }.padding(vertical = 4.dp))
            if (advanced || def.custom) {
                Field2(
                    if (def.isMcp) "Server URL" else "API base URL",
                    edits["__url"] ?: inst.urlOverride,
                    { edits["__url"] = it },
                    placeholder = def.baseUrl,
                    mono = true,
                )
            }
            if (oauth == null || fields.isNotEmpty() || advanced || def.custom) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
                    if (working) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Aurora.Cyan)
                    PillButton("Save & test", { save(thenTest = true) }, enabled = !working)
                }
            }
        }
    }
}

/** The clipboard's text, or null (Android hides it unless Aurora is in front). */
private fun clipboardText(context: Context): String? = runCatching {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
}.getOrNull()

@Composable
private fun ToolsCard(hub: ConnectorHub, inst: Installed, def: ConnectorDef) {
    val actions = hub.actions(inst)
    var allMenu by remember { mutableStateOf(false) }
    val policies = actions.map { hub.policyFor(inst, it.name, it.kind) }.toSet()
    val allLabel = when {
        actions.isEmpty() -> "—"
        policies.size == 1 -> policyShort(policies.first())
        else -> "Custom"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Box {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 6.dp, bottomEnd = 6.dp))
                    .background(Aurora.Panel.copy(alpha = 0.72f)).clickable(enabled = actions.isNotEmpty()) { allMenu = true }.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Set all tools", style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink, modifier = Modifier.weight(1f))
                Text(allLabel, style = MaterialTheme.typography.bodyMedium, color = Aurora.InkFaint)
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Aurora.InkFaint)
            }
            DropdownMenu(expanded = allMenu, onDismissRequest = { allMenu = false }, containerColor = Aurora.Panel) {
                PolicyMenuItems(onPick = { p ->
                    allMenu = false
                    hub.store.update(inst.id) { cur ->
                        if (p == null) {
                            cur.copy(toolPolicies = emptyMap(), readPolicy = Policy.ALLOW, writePolicy = Policy.ASK, deletePolicy = Policy.ASK)
                        } else {
                            cur.copy(toolPolicies = emptyMap(), readPolicy = p, writePolicy = p, deletePolicy = p)
                        }
                    }
                }, defaultLabel = "Recommended (reads Always, changes Ask)")
            }
        }
        if (actions.isEmpty()) {
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp, topStart = 6.dp, topEnd = 6.dp)).background(Aurora.Panel.copy(alpha = 0.72f)).padding(18.dp)) {
                Text(
                    if (def.isMcp) "Tools appear once the server is connected. Finish setup above, then tap Save & test." else "No tools.",
                    style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint,
                )
            }
        }
        ActionKind.entries.forEach { kind ->
            val group = actions.filter { it.kind == kind }.sortedBy { it.title.lowercase() }
            if (group.isEmpty()) return@forEach
            SectionLabel(
                when (kind) {
                    ActionKind.READ -> "Read-only tools"
                    ActionKind.WRITE -> "Tools that change data"
                    ActionKind.DELETE -> "Tools that delete"
                },
                Modifier.padding(start = 6.dp, top = 12.dp, bottom = 6.dp),
            )
            group.forEachIndexed { i, a ->
                ToolRow(hub, inst, def, a, first = i == 0, last = i == group.lastIndex)
            }
        }
    }
}

@Composable
private fun ToolRow(hub: ConnectorHub, inst: Installed, def: ConnectorDef, a: ConnectorAction, first: Boolean, last: Boolean) {
    var menu by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val policy = hub.policyFor(inst, a.name, a.kind)
    val shape = RoundedCornerShape(
        topStart = if (first) 20.dp else 6.dp, topEnd = if (first) 20.dp else 6.dp,
        bottomStart = if (last) 20.dp else 6.dp, bottomEnd = if (last) 20.dp else 6.dp,
    )
    Column(Modifier.fillMaxWidth().padding(vertical = 1.dp).clip(shape).background(Aurora.Panel.copy(alpha = 0.72f))) {
        Box {
            Row(
                Modifier.fillMaxWidth().clickable { menu = true }.padding(horizontal = 14.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ConnectorTile(def, 30.dp)
                Spacer(Modifier.width(12.dp))
                Text(
                    a.title, style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).clickable { expanded = !expanded },
                )
                Spacer(Modifier.width(8.dp))
                Text(policyShort(policy), style = MaterialTheme.typography.bodyMedium, color = policyColor(policy))
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Aurora.InkFaint)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Aurora.Panel) {
                PolicyMenuItems(onPick = { p ->
                    menu = false
                    hub.store.update(inst.id) { cur ->
                        cur.copy(toolPolicies = if (p == null) cur.toolPolicies - a.name else cur.toolPolicies + (a.name to p))
                    }
                }, defaultLabel = "Default for ${a.kind.label}s (${policyShort(inst.policyFor(a.kind))})")
            }
        }
        if (expanded && a.description.isNotBlank()) {
            Text(a.description.trim().take(600), style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim, modifier = Modifier.padding(start = 56.dp, end = 14.dp, bottom = 12.dp))
        }
    }
}

@Composable
private fun PolicyMenuItems(onPick: (Policy?) -> Unit, defaultLabel: String) {
    listOf(Policy.ALLOW, Policy.ASK, Policy.BLOCK).forEach { p ->
        DropdownMenuItem(
            text = { Text(policyLong(p), color = policyColor(p)) },
            onClick = { onPick(p) },
        )
    }
    DropdownMenuItem(text = { Text(defaultLabel, color = Aurora.InkDim) }, onClick = { onPick(null) })
}

private fun policyShort(p: Policy) = when (p) {
    Policy.ALLOW -> "Always"
    Policy.ASK -> "Ask"
    Policy.BLOCK -> "Never"
}

private fun policyLong(p: Policy) = when (p) {
    Policy.ALLOW -> "Always allow"
    Policy.ASK -> "Ask every time"
    Policy.BLOCK -> "Never (blocked)"
}

private fun policyColor(p: Policy) = when (p) {
    Policy.ALLOW -> Color(0xFF7FB2FF)
    Policy.ASK -> Aurora.Cyan
    Policy.BLOCK -> Aurora.Danger
}

// ==================================================================== pieces

@Composable
private fun TopBar(title: String, onBack: () -> Unit, tile: ConnectorDef? = null, actions: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconCircle(Icons.AutoMirrored.Filled.ArrowBack, "Back", onBack)
        Spacer(Modifier.width(4.dp))
        if (tile != null) {
            ConnectorTile(tile, 28.dp)
            Spacer(Modifier.width(10.dp))
        }
        Text(
            title, style = MaterialTheme.typography.titleLarge.copy(brush = Aurora.AccentWarm),
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        actions()
    }
}

@Composable
private fun IconCircle(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = Aurora.Ink)
    }
}

/** The connector's mark: its initials on its color. Never a logo. */
@Composable
fun ConnectorTile(def: ConnectorDef?, size: Dp, dim: Boolean = false) {
    val color = Color(def?.color ?: 0xFF8B5CFF)
    val light = (color.red * 0.299f + color.green * 0.587f + color.blue * 0.114f) > 0.62f
    Box(
        Modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.28f))
            .background(Brush.linearGradient(listOf(color, color.copy(alpha = 0.72f))))
            .border(1.dp, Color.White.copy(alpha = if (color.red + color.green + color.blue < 0.25f) 0.35f else 0.12f), RoundedCornerShape(size * 0.28f))
            .then(if (dim) Modifier.background(Color.Black.copy(alpha = 0.45f)) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        val text = def?.icon ?: "?"
        Text(
            text,
            color = if (light) Color(0xFF111111) else Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = (size.value * (if (text.length >= 3) 0.28f else 0.38f)).sp,
            maxLines = 1,
        )
    }
}

@Composable
private fun ToggleCard(icon: @Composable () -> Unit, title: String, text: String, checked: Boolean, onChange: (Boolean) -> Unit, accent: Color = Aurora.Magenta) {
    Row(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), tint = 0.55f, glow = if (checked) accent else null)
            .clickable { onChange(!checked) }.padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) { icon() }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
            Text(text, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim)
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = accent, uncheckedTrackColor = Aurora.CodeBg),
        )
    }
}

@Composable
private fun ToggleRow(title: String, text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onChange(!checked) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = Aurora.Ink)
            Text(text, style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
        }
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = Aurora.Magenta, uncheckedTrackColor = Aurora.CodeBg),
        )
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = if (selected) Color.White else Aurora.InkDim,
        maxLines = 1,
        modifier = Modifier
            .clip(shape)
            .then(if (selected) Modifier.background(Aurora.Accent, shape) else Modifier.border(1.dp, Color.White.copy(alpha = 0.18f), shape))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row {
        Text("$label: ", style = MaterialTheme.typography.labelMedium, color = Aurora.InkFaint)
        Text(value, style = MaterialTheme.typography.labelMedium, color = Aurora.Ink)
    }
}

@Composable
private fun Field2(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String = "",
    secret: Boolean = false,
    mono: Boolean = false,
    singleLine: Boolean = true,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = { if (placeholder.isNotBlank()) Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        singleLine = singleLine,
        minLines = if (singleLine) 1 else 2,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default),
        colors = fieldColors(),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SearchField(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 44.dp).glass(RoundedCornerShape(50), tint = 0.45f).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Search, null, tint = Aurora.InkFaint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f).padding(vertical = 11.dp)) {
            if (value.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyMedium, color = Aurora.InkFaint)
            BasicTextField(
                value = value, onValueChange = onChange, singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = Aurora.Ink),
                cursorBrush = SolidColor(Aurora.Magenta), modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty()) IconCircle(Icons.Default.Close, "Clear") { onChange("") }
    }
}

/** Four tiles, one lit: "apps linked together". The core icon set has no plug. */
@Composable
fun PlugGlyph(modifier: Modifier = Modifier, lit: Color = Aurora.Magenta) {
    Canvas(modifier) {
        val s = size.minDimension
        val cell = s * 0.42f
        val gap = s * 0.16f
        val r = CornerRadius(cell * 0.3f)
        listOf(Offset(0f, 0f), Offset(cell + gap, 0f), Offset(0f, cell + gap), Offset(cell + gap, cell + gap)).forEachIndexed { i, o ->
            drawRoundRect(if (i == 1) lit else Aurora.InkDim, topLeft = o, size = Size(cell, cell), cornerRadius = r)
        }
    }
}

private fun openUrl(context: Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

private fun copy(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("Redirect URI", text))
}
