package com.aurora.agent.data

import android.content.Context

/** Process-wide singletons shared by all screens. */
object AppGraph {
    @Volatile private var storeRef: SettingsStore? = null
    @Volatile private var modelsRef: ModelRepository? = null
    @Volatile private var workspacesRef: WorkspaceStore? = null
    @Volatile private var chatsRef: ChatStore? = null
    @Volatile private var auditRef: AuditLog? = null
    @Volatile private var undoRef: UndoStore? = null
    @Volatile private var usageRef: UsageLog? = null

    fun usage(context: Context): UsageLog =
        usageRef ?: synchronized(this) {
            usageRef ?: UsageLog(context.applicationContext).also { usageRef = it }
        }

    fun store(context: Context): SettingsStore =
        storeRef ?: synchronized(this) {
            storeRef ?: SettingsStore(context.applicationContext).also { storeRef = it }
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
