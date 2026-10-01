package com.aurora.agent.data

import android.content.Context
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.newId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/**
 * A project bundles how its chats work: the folder they're sandboxed to, the system prompt,
 * extra instructions, the default model, and how subagents behave. Anything left unset falls
 * back to the app-wide setting.
 */
data class Project(
    val id: String,
    val name: String,
    /** Folder the project's chats work in; null for plain chats. */
    val workspaceId: String? = null,
    /** A saved prompt to use; null means the app's active prompt. Ignored when [customPrompt] is set. */
    val promptId: String? = null,
    /** A system prompt written just for this project. */
    val customPrompt: String = "",
    /** Rules added after the system prompt in every chat of the project. */
    val instructions: String = "",
    /** Model new chats start with; null means the app's current selection. */
    val model: ModelInfo? = null,
    /** null = follow Settings. */
    val subagentsEnabled: Boolean? = null,
    val subagentModel: ModelInfo? = null,
    /** Extra rules for this project's subagents, added to their prompt. */
    val subagentInstructions: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    /** The system prompt text this project's chats start from. */
    fun basePrompt(s: Settings): String = when {
        customPrompt.isNotBlank() -> customPrompt
        promptId != null -> s.prompts.firstOrNull { it.id == promptId }?.text ?: s.activePrompt.text
        else -> s.activePrompt.text
    }

    fun promptLabel(s: Settings): String = when {
        customPrompt.isNotBlank() -> "Project prompt"
        promptId != null -> s.prompts.firstOrNull { it.id == promptId }?.name ?: s.activePrompt.name
        else -> s.activePrompt.name
    }
}

class ProjectStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("aurora_projects", Context.MODE_PRIVATE)
    private val _projects = MutableStateFlow(load())
    val projects: StateFlow<List<Project>> = _projects.asStateFlow()

    fun get(id: String?): Project? = id?.let { pid -> _projects.value.firstOrNull { it.id == pid } }

    fun newId(): String = "p" + com.aurora.agent.model.newId()

    fun upsert(p: Project) {
        _projects.update { list -> if (list.any { it.id == p.id }) list.map { if (it.id == p.id) p else it } else list + p }
        save()
    }

    fun delete(id: String) {
        _projects.update { list -> list.filterNot { it.id == id } }
        save()
    }

    /** A removed folder can't stay attached to a project. */
    fun detachWorkspace(workspaceId: String) {
        _projects.update { list -> list.map { if (it.workspaceId == workspaceId) it.copy(workspaceId = null) else it } }
        save()
    }

    private fun save() {
        val a = JSONArray()
        _projects.value.forEach { a.put(toJson(it)) }
        prefs.edit().putString("list", a.toString()).apply()
    }

    private fun load(): List<Project> = runCatching {
        val raw = prefs.getString("list", null) ?: return emptyList()
        val a = JSONArray(raw)
        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { fromJson(it) } }
    }.getOrDefault(emptyList())

    companion object {
        internal fun toJson(p: Project): JSONObject {
            val o = JSONObject().put("id", p.id).put("name", p.name).put("custom", p.customPrompt)
                .put("instr", p.instructions).put("subInstr", p.subagentInstructions).put("created", p.createdAt)
            p.workspaceId?.let { o.put("ws", it) }
            p.promptId?.let { o.put("prompt", it) }
            p.model?.let { o.put("model", it.toJson()) }
            p.subagentsEnabled?.let { o.put("subOn", it) }
            p.subagentModel?.let { o.put("subModel", it.toJson()) }
            return o
        }

        internal fun fromJson(o: JSONObject): Project? = runCatching {
            Project(
                id = o.getString("id"),
                name = o.optString("name", "Project"),
                workspaceId = if (o.has("ws")) o.getString("ws") else null,
                promptId = if (o.has("prompt")) o.getString("prompt") else null,
                customPrompt = o.optString("custom", ""),
                instructions = o.optString("instr", ""),
                model = o.optJSONObject("model")?.let { modelFromJson(it) },
                subagentsEnabled = if (o.has("subOn")) o.getBoolean("subOn") else null,
                subagentModel = o.optJSONObject("subModel")?.let { modelFromJson(it) },
                subagentInstructions = o.optString("subInstr", ""),
                createdAt = o.optLong("created", 0L),
            )
        }.getOrNull()
    }
}
