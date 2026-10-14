package com.aurora.agent.session

import android.app.Application
import com.aurora.agent.data.AppGraph
import com.aurora.agent.data.Project
import com.aurora.agent.data.Settings
import com.aurora.agent.model.ChatUiState
import com.aurora.agent.model.ErrorBlock
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.Providers
import com.aurora.agent.model.Role
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.ToolResult
import com.aurora.agent.model.Workspace
import com.aurora.agent.model.newId
import com.aurora.agent.service.AgentService
import com.aurora.agent.provider.Provider
import com.aurora.agent.tools.AskOutcome
import com.aurora.agent.tools.DeviceTools
import com.aurora.agent.tools.DirectFiles
import com.aurora.agent.tools.LocationSource
import com.aurora.agent.tools.LocationTools
import com.aurora.agent.service.AndroidLocationSource
import com.aurora.agent.tools.SubagentLauncher
import com.aurora.agent.tools.UserAsker
import com.aurora.agent.tools.ToolRuntime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What the chat list and banners show about a live session. */
data class SessionActivity(
    val chatId: String,
    val running: Boolean,
    val awaitingApproval: Boolean,
    val backgroundJobs: Int,
    val isSubagent: Boolean,
    val parentChatId: String?,
    val status: String?,
)

/**
 * Owns every live chat. Chats keep running when the user opens another one, and subagents are
 * just more sessions that report back to the call that started them. Lives as long as the process,
 * which the foreground service keeps alive while anything is running.
 */
class SessionManager(
    internal val app: Application,
    internal val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : SubagentLauncher, UserAsker {

    /** Test seams: swap the model provider or the tools without network or storage. Unused in the app. */
    internal var providerFor: ((ModelInfo) -> Provider)? = null
    internal var toolsFor: ((ChatSession, ModelInfo?) -> ToolRuntime?)? = null

    internal val scope = CoroutineScope(SupervisorJob() + dispatcher)

    internal val store = AppGraph.store(app)
    internal val repo = AppGraph.models(app)
    internal val workspaceStore = AppGraph.workspaces(app)
    internal val chatStore = AppGraph.chats(app)
    internal val durableJobs = AppGraph.durableJobs(app)
    internal val audit = AppGraph.audit(app)
    internal val undoStore = AppGraph.undo(app)

    /**
     * Read access to every file on the phone (writes there always need approval), shared by all chats.
     * Aurora's own data folder is excluded because it holds the key vault.
     */
    private val device: DeviceTools by lazy {
        DeviceTools(
            undoStore = undoStore,
            home = android.os.Environment.getExternalStorageDirectory(),
            privateDirs = listOfNotNull(app.filesDir?.parentFile),
            granted = { DirectFiles.granted() },
        )
    }

    internal fun deviceTools(): DeviceTools = device

    private val system: com.aurora.agent.tools.SystemTools by lazy {
        com.aurora.agent.tools.SystemTools(app, com.aurora.agent.data.SystemRecoveryStore(app)) { settings() }
    }
    internal fun systemTools(): com.aurora.agent.tools.SystemTools = system

    /** The Shizuku shell and the Termux shell behind screen_ui, phone and ensure_tools. */
    internal val phoneBackend: com.aurora.agent.tools.PhoneBackend by lazy { com.aurora.agent.tools.AndroidPhoneBackend(app) }

    /** Recovery remains reachable even if the original chat is gone or another folder is active. */
    internal suspend fun restoreFile(workspaceId: String, undoId: String): String {
        if (workspaceId == DeviceTools.UNDO_SCOPE) return device.undo(undoId)
        val ws = workspace(workspaceId) ?: throw com.aurora.agent.tools.ToolError("Reattach the original workspace to restore this backup.")
        return com.aurora.agent.tools.WorkspaceTools(app, ws, undoStore, com.aurora.agent.tools.JobRegistry(),
            { settings() }, null, "recovery", device).undo(undoId)
    }

    /** Where the phone is; asks for the permission when needed. Tests replace it. */
    internal var locationSource: LocationSource = AndroidLocationSource(app)

    private val location: LocationTools by lazy {
        LocationTools(
            { locationSource.current() },
            googleKey = { store.apiKey(GOOGLE_MAPS_KEY_ID)?.takeIf { isGoogleMapsKey(it) } },
            imagery = com.aurora.agent.tools.GeoImagery(java.io.File(app.filesDir, "tool-images")),
            webSearch = { query ->
                val web = com.aurora.agent.tools.WebTools(connectorHub, includeFetch = false, includeSearch = true, appContext = app) { settings() }
                val r = web.execute(
                    com.aurora.agent.model.ModelEvent.ToolCall(
                        newId(), "web_search",
                        org.json.JSONObject().put("query", query).put("max_results", 6).toString(),
                    ),
                )
                if (r.isError) null else r.output
            },
        )
    }

    internal fun locationTools(): LocationTools = location

    /** The phone's location as a short text block for attaching to a message, with an address and map link. */
    suspend fun locationNote(): String = location.describeForMessage(locationSource.current())
    internal val usageLog = AppGraph.usage(app)
    internal val projectStore = AppGraph.projects(app)
    internal val artifacts = AppGraph.artifacts(app)
    internal val connectorHub = AppGraph.connectors(app)
    internal val plugins = AppGraph.plugins(app)

    /**
     * Observing hooks. Events fire from the chat; enabled and already-approved plugins' tools run
     * in the background. A hook tool's workspace is the one of the chat the event came from.
     */
    internal val hooks = com.aurora.agent.plugins.PluginHooks(
        app, plugins, plugins.store, scope,
        workspacePath = { chatId ->
            chatId?.let { sessionId ->
                session(sessionId)?.workspace()?.let { ws ->
                    com.aurora.agent.tools.WorkspaceFs.realPathOf(ws.treeUri)
                }
            }
        },
    )

    /** Mode used by the offline demo and chats without a workspace. */
    private val _demoMode = MutableStateFlow(PermissionMode.ASK)
    val demoMode: StateFlow<PermissionMode> = _demoMode.asStateFlow()

    private val sessions = LinkedHashMap<String, ChatSession>()
    private val statusText = HashMap<String, String>()

    private val _current = MutableStateFlow(newSession(ChatUiState(workspaceId = workspaceStore.state.value.activeId)))
    val current: StateFlow<ChatSession> = _current.asStateFlow()

    private val _activity = MutableStateFlow<Map<String, SessionActivity>>(emptyMap())
    val activity: StateFlow<Map<String, SessionActivity>> = _activity.asStateFlow()

    private val subagentLock = Mutex()
    private val runningSubagents = MutableStateFlow(0)
    private var serviceOn = false

    init {
        scope.launch(Dispatchers.IO) { chatStore.loadIndex() }
        scope.launch { resumeDurableJobs() }
    }

    /**
     * Aurora was closed or killed while background commands ran in Termux: open the chats they belong
     * to (without showing them) and watch the jobs again. The results land on the cards and ride along
     * with the user's next message; the model is not called for them.
     */
    private suspend fun resumeDurableJobs() {
        val refs = withContext(Dispatchers.IO) { runCatching { durableJobs.all() }.getOrDefault(emptyList()) }
        for (chatId in refs.map { it.chatId }.distinct()) {
            if (session(chatId) == null) {
                val loaded = withContext(Dispatchers.IO) { chatStore.load(chatId) }
                if (loaded == null) {
                    withContext(Dispatchers.IO) { durableJobs.removeChat(chatId) }
                    continue
                }
                if (session(chatId) == null) restoreSession(chatId, loaded)
            }
            val live = session(chatId)?.jobs?.all()?.map { it.toolId }?.toSet() ?: emptySet()
            // Entries for jobs the chat no longer has (rewound, already finished) are dropped.
            withContext(Dispatchers.IO) { refs.filter { it.chatId == chatId && it.callId !in live }.forEach { durableJobs.remove(chatId, it.callId) } }
        }
    }

    private fun restoreSession(id: String, loaded: com.aurora.agent.data.LoadedChat): ChatSession {
        val wsId = loaded.workspaceId?.takeIf { workspace(it) != null }
        val project = projectStore.get(loaded.projectId)
        return newSession(
            ChatUiState(
                chatId = id,
                workspaceId = wsId,
                parentChatId = loaded.parentId,
                projectId = project?.id,
                modelOverride = project?.model,
                permissionMode = loaded.permissionMode,
                reasoningOverride = loaded.reasoningOverride,
                messages = loaded.messages,
            ),
        ).also { it.reattachJobs() }
    }

    fun settings(): Settings = store.state.value

    fun workspace(id: String?): Workspace? =
        id?.let { wid -> workspaceStore.state.value.workspaces.firstOrNull { it.id == wid } }

    fun setDemoMode(mode: PermissionMode) {
        _demoMode.value = mode
    }

    private fun newSession(initial: ChatUiState): ChatSession =
        ChatSession(this, initial).also { synchronized(sessions) { sessions[it.id] = it } }

    fun session(id: String): ChatSession? = synchronized(sessions) { sessions[id] }

    /** Live chats whose parent is [parentId] — the subagents currently acting for that chat. */
    fun subagentSessions(parentId: String): List<ChatSession> =
        synchronized(sessions) { sessions.values.filter { it.state.value.parentChatId == parentId } }

    // ---------------------------------------------------------------- navigation

    /**
     * Opens a fresh chat. Whatever was running keeps running. In a project ([projectId], by default
     * the current chat's), the chat gets the project's folder and default model.
     */
    fun newChat(
        workspaceId: String? = workspaceStore.state.value.activeId,
        projectId: String? = _current.value.state.value.projectId,
    ) {
        val project = projectStore.get(projectId)
        val ws = if (project != null) project.workspaceId?.takeIf { workspace(it) != null } else workspaceId
        if (ws != null) workspaceStore.setActive(ws)
        val cur = _current.value
        val st = cur.state.value
        if (st.messages.isEmpty() && !st.running && st.parentChatId == null) {
            // Reuse the empty chat instead of piling up blank ones.
            cur.mutate { it.copy(workspaceId = ws, projectId = project?.id, modelOverride = project?.model) }
            return
        }
        cur.persist()
        _current.value = newSession(ChatUiState(workspaceId = ws, projectId = project?.id, modelOverride = project?.model))
        evictIdle()
    }

    /** Starts a chat in [projectId] (null = no project). */
    fun selectProject(projectId: String?) {
        newChat(workspaceId = workspaceStore.state.value.activeId, projectId = projectId)
    }

    /** Saves a project; open chats in it pick up the change on their next message. */
    fun saveProject(p: Project) {
        projectStore.upsert(p)
    }

    fun deleteProject(id: String) {
        projectStore.delete(id)
        val affected = synchronized(sessions) { sessions.values.filter { it.state.value.projectId == id } }
        affected.forEach { s -> s.mutate { it.copy(projectId = null) } }
    }

    /** Shows a chat: live if it's in memory (running chats and subagents), otherwise loaded from disk. */
    fun openChat(id: String) {
        if (id == _current.value.id) return
        _current.value.persist()
        session(id)?.let {
            _current.value = it
            it.state.value.workspaceId?.let { ws -> if (workspace(ws) != null) workspaceStore.setActive(ws) }
            evictIdle()
            return
        }
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { chatStore.load(id) } ?: return@launch
            session(id)?.let {
                _current.value = it
                return@launch
            }
            val wsId = loaded.workspaceId?.takeIf { workspace(it) != null }
            if (wsId != null) workspaceStore.setActive(wsId)
            _current.value = restoreSession(id, loaded)
            evictIdle()
        }
    }

    fun deleteChat(id: String) {
        val s = session(id)
        if (s != null) {
            s.close()
            synchronized(sessions) { sessions.remove(id) }
        }
        if (id == _current.value.id) {
            _current.value = newSession(ChatUiState(workspaceId = workspaceStore.state.value.activeId))
        }
        publishActivity()
        scope.launch(Dispatchers.IO) {
            runCatching { durableJobs.removeChat(id) }
            chatStore.delete(id)
        }
    }

    /** Switching folder: an empty chat just moves; otherwise a new chat starts in that folder. */
    fun selectWorkspace(id: String?) {
        workspaceStore.setActive(id)
        val st = _current.value.state.value
        if (st.workspaceId == id && st.projectId == null) return
        newChat(id, projectId = null)
    }

    fun removeWorkspace(id: String) {
        workspaceStore.remove(id)
        projectStore.detachWorkspace(id)
        val affected = synchronized(sessions) { sessions.values.filter { it.state.value.workspaceId == id } }
        affected.forEach { it.stop() }
        if (_current.value.state.value.workspaceId == id) newChat(null, projectId = null)
    }

    /** Drops idle chats from memory (they are saved); running ones, subagents at work and the current chat stay. */
    private fun evictIdle() {
        val cur = _current.value.id
        val drop = synchronized(sessions) {
            sessions.values.filter { s ->
                s.id != cur && !s.state.value.running && !s.hasRunningJobs && !s.awaitingApproval &&
                    s.state.value.queue.isEmpty()
            }.filter { s ->
                // Keep a subagent while its lead is alive, so its card can open it instantly.
                val parent = s.state.value.parentChatId
                parent == null || sessions[parent] == null
            }
        }
        drop.forEach { s ->
            s.persist()
            s.close()
            synchronized(sessions) { sessions.remove(s.id) }
        }
        if (drop.isNotEmpty()) publishActivity()
    }

    // ---------------------------------------------------------------- activity and the service

    /** Called by sessions whenever their running, approval or job state may have changed. */
    internal fun onActivity(session: ChatSession, status: String?) {
        if (status != null) synchronized(statusText) { statusText[session.id] = status }
        scope.launch { publishActivity() }
    }

    private fun publishActivity() {
        val all = synchronized(sessions) { sessions.values.toList() }
        val map = all.associate { s ->
            val st = s.state.value
            s.id to SessionActivity(
                chatId = s.id,
                running = st.running,
                awaitingApproval = s.awaitingApproval,
                backgroundJobs = s.jobs.all().count { it.running },
                isSubagent = st.parentChatId != null,
                parentChatId = st.parentChatId,
                status = synchronized(statusText) { statusText[s.id] },
            )
        }.filterValues { it.running || it.awaitingApproval || it.backgroundJobs > 0 }
        _activity.value = map

        // One notification for everything: the service keeps the process alive while anything works.
        val busy = map.values.filter { it.running || it.backgroundJobs > 0 }
        if (busy.isEmpty()) {
            if (serviceOn) {
                serviceOn = false
                AgentService.stop(app)
            }
            return
        }
        val waiting = map.values.count { it.awaitingApproval }
        val lead = busy.firstOrNull { it.chatId == _current.value.id } ?: busy.first()
        val text = when {
            waiting > 0 -> if (waiting == 1) "Waiting for your approval" else "$waiting chats wait for your approval"
            busy.size == 1 -> lead.status ?: if (lead.running) "Working…" else "Background jobs running"
            else -> "${busy.size} chats working · " + (lead.status ?: "Working…")
        }
        if (!serviceOn) {
            serviceOn = true
            AgentService.start(app, text)
        } else {
            AgentService.update(app, text)
        }
    }

    // ---------------------------------------------------------------- questions

    override suspend fun askUser(chatId: String, toolCallId: String, timeoutSec: Int): AskOutcome {
        val s = session(chatId) ?: return AskOutcome.Skipped
        return s.awaitAnswer(toolCallId, timeoutSec)
    }

    // ---------------------------------------------------------------- subagents

    /** Undoable file changes a subagent chat made, live or from its saved file. */
    internal fun subagentChanges(chatId: String): List<ToolBlock> {
        val msgs = session(chatId)?.state?.value?.messages ?: runCatching { chatStore.load(chatId)?.messages }.getOrNull() ?: return emptyList()
        return msgs.flatMap { it.blocks }.filterIsInstance<ToolBlock>().flatMap { b ->
            val own = if (b.undoId != null && !b.undone && b.status == com.aurora.agent.model.ToolStatus.DONE) listOf(b) else emptyList()
            own + (b.agentChatId?.let { subagentChanges(it) } ?: emptyList())
        }
    }

    /**
     * Runs a subagent for a spawn_agent call: a new chat in the same folder with its own model and
     * prompt, visible in the chat list and openable from the call's card. Returns its final report.
     * Cancelling the call (stop, time limit) stops the subagent.
     */
    override suspend fun runSubagent(parentChatId: String, toolCallId: String, task: String, modelHint: String?): ToolResult {
        val parent = session(parentChatId)
            ?: return ToolResult(output = "Error: the lead chat is gone.", isError = true, summary = "No lead chat")
        if (task.isBlank()) {
            return ToolResult(output = "Error: task is empty. Describe the whole job.", isError = true, summary = "Empty task")
        }
        val s = settings()
        val model = resolveModel(modelHint, parent.runModel ?: parent.model(), parent.project()?.subagentModel)
            ?: return ToolResult(output = "Error: no model is available for the subagent.", isError = true, summary = "No model")

        // Wait for a free slot so a burst of spawns doesn't hit rate limits all at once.
        var announced = false
        while (true) {
            val got = subagentLock.withLock {
                if (runningSubagents.value < settings().maxParallelSubagents.coerceAtLeast(1)) {
                    runningSubagents.value = runningSubagents.value + 1
                    true
                } else {
                    false
                }
            }
            if (got) break
            if (!announced) {
                announced = true
                parent.updateTool(toolCallId) {
                    it.copy(summary = "Queued: ${s.maxParallelSubagents} subagents already running")
                }
            }
            runningSubagents.first { it < settings().maxParallelSubagents.coerceAtLeast(1) }
        }

        val started = System.currentTimeMillis()
        val child = newSession(
            ChatUiState(
                chatId = newId(),
                parentChatId = parentChatId,
                workspaceId = parent.state.value.workspaceId,
                projectId = parent.state.value.projectId,
                modelOverride = model,
                // The subagent acts for its parent chat: it starts in the parent's mode and level, and setMode keeps
                // it in step while it runs.
                permissionMode = parent.currentMode(),
                reasoningOverride = parent.state.value.reasoningOverride,
            ),
        )
        try {
            parent.updateTool(toolCallId) {
                it.copy(agentChatId = child.id, summary = "Subagent · ${model.name}: " + task.lineSequence().first().take(60))
            }
            child.startTask(task)
            child.awaitSettled()
            return report(child, model, started)
        } finally {
            withContext(NonCancellable) {
                if (child.state.value.running || child.hasRunningJobs) child.stop()
                child.persist()
                subagentLock.withLock { runningSubagents.value = runningSubagents.value - 1 }
                publishActivity()
            }
        }
    }

    private fun report(child: ChatSession, model: ModelInfo, started: Long): ToolResult {
        val msgs = child.state.value.messages
        val firstTask = msgs.indexOfFirst { it.role == Role.USER }
        val after = msgs.drop(firstTask + 1).filter { it.role == Role.ASSISTANT }
        val tools = after.flatMap { it.blocks }.filterIsInstance<ToolBlock>()
        val lastText = after.lastOrNull { m -> m.blocks.any { it is TextBlock && it.text.isNotBlank() } }
            ?.blocks?.filterIsInstance<TextBlock>()?.joinToString("\n\n") { it.text.trim() }.orEmpty()
        val error = after.lastOrNull()?.blocks?.filterIsInstance<ErrorBlock>()?.lastOrNull()?.message
        val secs = (System.currentTimeMillis() - started) / 1000
        val header = "Subagent (${model.name}) finished in ${secs}s after ${tools.size} tool call" +
            (if (tools.size == 1) "" else "s") + "."
        val sb = StringBuilder(header)
        if (lastText.isNotBlank()) sb.append("\n\n--- report ---\n").append(lastText)
        if (error != null) sb.append("\n\nIt stopped with an error: ").append(error)
        if (lastText.isBlank() && error == null) {
            sb.append("\n\nIt wrote no report. Its tool calls:\n")
            tools.takeLast(30).forEach { sb.append("- ").append(it.name).append(": ").append(it.summary).append('\n') }
        }
        return ToolResult(
            output = sb.toString().trim(),
            isError = error != null && lastText.isBlank(),
            summary = if (error != null) "Subagent stopped: ${error.take(60)}" else "Subagent done · ${tools.size} tools · ${secs}s",
        )
    }

    /**
     * The model a subagent runs on: the one the agent named (matched against the fetched model
     * lists by id, id without vendor, or name), else the default from Settings, else the lead's.
     */
    internal fun resolveModel(hint: String?, lead: ModelInfo?, preferred: ModelInfo? = null): ModelInfo? {
        val s = settings()
        val h = hint?.trim().orEmpty()
        if (h.isNotEmpty()) {
            val lists = repo.lists.value
            val order = (listOfNotNull(lead?.providerId, s.subagentModel?.providerId) + lists.keys).distinct()
            for (pid in order) {
                if (pid == Providers.DEMO.id && lead?.providerId != Providers.DEMO.id) continue
                val preset = Providers.byId(pid) ?: continue
                if (!s.isConfigured(preset)) continue
                val models = lists[pid]?.models.orEmpty()
                val hit = models.firstOrNull { it.id.equals(h, ignoreCase = true) }
                    ?: models.firstOrNull { it.id.substringAfter('/').equals(h.substringAfter('/'), ignoreCase = true) }
                    ?: models.firstOrNull { it.name.equals(h, ignoreCase = true) }
                if (hit != null) return hit
            }
            // Not in any list (lists may be stale): try the id as given on the lead's provider.
            lead?.let { return ModelInfo(id = h, name = h, providerId = it.providerId) }
        }
        return preferred ?: s.subagentModel ?: lead
    }
}

/** Vault entry for the optional Google Maps Platform key (Places, Routes, Maps Embed). */
const val GOOGLE_MAPS_KEY_ID = "google-maps"

/**
 * Google Maps Platform keys are always "AIza" plus 35 letters, digits, - or _. Anything else
 * (another map service's key) would only make every Google call fail, so it's never used for Google.
 */
fun isGoogleMapsKey(key: String): Boolean = Regex("^AIza[0-9A-Za-z_-]{35}$").matches(key.trim())
