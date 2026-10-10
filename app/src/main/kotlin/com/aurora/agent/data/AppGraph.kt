package com.aurora.agent.data

import android.app.Application
import android.content.Context
import com.aurora.agent.BuildConfig
import com.aurora.agent.session.SessionManager

/** Process-wide singletons shared by all screens. */
object AppGraph {
    @Volatile private var storeRef: SettingsStore? = null
    @Volatile private var modelsRef: ModelRepository? = null
    @Volatile private var workspacesRef: WorkspaceStore? = null
    @Volatile private var chatsRef: ChatStore? = null
    @Volatile private var auditRef: AuditLog? = null
    @Volatile private var undoRef: UndoStore? = null
    @Volatile private var usageRef: UsageLog? = null
    @Volatile private var durableJobsRef: DurableJobStore? = null
    @Volatile private var sessionsRef: SessionManager? = null
    @Volatile private var projectsRef: ProjectStore? = null
    @Volatile private var artifactsRef: ArtifactStore? = null
    @Volatile private var connectorsRef: com.aurora.agent.connectors.ConnectorHub? = null
    @Volatile private var pluginsRef: com.aurora.agent.plugins.PluginRegistry? = null

    /** Installed plugins and which of them count as enabled. */
    fun plugins(context: Context): com.aurora.agent.plugins.PluginRegistry =
        pluginsRef ?: synchronized(this) {
            pluginsRef ?: com.aurora.agent.plugins.PluginRegistry(
                com.aurora.agent.plugins.PluginStore(java.io.File(context.applicationContext.filesDir, "plugins")),
                bootGraceSeconds = com.aurora.agent.plugins.PluginRegistry.BOOT_GRACE_SECONDS,
            ).also { registry ->
                // A crash while plugins are active leaves the marker the next launch recovers from.
                com.aurora.agent.provider.DebugLog.onCrash { registry.noteCrashIfActive() }
                pluginsRef = registry
            }
        }

    /** Installed connectors and the code that runs them. */
    fun connectors(context: Context): com.aurora.agent.connectors.ConnectorHub =
        connectorsRef ?: synchronized(this) {
            connectorsRef ?: com.aurora.agent.connectors.ConnectorHub(
                context.applicationContext,
                com.aurora.agent.connectors.ConnectorStore(context.applicationContext),
            ).also { connectorsRef = it }
        }

    fun projects(context: Context): ProjectStore =
        projectsRef ?: synchronized(this) {
            projectsRef ?: ProjectStore(context.applicationContext).also { projectsRef = it }
        }

    fun artifacts(context: Context): ArtifactStore =
        artifactsRef ?: synchronized(this) {
            artifactsRef ?: ArtifactStore(context.applicationContext.filesDir).also { artifactsRef = it }
        }

    /** Every live chat; outlives screens and view models so runs continue in the background. */
    fun sessions(context: Context): SessionManager =
        sessionsRef ?: synchronized(this) {
            sessionsRef ?: SessionManager(context.applicationContext as Application).also { sessionsRef = it }
        }

    /** The live chats if the app process already created them; never creates them (a notification button must not start a session). */
    fun sessionsOrNull(): SessionManager? = sessionsRef

    /** Detached Termux jobs Aurora is still waiting for (see [DurableJobStore]). */
    fun durableJobs(context: Context): DurableJobStore =
        durableJobsRef ?: synchronized(this) {
            durableJobsRef ?: DurableJobStore(context.applicationContext).also { durableJobsRef = it }
        }

    fun usage(context: Context): UsageLog =
        usageRef ?: synchronized(this) {
            usageRef ?: UsageLog(context.applicationContext).also { usageRef = it }
        }

    fun store(context: Context): SettingsStore =
        storeRef ?: synchronized(this) {
            storeRef ?: SettingsStore(context.applicationContext).also {
                com.aurora.agent.provider.DebugLog.init(context.applicationContext.filesDir)
                com.aurora.agent.provider.DebugLog.installCrashHandler()
                it.applySeedKeys(
                    mapOf(
                        "openrouter" to BuildConfig.SEED_OPENROUTER,
                        "opencode" to BuildConfig.SEED_OPENCODE,
                        "opencode-go" to BuildConfig.SEED_OPENCODE,
                        "cline" to BuildConfig.SEED_CLINE,
                    ),
                )
                // A CARTO key saved in the Google field by older versions moves to its own slot.
                val g = it.apiKey(com.aurora.agent.session.GOOGLE_MAPS_KEY_ID)
                if (g != null && !com.aurora.agent.session.isGoogleMapsKey(g) && com.aurora.agent.service.MapTiles.looksLikeCartoKey(g)) {
                    if (it.apiKey(com.aurora.agent.service.MapTiles.CARTO_KEY_ID).isNullOrBlank()) {
                        it.setApiKey(com.aurora.agent.service.MapTiles.CARTO_KEY_ID, g)
                    }
                    it.setApiKey(com.aurora.agent.session.GOOGLE_MAPS_KEY_ID, null)
                }
                com.aurora.agent.service.MapTiles.cartoKey = it.apiKey(com.aurora.agent.service.MapTiles.CARTO_KEY_ID)
                // One place decides how hard Aurora may work the phone (commands, searches, checkpoints).
                val settingsStore = it
                val sampler = com.aurora.agent.service.DeviceSampler(context.applicationContext)
                com.aurora.agent.service.Governor.install(sampler::sample) { com.aurora.agent.service.PerfMode.parse(settingsStore.state.value.perfMode) }
                storeRef = it
            }
        }

    fun models(context: Context): ModelRepository =
        modelsRef ?: synchronized(this) {
            modelsRef ?: ModelRepository(store(context)).also { modelsRef = it }
        }

    fun workspaces(context: Context): WorkspaceStore =
        workspacesRef ?: synchronized(this) {
            workspacesRef ?: WorkspaceStore(context.applicationContext).also { workspacesRef = it }
        }

    fun chats(context: Context): ChatStore =
        chatsRef ?: synchronized(this) {
            chatsRef ?: ChatStore(context.applicationContext).also { chatsRef = it }
        }

    fun audit(context: Context): AuditLog =
        auditRef ?: synchronized(this) {
            auditRef ?: AuditLog(context.applicationContext).also { auditRef = it }
        }

    fun undo(context: Context): UndoStore =
        undoRef ?: synchronized(this) {
            undoRef ?: UndoStore(context.applicationContext).also { undoRef = it }
        }
}
