package com.aurora.agent.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A background command running detached in Termux for one tool call of one chat. */
data class DurableJobRef(val chatId: String, val callId: String)

/**
 * Which detached Termux jobs Aurora is still waiting for. After Aurora was closed or killed, this is
 * how it finds the chats whose jobs it should watch again. Blocking file IO; call off the main thread.
 */
class DurableJobStore(context: Context) {
    private val file = File(context.applicationContext.filesDir, "durable-jobs.json")

    @Synchronized
    fun all(): List<DurableJobRef> {
        if (!file.exists()) return emptyList()
        val arr = runCatching { JSONArray(file.readText()) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val chat = o.optString("chat")
            val call = o.optString("call")
            if (chat.isBlank() || call.isBlank()) null else DurableJobRef(chat, call)
        }
    }

    @Synchronized
    fun add(chatId: String, callId: String) {
        val now = all()
        if (now.any { it.chatId == chatId && it.callId == callId }) return
        write(now + DurableJobRef(chatId, callId))
    }

    @Synchronized
    fun remove(chatId: String, callId: String) {
        val now = all()
        val next = now.filterNot { it.chatId == chatId && it.callId == callId }
        if (next.size != now.size) write(next)
    }

    @Synchronized
    fun removeChat(chatId: String) {
        val now = all()
        val next = now.filterNot { it.chatId == chatId }
        if (next.size != now.size) write(next)
    }

    private fun write(list: List<DurableJobRef>) {
        if (list.isEmpty()) {
            file.delete()
            return
        }
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("chat", it.chatId).put("call", it.callId)) }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString())
            tmp.delete()
        }
    }
}
