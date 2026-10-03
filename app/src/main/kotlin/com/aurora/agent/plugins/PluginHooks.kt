package com.aurora.agent.plugins

import android.content.Context
import com.aurora.agent.provider.DebugLog
import com.aurora.agent.safety.ScriptRunner
import com.aurora.agent.safety.TermuxScriptRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Observing hooks: when an event fires and a plugin declares `{"event": ..., "tool": ...}`, the
 * plugin's tool runs in the background with the event as its arguments. Three rules keep this safe
 * and quiet:
 *
 *  - Only plugins that are enabled right now take part. [PluginRegistry.enabled] is the single
 *    source of truth, so the boot window and safe mode silence hooks exactly like tools.
 *  - Only already-approved code runs: the plugin's first run must have been approved by the user
 *    once (or it is marked always-allow). An AI-authored plugin can never act on messages before
 *    the user has seen its code.
 *  - A hook never blocks anything: firing launches work and returns, output is discarded (what
 *    matters lands in the Debug log and the plugin's audit log), and runs of one plugin are serial
 *    so two fires can never race inside the same plugin.
 */
class PluginHooks(
    private val app: Context,
    private val registry: PluginRegistry,
    private val store: PluginStore,
    private val scope: CoroutineScope,
    private val workspacePath: (String?) -> String?,
    private val runner: ScriptRunner = TermuxScriptRunner,
) {

    companion object {
        const val ON_MESSAGE_SENT = "onMessageSent"
        const val ON_ANSWER_RENDERED = "onAnswerRendered"
        const val ON_TOOL_RESULT = "onToolResult"
        const val ON_CHAT_CREATED = "onChatCreated"

        /** The most a hook's arguments may carry; a longer payload is truncated, never refused. */
        const val PAYLOAD_MAX = 8 * 1024
    }

    private val locks = ConcurrentHashMap<String, Mutex>()

    /**
     * Fires [event] for every matching hook of every enabled, approved plugin. Returns the jobs the
     * callers may join (the app never does; the tests do). [chatId] selects the workspace a hook
     * tool's `AURORA_WORKSPACE` points at.
     */
    fun fire(event: String, chatId: String?, payload: JSONObject): List<Job> {
        val active = registry.enabled()
        if (active.isEmpty()) return emptyList()
        val args = bound(payload).toString()
        val jobs = ArrayList<Job>()
        for (p in active) {
            val id = p.manifest.id
            if (!store.isApproved(id) && !store.alwaysAllow(id)) continue
            for (hook in p.manifest.contributes.hooks) {
                if (hook.event != event) continue
                val tool = p.manifest.contributes.tools.find { it.name == hook.tool } ?: continue
                val target = PluginCall.Target(p, tool)
                jobs += scope.launch {
                    locks.computeIfAbsent(id) { Mutex() }.withLock {
                        runOne(event, id, target, args, chatId)
                    }
                }
            }
        }
        return jobs
    }

    private suspend fun runOne(event: String, id: String, target: PluginCall.Target, args: String, chatId: String?) {
        val calls = PluginCall(app, registry, store, { workspacePath(chatId) }, runner)
        val outcome = runCatching { calls.run(target, args) }
        val result = outcome.getOrNull()
        val ok = result != null && !result.isError
        val detail = when {
            outcome.isFailure -> outcome.exceptionOrNull()?.message ?: "failed"
            result == null -> "failed"
            result.isError -> result.output.take(300)
            else -> "ok"
        }
        if (ok) {
            DebugLog.info("hook", "$event → $id.${target.tool.name}", listOf("chat" to (chatId ?: "?")))
        } else {
            DebugLog.warn(
                "hook", "$event → $id.${target.tool.name} failed",
                listOf("chat" to (chatId ?: "?")), detail,
            )
        }
        store.auditHook(id, event, if (ok) "ok" else "failed: $detail")
    }

    /** Truncates long strings; a payload that is still too large is cut down further, never dropped. */
    private fun bound(o: JSONObject): JSONObject {
        var out = copyWith(o, 2_000)
        if (out.toString().toByteArray(Charsets.UTF_8).size > PAYLOAD_MAX) out = copyWith(o, 256)
        return out
    }

    private fun copyWith(o: JSONObject, textMax: Int): JSONObject {
        val out = JSONObject()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = o.opt(k)
            out.put(k, if (v is String && v.length > textMax) v.take(textMax) + "…" else v)
        }
        return out
    }
}
