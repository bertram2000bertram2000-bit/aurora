package com.aurora.agent.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.Workspace
import com.aurora.agent.model.newId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class WorkspaceState(
    val workspaces: List<Workspace> = emptyList(),
    val activeId: String? = null,
) {
    val active: Workspace? get() = workspaces.firstOrNull { it.id == activeId }
}

/** Folders the user granted access to, and which one the current chat is sandboxed to. */
class WorkspaceStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("aurora_workspaces", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<WorkspaceState> = _state.asStateFlow()

    /** Takes a persistable grant so access survives restarts, then activates the workspace. */
    fun add(treeUri: Uri, name: String): Workspace {
        appContext.contentResolver.takePersistableUriPermission(
            treeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        val existing = _state.value.workspaces.firstOrNull { it.treeUri == treeUri.toString() }
        if (existing != null) {
            setActive(existing.id)
            return existing
        }
        val ws = Workspace(newId(), name, treeUri.toString())
        edit { it.copy(workspaces = it.workspaces + ws, activeId = ws.id) }
        return ws
    }

    /** Forgets the folder and gives the grant back to Android. Files are untouched. */
    fun remove(id: String) {
        val ws = _state.value.workspaces.firstOrNull { it.id == id } ?: return
        runCatching {
            appContext.contentResolver.releasePersistableUriPermission(
                Uri.parse(ws.treeUri),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        edit { s ->
            s.copy(
                workspaces = s.workspaces.filterNot { it.id == id },
                activeId = if (s.activeId == id) null else s.activeId,
            )
        }
    }

    fun setActive(id: String?) = edit { it.copy(activeId = id) }

    fun setMode(id: String, mode: PermissionMode) = edit { s ->
        s.copy(workspaces = s.workspaces.map { if (it.id == id) it.copy(mode = mode) else it })
    }

    fun rename(id: String, name: String) = edit { s ->
        s.copy(workspaces = s.workspaces.map { if (it.id == id) it.copy(name = name.ifBlank { it.name }) else it })
    }

    /** False when the user revoked access in Android settings or the folder is gone. */
    fun hasAccess(ws: Workspace): Boolean =
        appContext.contentResolver.persistedUriPermissions.any {
            it.uri.toString() == ws.treeUri && it.isReadPermission && it.isWritePermission
        }

    private fun edit(f: (WorkspaceState) -> WorkspaceState) {
        val next = f(_state.value)
        _state.value = next
        persist(next)
    }

    private fun load(): WorkspaceState {
        val list = prefs.getString("list", null)?.let { raw ->
            runCatching {
                val a = JSONArray(raw)
                List(a.length()) { i ->
                    val o = a.getJSONObject(i)
                    Workspace(
                        id = o.getString("id"),
                        name = o.getString("name"),
                        treeUri = o.getString("uri"),
                        mode = runCatching { PermissionMode.valueOf(o.getString("mode")) }.getOrDefault(PermissionMode.ASK),
                        createdAt = o.optLong("created", 0L),
                    )
                }
            }.getOrNull()
        } ?: emptyList()
        val active = prefs.getString("active", null)?.takeIf { id -> list.any { it.id == id } }
        return WorkspaceState(list, active)
    }

    private fun persist(s: WorkspaceState) {
        val a = JSONArray()
        s.workspaces.forEach { w ->
            a.put(
                JSONObject()
                    .put("id", w.id)
                    .put("name", w.name)
                    .put("uri", w.treeUri)
                    .put("mode", w.mode.name)
                    .put("created", w.createdAt),
            )
        }
        prefs.edit().putString("list", a.toString()).putString("active", s.activeId).apply()
    }
}
