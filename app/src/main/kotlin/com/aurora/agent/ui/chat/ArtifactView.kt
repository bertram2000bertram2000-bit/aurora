package com.aurora.agent.ui.chat

import android.annotation.SuppressLint
import android.content.Intent
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aurora.agent.data.AppGraph
import com.aurora.agent.data.ArtifactConsole
import com.aurora.agent.data.ArtifactMeta
import com.aurora.agent.data.ArtifactStore
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.Backdrop
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.agent.ui.theme.glass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The chat whose messages are on screen; artifact cards read their files from it. */
val LocalChatId = compositionLocalOf { "" }

/** Sends a message in the current chat (used by "Ask to fix"). */
val LocalSendMessage = compositionLocalOf<(String) -> Unit> { {} }

/** Pauses the animated background while a live artifact is on screen, so the GPU is free for it. */
@Composable
private fun HoldBackdrop() {
    DisposableEffect(Unit) {
        Backdrop.holds++
        onDispose { Backdrop.holds-- }
    }
}

/** View tag key for a document waiting for the WebView's first layout. Any id unique in the app works. */
private val R_PENDING = "aurora.artifact.pending".hashCode() or 0x7f000000

/** Runs after load: a page with no background anywhere gets white, like in a browser; then a resize nudge. */
private const val DEFAULT_BACKGROUND_JS = """
(function(){
  function clear(c){return !c||c==='transparent'||/rgba\(0, 0, 0, 0\)/.test(c);}
  var h=getComputedStyle(document.documentElement).backgroundColor;
  var b=document.body?getComputedStyle(document.body).backgroundColor:'';
  if(clear(h)&&clear(b)){document.documentElement.style.backgroundColor='#fff';}
  try{window.dispatchEvent(new Event('resize'));}catch(e){}
})();
"""

/** What an artifact card loads: the source of one version plus its title and type. */
private data class Loaded(val meta: ArtifactMeta, val version: Int, val content: String)

/** Wraps an artifact's source into a full page the WebView can show. */
internal fun artifactDocument(type: String, content: String): String {
    val head = "<meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
    return when (type) {
        "svg" -> "<!doctype html><html><head>$head<style>html,body{margin:0;height:100%;background:#07040F;display:flex;" +
            "align-items:center;justify-content:center}svg{max-width:100%;max-height:100%;height:auto}</style></head><body>$content</body></html>"
        else -> if (content.contains("<html", ignoreCase = true) || content.contains("<!doctype", ignoreCase = true)) {
            content
        } else {
            "<!doctype html><html><head>$head<style>body{margin:0;background:#07040F;color:#F4EEFF;font-family:sans-serif}</style></head><body>$content</body></html>"
        }
    }
}

/**
 * A live WebView for an artifact. JavaScript and local storage work; links open in the browser so
 * the artifact can't navigate itself away; console errors are recorded for the agent. Touches that
 * start on the view stay in it, so games get their swipes and the chat doesn't scroll instead.
 */
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun ArtifactWebView(document: String, chatId: String, artifactId: String, reloadKey: Int, modifier: Modifier = Modifier) {
    val key = "$artifactId:${document.hashCode()}:$reloadKey"
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                setBackgroundColor(0xFF07040F.toInt())
                setOnTouchListener { v, _ ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    false
                }
                // The page is loaded only once the view has a real size (see update), so a page that
                // sizes its canvas from the window at load time doesn't get 0x0 and stay black.
                addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
                    val wv = v as WebView
                    val pending = wv.getTag(R_PENDING) as? Pair<*, *>
                    if (pending != null && r - l > 0 && b - t > 0) {
                        wv.setTag(R_PENDING, null)
                        wv.post { wv.loadDataWithBaseURL("https://artifact.aurora/", pending.second as String, "text/html", "utf-8", null) }
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        // Pages that set no background would show the app's dark view behind them, which
                        // makes default black text invisible. Give them a browser's white page instead.
                        view.evaluateJavascript(DEFAULT_BACKGROUND_JS, null)
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val scheme = request.url.scheme.orEmpty()
                        if (request.isForMainFrame && (scheme == "http" || scheme == "https")) {
                            runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, request.url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            return true
                        }
                        return scheme != "http" && scheme != "https" && scheme != "data" && scheme != "about" && scheme != "blob"
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                        if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            ArtifactConsole.report(chatId, artifactId, "${m.message()} (line ${m.lineNumber()})")
                        }
                        return true
                    }
                }
            }
        },
        update = { wv ->
            if (wv.tag != key) {
                wv.tag = key
                if (wv.width > 0 && wv.height > 0) {
                    wv.setTag(R_PENDING, null)
                    wv.loadDataWithBaseURL("https://artifact.aurora/", document, "text/html", "utf-8", null)
                } else {
                    wv.setTag(R_PENDING, key to document)
                }
            }
        },
        onRelease = { wv ->
            wv.stopLoading()
            wv.destroy()
        },
    )
}

/**
 * An artifact in the chat: View runs it live, Code shows the source. Full screen is for playing
 * games and using apps; Save writes the file wherever the user picks.
 */
@Composable
fun ArtifactCard(ref: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val chatId = LocalChatId.current
    val clipboard = LocalClipboardManager.current
    val store = remember { AppGraph.artifacts(context) }
    var loaded by remember(ref, chatId) { mutableStateOf<Loaded?>(null) }
    var missing by remember(ref, chatId) { mutableStateOf(false) }
    LaunchedEffect(ref, chatId) {
        val parsed = ArtifactStore.parseRef(ref)
        val result = withContext(Dispatchers.IO) {
            parsed?.let { (id, v) ->
                val meta = store.meta(chatId, id)
                val content = store.read(chatId, id, v)
                if (meta != null && content != null) Loaded(meta, v, content) else null
            }
        }
        loaded = result
        missing = result == null
    }
    var tab by rememberSaveable(ref) { mutableIntStateOf(0) }
    var fullscreen by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val l = loaded
        if (uri != null && l != null) {
            runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(l.content.toByteArray(Charsets.UTF_8)) } }
        }
    }

    Column(
        modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(20.dp), tint = 0.6f, glow = Aurora.Violet),
    ) {
        val l = loaded
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    l?.meta?.title ?: if (missing) "Artifact unavailable" else "Loading…",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = Aurora.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (l != null) {
                    Text(
                        "${l.meta.type.uppercase()} · v${l.version}" + if (l.meta.versions > l.version) " (newer: v${l.meta.versions})" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = Aurora.InkFaint,
                    )
                }
            }
            if (l != null) {
                TabChip("View", tab == 0) { tab = 0 }
                Spacer(Modifier.width(6.dp))
                TabChip("Code", tab == 1) { tab = 1 }
            }
        }
        if (missing) {
            Text(
                "Its files are gone (the chat was copied or the data cleared).",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
            )
        } else if (l == null) {
            Box(Modifier.fillMaxWidth().height(120.dp))
        } else {
            val document = remember(l) { artifactDocument(l.meta.type, l.content) }
            if (tab == 0) {
                if (l.meta.type == "markdown") {
                    Box(Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp)) {
                        RichText(l.content)
                    }
                } else if (!fullscreen) {
                    HoldBackdrop()
                    ArtifactWebView(
                        document, chatId, l.meta.id, reload,
                        Modifier.fillMaxWidth().height(400.dp).padding(horizontal = 8.dp).clip(RoundedCornerShape(14.dp)),
                    )
                } else {
                    Box(Modifier.fillMaxWidth().height(80.dp), contentAlignment = Alignment.Center) {
                        Text("Playing full screen", style = MaterialTheme.typography.bodySmall, color = Aurora.InkFaint)
                    }
                }
            } else {
                Box(Modifier.padding(horizontal = 8.dp).heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                    CodeBlock(l.content, l.meta.type)
                }
            }
            val tick by ArtifactConsole.changes.collectAsStateWithLifecycle()
            val errors = remember(tick, l.meta.id, chatId) { ArtifactConsole.take(chatId, l.meta.id) }
            if (errors.isNotEmpty()) {
                val send = LocalSendMessage.current
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, end = 8.dp, top = 8.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Aurora.Danger.copy(alpha = 0.12f))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "⚠ " + errors.size + " JavaScript error" + (if (errors.size == 1) "" else "s") + " in the preview",
                        style = MaterialTheme.typography.labelMedium,
                        color = Aurora.Danger,
                    )
                    Text(
                        errors.takeLast(3).joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall,
                        color = Aurora.InkDim,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                    )
                    SmallButton("Ask to fix") {
                        send(
                            "The artifact \"" + l.meta.title + "\" (id: " + l.meta.id + ") shows these JavaScript errors in the preview:\n" +
                                errors.joinToString("\n") { "- $it" } + "\nPlease fix them.",
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (l.meta.type != "markdown") {
                    SmallButton("Reload") { reload++ }
                    SmallButton("Full screen") { fullscreen = true }
                }
                SmallButton(if (copied) "Copied" else "Copy") {
                    clipboard.setText(AnnotatedString(l.content))
                    copied = true
                }
                SmallButton("Save") {
                    val ext = when (l.meta.type) {
                        "svg" -> "svg"
                        "markdown" -> "md"
                        else -> "html"
                    }
                    saver.launch(l.meta.id + "." + ext)
                }
            }
        }
    }

    val l = loaded
    if (fullscreen && l != null) {
        Dialog(
            onDismissRequest = { fullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            val document = remember(l) { artifactDocument(l.meta.type, l.content) }
            HoldBackdrop()
            Box(Modifier.fillMaxSize().background(Color(0xFF07040F))) {
                ArtifactWebView(document, chatId, l.meta.id, reload, Modifier.fillMaxSize())
                Row(
                    Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RoundIcon(Icons.Default.Refresh, "Restart") { reload++ }
                    RoundIcon(Icons.Default.Close, "Close") { fullscreen = false }
                }
            }
        }
    }
}

@Composable
private fun TabChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = if (selected) Color.White else Aurora.InkDim,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .then(if (selected) Modifier.background(Aurora.Accent) else Modifier.glass(RoundedCornerShape(50), tint = 0.4f))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    )
}

@Composable
private fun SmallButton(label: String, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = Aurora.Ink,
        modifier = Modifier
            .glass(RoundedCornerShape(50), tint = 0.5f)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    )
}

@Composable
private fun RoundIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(40.dp).clip(CircleShape).background(Color(0x99000000)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, tint = Color.White, modifier = Modifier.size(20.dp))
    }
}
