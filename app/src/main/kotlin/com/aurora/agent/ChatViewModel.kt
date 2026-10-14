package com.aurora.agent

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aurora.agent.data.AppGraph
import com.aurora.agent.data.ModelListState
import com.aurora.agent.data.Project
import com.aurora.agent.data.Settings
import com.aurora.agent.data.WorkspaceState
import com.aurora.agent.model.Attachment
import com.aurora.agent.model.ChatSummary
import com.aurora.agent.model.ChatUiState
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.session.ChatSession
import com.aurora.agent.session.SessionActivity
import com.aurora.agent.tools.ToolControl
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The chat screen's window onto the [com.aurora.agent.session.SessionManager]: it shows whichever
 * chat is current and forwards actions to it. Runs live in the manager, not here, so they continue
 * while the user switches chats or the activity is recreated.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(app: Application) : AndroidViewModel(app) {

    private val mgr = AppGraph.sessions(app)
    private val store = AppGraph.store(app)
    private val repo = AppGraph.models(app)
    private val workspaceStore = AppGraph.workspaces(app)

    val settings: StateFlow<Settings> = store.state
    val modelLists: StateFlow<Map<String, ModelListState>> = repo.lists
    val workspaces: StateFlow<WorkspaceState> = workspaceStore.state
    val chats: StateFlow<List<ChatSummary>> = AppGraph.chats(app).index
    val demoMode: StateFlow<PermissionMode> = mgr.demoMode
    val projects: StateFlow<List<Project>> = AppGraph.projects(app).projects

    /** Live state of every chat that is working, waiting for approval or has background jobs. */
    val activity: StateFlow<Map<String, SessionActivity>> = mgr.activity

    val state: StateFlow<ChatUiState> = mgr.current
        .flatMapLatest { it.state }
        .stateIn(viewModelScope, SharingStarted.Eagerly, mgr.current.value.state.value)

    private val session: ChatSession get() = mgr.current.value

    /**
     * Opens (or keeps warm) the connection to the current model's server while the user types, so the first request
     * after a pause doesn't spend half a second or more on DNS, TCP and TLS. At most once a minute per server.
     */
    fun warmUpConnection() {
        val s = settings.value
        val model = state.value.modelOverride ?: s.selectedModel ?: return
        val preset = com.aurora.agent.model.Providers.byId(model.providerId) ?: return
        val base = s.baseUrl(preset).ifBlank { return }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { com.aurora.agent.provider.Http.warm(base) }
    }

    /** Background screens the agent opened (shared by every chat), for the live thumbnails. */
    val backgroundScreens: StateFlow<List<com.aurora.agent.tools.BgScreen>> =
        com.aurora.agent.tools.BackgroundScreens.of(mgr.phoneBackend).open

    /** Lets the chat screen watch and touch a background screen. */
    val screenControls = object : com.aurora.agent.ui.chat.ScreenControls {
        private val phone get() = mgr.phoneBackend
        override suspend fun preview(id: Int, edge: Int): ByteArray? =
            (phone as? com.aurora.agent.tools.AndroidPhoneBackend)?.let { p -> runCatching { p.displayPreview(id, edge) }.getOrNull() }
        override suspend fun touch(id: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String? =
            runCatching { phone.displayTouch(id, x1, y1, x2, y2, durationMs); null }.getOrElse { it.message ?: it.javaClass.simpleName }
        override suspend fun key(id: Int, code: Int): String? =
            runCatching { phone.displayKey(id, code); null }.getOrElse { it.message ?: it.javaClass.simpleName }
        override suspend fun restart(id: Int): String? = runCatching {
            val screens = com.aurora.agent.tools.BackgroundScreens.of(phone)
            val pkg = screens.get(id)?.pkg ?: return@runCatching "No app is known on this screen."
            phone.system("am force-stop $pkg", 15)
            val r = phone.system(com.aurora.agent.tools.ScreenScript.openAppOn(pkg, id), 30)
            if (!r.ok || r.stdout.contains("Error") || r.stderr.contains("Error")) (r.error ?: (r.stderr + r.stdout).trim().take(200)).ifEmpty { "am start failed" }
            else { screens.update(id) { it.copy(launchedAt = System.currentTimeMillis()) }; null }
        }.getOrElse { it.message ?: it.javaClass.simpleName }
        override suspend fun rotate(id: Int): String? = runCatching {
            val screens = com.aurora.agent.tools.BackgroundScreens.of(phone)
            val s = screens.get(id) ?: return@runCatching "The screen is closed."
            phone.displayResize(id, s.height, s.width, s.dpi)
            screens.update(id) { it.copy(width = s.height, height = s.width) }
            null
        }.getOrElse { it.message ?: it.javaClass.simpleName }
        override fun stop(id: Int) {
            viewModelScope.launch { runCatching { com.aurora.agent.tools.BackgroundScreens.of(phone).close(phone, id) } }
        }
    }

    /** Unsent text per chat, so switching chats doesn't lose what was typed. */
    val drafts = HashMap<String, String>()

    /** A message another screen prepared for the composer (the plugins screen's "Edit with AI"). */
    var pendingDraft: String? = null

    fun currentMode(): PermissionMode = session.currentMode()

    // ---------------------------------------------------------------- messages

    /** Sends a message; "/compact [what to focus on]" compacts the chat instead. */
    fun send(text: String) {
        val t = text.trim()
        if (t == "/compact" || t.startsWith("/compact ")) {
            session.compact(t.removePrefix("/compact").trim().ifEmpty { null })
            return
        }
        session.send(text)
    }

    fun compact(focus: String? = null) = session.compact(focus)
    fun addAttachments(items: List<Attachment>) = session.addAttachments(items)
    fun removeAttachment(id: String) = session.removeAttachment(id)

    /**
     * Attaches the phone's current location to the message being written, as a small text file the
     * model reads (coordinates, address, Google Maps link).
     */
    fun attachLocation() {
        val target = session
        target.notify("Getting your location…")
        viewModelScope.launch {
            try {
                val text = mgr.locationNote()
                val app = getApplication<Application>()
                val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val dir = java.io.File(app.filesDir, "shared").apply { mkdirs() }
                    java.io.File(dir, "location-" + System.currentTimeMillis() + ".txt").apply { writeText(text) }
                }
                // Aurora's own file: read back through the content resolver like any attachment.
                val uri = "file://" + file.absolutePath
                target.addAttachments(
                    listOf(
                        Attachment(
                            com.aurora.agent.model.newId(), uri, "My location.txt", "text/plain",
                            file.length(), com.aurora.agent.model.AttachmentKind.TEXT,
                        ),
                    ),
                )
                target.notify("Location attached: " + (text.lineSequence().drop(1).firstOrNull()?.removePrefix("Address: ")?.take(60) ?: "coordinates"))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                target.notify("Couldn't get your location: " + (e.message ?: e.javaClass.simpleName).take(140))
            }
        }
    }
    fun stop() = session.stop()

    /** Kill switch: stops this chat and every other running one, and puts this chat in Read-only. */
    fun emergencyStop() {
        mgr.activity.value.keys.forEach { id -> mgr.session(id)?.stop() }
        session.stop()
        setMode(PermissionMode.READ_ONLY)
    }

    fun decide(toolId: String, approve: Boolean) = session.decide(toolId, approve)
    fun control(toolId: String, c: ToolControl) = session.control(toolId, c)
    fun stopJob(jobId: String) = session.stopJob(jobId)
    fun undo(toolId: String) = session.undo(toolId)
    fun retryLast() = session.retryLast()
    fun clearNotice() = session.clearNotice()

    /** Answer to an ask_user card; null skips it. */
    fun answer(toolId: String, text: String?) = session.answer(toolId, text)
    fun isAsking(toolId: String): Boolean = session.isAsking(toolId)

    /** Undoable file changes made after a user message (shown before editing, resending or reverting). */
    fun changesAfter(messageId: String): Int = session.changesAfter(messageId)

    /** Edit, resend or revert to a user message; REVERT hands its text back via [onRestoreText]. */
    fun rewind(messageId: String, mode: ChatSession.Rewind, newText: String?, undoFiles: Boolean, onRestoreText: (String) -> Unit) {
        val chat = session.id
        session.rewind(messageId, mode, newText, undoFiles) { text ->
            if (text != null) {
                drafts[chat] = text
                onRestoreText(text)
            }
        }
    }
    fun cancelQueued(id: String) = session.cancelQueued(id)
    fun takeQueuedForEdit(id: String): String? = session.takeQueuedForEdit(id)

    // ---------------------------------------------------------------- chats

    fun newChat() = mgr.newChat()
    fun selectProject(id: String?) = mgr.selectProject(id)
    fun saveProject(p: Project) = mgr.saveProject(p)
    fun deleteProject(id: String) = mgr.deleteProject(id)
    fun newProjectId(): String = AppGraph.projects(getApplication()).newId()
    fun openChat(id: String) = mgr.openChat(id)
    fun deleteChat(id: String) = mgr.deleteChat(id)

    // ---------------------------------------------------------------- workspaces, models, prompts

    fun selectWorkspace(id: String?) = mgr.selectWorkspace(id)

    /** Returns an error message, or null on success. */
    fun addWorkspace(uri: Uri): String? {
        val name = uri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')?.ifBlank { null } ?: "Folder"
        val ws = try {
            workspaceStore.add(uri, name)
        } catch (e: Exception) {
            return "Couldn't get lasting access to that folder: ${e.message}"
        }
        selectWorkspace(ws.id)
        return null
    }

    fun removeWorkspace(id: String) = mgr.removeWorkspace(id)

    /** Sets the mode for this chat only (its live subagents follow it); other chats keep their own. */
    fun setMode(mode: PermissionMode) = session.setMode(mode)

    /** A subagent chat keeps its own model; everywhere else the pick becomes the app-wide default. */
    fun selectModel(model: ModelInfo) {
        if (session.state.value.modelOverride != null) session.setModelOverride(model) else store.selectModel(model)
    }

    fun setActivePrompt(id: String) = store.setActivePrompt(id)

    /** How hard this chat's model thinks; kept for this chat only, used from its next request on. */
    fun setReasoning(level: com.aurora.agent.model.ReasoningLevel) = session.setReasoningOverride(level)

    fun refreshModels(providerId: String) {
        viewModelScope.launch { repo.refresh(providerId) }
    }
}
