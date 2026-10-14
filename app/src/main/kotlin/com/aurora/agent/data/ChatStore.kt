package com.aurora.agent.data

import android.content.Context
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ChatSummary
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.ReasoningLevel
import com.aurora.agent.model.Role
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Saved conversations, one JSON file each in app-private storage, plus a small index for the list.
 * All methods do file IO; call them off the main thread.
 */
data class LoadedChat(
    val messages: List<ChatMessage>,
    val workspaceId: String?,
    val parentId: String?,
    val projectId: String? = null,
    /** The chat's own permission mode, when it chose one over its workspace's. */
    val permissionMode: PermissionMode? = null,
    /** The chat's own reasoning level, when it chose one over the app-wide default. */
    val reasoningOverride: ReasoningLevel? = null,
)

class ChatStore(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "chats").apply { mkdirs() }
    private val indexFile = File(dir, "index.json")

    private val _index = MutableStateFlow<List<ChatSummary>>(emptyList())
    val index: StateFlow<List<ChatSummary>> = _index.asStateFlow()

    @Volatile private var indexLoaded = false

    @Synchronized
    fun loadIndex() {
        if (indexLoaded) return
        val list = runCatching { readIndex() }.getOrNull() ?: rebuildIndex()
        _index.value = list.sortedByDescending { it.updatedAt }
        indexLoaded = true
    }

    @Synchronized
    fun save(
        id: String,
        workspaceId: String?,
        messages: List<ChatMessage>,
        titlePrefix: String = "",
        parentId: String? = null,
        projectId: String? = null,
        permissionMode: PermissionMode? = null,
        reasoningOverride: ReasoningLevel? = null,
        memo: MutableMap<ChatMessage, String>? = null,
    ) {
        if (messages.none { it.role == Role.USER }) return
        loadIndex()
        val title = titlePrefix + titleOf(messages)
        val now = System.currentTimeMillis()
        // Written by hand around the messages so each message's JSON can come from [memo]: messages never change in place,
        // so a long chat only serializes what is new since the last save instead of every message on every step.
        val sb = StringBuilder(64 * 1024)
        sb.append("{\"id\":").append(JSONObject.quote(id))
            .append(",\"title\":").append(JSONObject.quote(title))
            .append(",\"updated\":").append(now)
        workspaceId?.let { sb.append(",\"workspace\":").append(JSONObject.quote(it)) }
        parentId?.let { sb.append(",\"parent\":").append(JSONObject.quote(it)) }
        projectId?.let { sb.append(",\"project\":").append(JSONObject.quote(it)) }
        permissionMode?.let { sb.append(",\"mode\":").append(JSONObject.quote(it.name)) }
        reasoningOverride?.let { sb.append(",\"reasoning\":").append(JSONObject.quote(it.id)) }
        sb.append(",\"messages\":[")
        messages.forEachIndexed { i, m ->
            if (i > 0) sb.append(',')
            sb.append(if (memo != null) memo.getOrPut(m) { ChatCodec.messageText(m) } else ChatCodec.messageText(m))
        }
        sb.append("]}")
        if (memo != null && memo.size > messages.size + 32) {
            val live = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ChatMessage, Boolean>()).apply { addAll(messages) }
            memo.keys.retainAll(live)
        }
        writeAtomically(File(dir, "$id.json"), sb.toString())
        val summary = ChatSummary(id, title, workspaceId, now, messages.size, projectId, parentId)
        _index.update { list -> (listOf(summary) + list.filterNot { it.id == id }).sortedByDescending { it.updatedAt } }
        writeIndex()
    }

    /** Returns the chat, or null if it is gone or unreadable. */
    fun load(id: String): LoadedChat? = runCatching {
        val o = JSONObject(File(dir, "$id.json").readText())
        LoadedChat(
            messages = ChatCodec.messagesFromJson(o.getJSONArray("messages")),
            workspaceId = if (o.has("workspace")) o.getString("workspace") else null,
            parentId = if (o.has("parent")) o.getString("parent") else null,
            projectId = if (o.has("project")) o.getString("project") else null,
            permissionMode = if (o.has("mode")) runCatching { PermissionMode.valueOf(o.getString("mode")) }.getOrNull() else null,
            reasoningOverride = if (o.has("reasoning")) ReasoningLevel.parse(o.getString("reasoning")) else null,
        )
    }.getOrNull()

    @Synchronized
    fun delete(id: String) {
        File(dir, "$id.json").delete()
        // Artifacts the chat made live next to the chats folder.
        File(dir.parentFile, "artifacts/$id").deleteRecursively()
        _index.update { list -> list.filterNot { it.id == id } }
        writeIndex()
    }

    private fun titleOf(messages: List<ChatMessage>): String {
        val first = messages.firstOrNull { it.role == Role.USER }
        val text = first?.text?.trim().orEmpty()
        return when {
            text.isNotEmpty() -> text.lineSequence().first().take(80)
            first != null && first.attachments.isNotEmpty() -> first.attachments.first().name
            else -> "New chat"
        }
    }

    private fun readIndex(): List<ChatSummary> {
        val a = JSONArray(indexFile.readText())
        return List(a.length()) { i ->
            val o = a.getJSONObject(i)
            ChatSummary(
                id = o.getString("id"),
                title = o.optString("title", "Chat"),
                workspaceId = if (o.has("workspace")) o.getString("workspace") else null,
                updatedAt = o.optLong("updated", 0L),
                messageCount = o.optInt("count", 0),
                projectId = if (o.has("project")) o.getString("project") else null,
                parentId = if (o.has("parent")) o.getString("parent") else null,
            )
        }
    }

    /** Recovers the index from the chat files if it's missing or corrupt. */
    private fun rebuildIndex(): List<ChatSummary> {
        val files = dir.listFiles()?.filter { f -> f.name.endsWith(".json") && f.name != indexFile.name }.orEmpty()
        return files.mapNotNull { f ->
            runCatching {
                val o = JSONObject(f.readText())
                ChatSummary(
                    id = o.getString("id"),
                    title = o.optString("title", "Chat"),
                    workspaceId = if (o.has("workspace")) o.getString("workspace") else null,
                    updatedAt = o.optLong("updated", f.lastModified()),
                    messageCount = o.optJSONArray("messages")?.length() ?: 0,
                    projectId = if (o.has("project")) o.getString("project") else null,
                    parentId = if (o.has("parent")) o.getString("parent") else null,
                )
            }.getOrNull()
        }
    }

    private fun writeIndex() {
        val a = JSONArray()
        _index.value.forEach { s ->
            val o = JSONObject().put("id", s.id).put("title", s.title).put("updated", s.updatedAt).put("count", s.messageCount)
            s.workspaceId?.let { o.put("workspace", it) }
            s.projectId?.let { o.put("project", it) }
            s.parentId?.let { o.put("parent", it) }
            a.put(o)
        }
        writeAtomically(indexFile, a.toString())
    }

    private fun writeAtomically(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.writeText(text)
            tmp.delete()
        }
    }
}
