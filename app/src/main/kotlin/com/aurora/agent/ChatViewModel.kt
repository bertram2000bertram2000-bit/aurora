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

    /** Unsent text per chat, so switching chats doesn't lose what was typed. */
    val drafts = HashMap<String, String>()

    /** A message another screen prepared for the composer (the plugins screen's "Edit with AI"). */
    var pendingDraft: String? = null

    fun currentMode(): PermissionMode = session.currentMode()

    // ---------------------------------------------------------------- messages

    fun send(text: String) = session.send(text)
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

    /** Kill switch: stops this chat and every other running one, and drops this chat's folder to Read-only. */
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

    fun setMode(mode: PermissionMode) {
        val ws = session.workspace()
        if (ws != null) workspaceStore.setMode(ws.id, mode) else mgr.setDemoMode(mode)
    }

    /** A subagent chat keeps its own model; everywhere else the pick becomes the app-wide default. */
    fun selectModel(model: ModelInfo) {
        if (session.state.value.modelOverride != null) session.setModelOverride(model) else store.selectModel(model)
    }

    fun setActivePrompt(id: String) = store.setActivePrompt(id)

    /** How hard models think; used from the next request on. */
    fun setReasoning(level: com.aurora.agent.model.ReasoningLevel) = store.setReasoning(level)

    fun refreshModels(providerId: String) {
        viewModelScope.launch { repo.refresh(providerId) }
    }
}
