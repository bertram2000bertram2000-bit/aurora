package com.aurora.agent

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aurora.agent.model.AttachCheck
import com.aurora.agent.model.Attachment
import com.aurora.agent.model.Block
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ChatUiState
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.PermissionMode
import com.aurora.agent.model.QueuedSteer
import com.aurora.agent.model.Role
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.ToolStatus
import com.aurora.agent.model.checkAttachment
import com.aurora.agent.model.newId
import com.aurora.agent.provider.MockProvider
import com.aurora.agent.provider.Provider
import com.aurora.agent.tools.Gate
import com.aurora.agent.tools.MockTools
import com.aurora.agent.tools.ToolCatalog
import com.aurora.agent.tools.ToolRuntime
import com.aurora.agent.tools.gateFor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Owns the conversation and runs the agent loop:
 * model request -> tool calls (through the permission gate) -> deliver steers -> next request.
 */
class ChatViewModel : ViewModel() {

    private val provider: Provider = MockProvider()
    private val tools: ToolRuntime = MockTools()

    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private var agentJob: Job? = null
    private var streamJob: Job? = null
    private var generation = 0
    private var toolsStarted = false
    private var batchCounter = 0
    private val approvals = mutableMapOf<String, CompletableDeferred<Boolean>>()

    // ---------------------------------------------------------------- public actions

    /** Sends a message. While a run is active it becomes a queued steer instead. */
    fun send(text: String) {
        val t = text.trim()
        val s = _state.value
        val atts = s.draftAttachments
        if (t.isEmpty() && atts.isEmpty()) return
        // The only limits on attachments are what the selected model can read.
        if (atts.any { checkAttachment(it, s.model) is AttachCheck.Blocked }) return
        if (s.running) {
            enqueueSteer(t, atts)
            return
        }
        mutate {
            it.copy(
                messages = it.messages + ChatMessage(newId(), Role.USER, text = t, attachments = atts),
                draftAttachments = emptyList(),
            )
        }
        startAgent()
    }

    fun addAttachments(items: List<Attachment>) {
        if (items.isEmpty()) return
        mutate { it.copy(draftAttachments = it.draftAttachments + items) }
    }

    fun removeAttachment(id: String) =
        mutate { s -> s.copy(draftAttachments = s.draftAttachments.filterNot { it.id == id }) }

    fun selectModel(model: ModelInfo) = mutate { it.copy(model = model) }

    fun stop() {
        mutate { it.copy(queue = emptyList()) }
        agentJob?.cancel()
    }

    fun newChat() {
        generation++
        agentJob?.cancel()
        approvals.clear()
        streamJob = null
        toolsStarted = false
        _state.update {
            ChatUiState(mode = it.mode, workspace = it.workspace, model = it.model, revision = it.revision + 1)
        }
    }

    fun setMode(mode: PermissionMode) = mutate { it.copy(mode = mode) }

    fun decide(toolId: String, approve: Boolean) {
        approvals[toolId]?.complete(approve)
    }

    fun cancelQueued(id: String) = mutate { s -> s.copy(queue = s.queue.filterNot { it.id == id }) }

    /** Removes a queued steer and returns its text so the UI can put it back in the input box. */
    fun takeQueuedForEdit(id: String): String? {
        val item = _state.value.queue.firstOrNull { it.id == id } ?: return null
        cancelQueued(id)
        addAttachments(item.attachments)
        return item.text
    }

    // ---------------------------------------------------------------- steering

    private fun enqueueSteer(text: String, attachments: List<Attachment>) {
        mutate {
            it.copy(
                queue = it.queue + QueuedSteer(newId(), text, attachments),
                draftAttachments = emptyList(),
            )
        }
        // Only thinking or text is streaming (no tool call yet): cut it, keep the partial
        // output and deliver the steer immediately. Otherwise it waits for the tools.
        if (!toolsStarted) streamJob?.cancel()
    }

    /** Moves queued steers into the transcript as one message. Returns true if any were delivered. */
    private fun takeSteers(): Boolean {
        val q = _state.value.queue
        if (q.isEmpty()) return false
        val merged = q.map { it.text }.filter { it.isNotBlank() }.joinToString("\n\n")
        val files = q.flatMap { it.attachments }
        mutate { s ->
            s.copy(
                queue = emptyList(),
                messages = s.messages + ChatMessage(newId(), Role.USER, text = merged, attachments = files, steer = true),
            )
        }
        return true
    }

    // ---------------------------------------------------------------- agent loop

    private fun startAgent() {
        val myGen = ++generation
        mutate { it.copy(running = true) }
        agentJob = viewModelScope.launch {
            try {
                runLoop()
            } finally {
                if (myGen == generation) finishRun()
            }
        }
    }

    private suspend fun runLoop() = coroutineScope {
        var step = 0
        while (step++ < MAX_STEPS) {
            val history = _state.value.messages
            val assistantId = newId()
            val batch = ++batchCounter
            mutate { it.copy(messages = it.messages + ChatMessage(assistantId, Role.ASSISTANT)) }

            val calls = mutableListOf<ModelEvent.ToolCall>()
            toolsStarted = false
            val job = launch {
                provider.stream(history).collect { ev ->
                    when (ev) {
                        is ModelEvent.Thinking -> appendThinking(assistantId, ev.delta)
                        is ModelEvent.Text -> appendText(assistantId, ev.delta)
                        is ModelEvent.ToolCall -> {
                            toolsStarted = true
                            calls += ev
                            addToolBlock(assistantId, ev, batch)
                        }
                    }
                }
            }
            streamJob = job
            job.join()
            streamJob = null

            editBlocks(assistantId) { it.closeThinking() }
            mutate { s -> s.copy(messages = s.messages.filterNot { it.id == assistantId && it.blocks.isEmpty() }) }

            if (calls.isNotEmpty()) runTools(calls)
            if (takeSteers()) continue
            if (calls.isEmpty()) break
        }
    }

    private suspend fun runTools(calls: List<ModelEvent.ToolCall>) = coroutineScope {
        calls.forEach { call -> launch { runTool(call) } }
    }

    private suspend fun runTool(call: ModelEvent.ToolCall) {
        val started = now()
        val mode = _state.value.mode
        when (gateFor(ToolCatalog.kind(call.name), mode)) {
            Gate.BLOCK -> {
                finishTool(
                    call.id, ToolStatus.DENIED,
                    summary = "Blocked by ${mode.label} mode",
                    output = "This action is not allowed in ${mode.label} mode.",
                    diff = emptyList(), startedAt = started,
                )
                return
            }
            Gate.ASK -> {
                val preview = tools.preview(call)
                updateTool(call.id) {
                    it.copy(status = ToolStatus.AWAITING_APPROVAL, summary = "Waiting for your approval", diff = preview)
                }
                val decision = CompletableDeferred<Boolean>()
                approvals[call.id] = decision
                val approved = try {
                    decision.await()
                } finally {
                    approvals.remove(call.id)
                }
                if (!approved) {
                    finishTool(
                        call.id, ToolStatus.DENIED,
                        summary = "Denied by you",
                        output = "You denied this action.",
                        diff = emptyList(), startedAt = started,
                    )
                    return
                }
                updateTool(call.id) { it.copy(status = ToolStatus.RUNNING, summary = tools.runningSummary(call)) }
            }
            Gate.ALLOW -> Unit
        }
        val result = tools.execute(call)
        finishTool(
            call.id,
            if (result.isError) ToolStatus.ERROR else ToolStatus.DONE,
            summary = result.summary, output = result.output, diff = result.diff, startedAt = started,
        )
    }

    private fun finishRun() {
        streamJob = null
        approvals.clear()
        val t = now()
        mutate { s ->
            s.copy(
                running = false,
                messages = s.messages.map { m ->
                    m.copy(
                        blocks = m.blocks.map { b ->
                            when {
                                b is ThinkingBlock && b.streaming ->
                                    b.copy(streaming = false, durationMs = t - b.startedAt)
                                b is ToolBlock &&
                                    (b.status == ToolStatus.RUNNING || b.status == ToolStatus.AWAITING_APPROVAL) ->
                                    b.copy(status = ToolStatus.ERROR, summary = "Cancelled", durationMs = t - b.startedAt)
                                else -> b
                            }
                        },
                    )
                },
            )
        }
        // A steer that slipped in just as the run ended becomes a normal follow-up turn.
        val leftover = _state.value.queue
        if (leftover.isNotEmpty()) {
            val merged = leftover.map { it.text }.filter { it.isNotBlank() }.joinToString("\n\n")
            val files = leftover.flatMap { it.attachments }
            mutate { s ->
                s.copy(
                    queue = emptyList(),
                    messages = s.messages + ChatMessage(newId(), Role.USER, text = merged, attachments = files),
                )
            }
            startAgent()
        }
    }

    // ---------------------------------------------------------------- state helpers

    private inline fun mutate(f: (ChatUiState) -> ChatUiState) {
        _state.update { s -> f(s).copy(revision = s.revision + 1) }
    }

    private fun editBlocks(messageId: String, f: (List<Block>) -> List<Block>) = mutate { s ->
        s.copy(messages = s.messages.map { m -> if (m.id == messageId) m.copy(blocks = f(m.blocks)) else m })
    }

    private fun appendThinking(messageId: String, delta: String) = editBlocks(messageId) { blocks ->
        val last = blocks.lastOrNull()
        if (last is ThinkingBlock && last.streaming) {
            blocks.dropLast(1) + last.copy(text = last.text + delta)
        } else {
            blocks + ThinkingBlock(id = newId(), text = delta, startedAt = now())
        }
    }

    private fun appendText(messageId: String, delta: String) = editBlocks(messageId) { blocks ->
        val closed = blocks.closeThinking()
        val last = closed.lastOrNull()
        if (last is TextBlock) {
            closed.dropLast(1) + last.copy(text = last.text + delta)
        } else {
            closed + TextBlock(id = newId(), text = delta)
        }
    }

    private fun addToolBlock(messageId: String, call: ModelEvent.ToolCall, batch: Int) =
        editBlocks(messageId) { blocks ->
            blocks.closeThinking() + ToolBlock(
                id = call.id,
                name = call.name,
                args = call.args,
                batch = batch,
                summary = tools.runningSummary(call),
                startedAt = now(),
            )
        }

    private fun updateTool(toolId: String, f: (ToolBlock) -> ToolBlock) = mutate { s ->
        s.copy(
            messages = s.messages.map { m ->
                if (m.blocks.any { it.id == toolId }) {
                    m.copy(blocks = m.blocks.map { b -> if (b is ToolBlock && b.id == toolId) f(b) else b })
                } else {
                    m
                }
            },
        )
    }

    private fun finishTool(
        id: String,
        status: ToolStatus,
        summary: String,
        output: String,
        diff: List<DiffLine>,
        startedAt: Long,
    ) = updateTool(id) {
        it.copy(
            status = status,
            summary = summary,
            output = output,
            diff = if (diff.isNotEmpty()) diff else it.diff,
            durationMs = now() - startedAt,
        )
    }

    private fun List<Block>.closeThinking(): List<Block> {
        val t = now()
        return map { b ->
            if (b is ThinkingBlock && b.streaming) b.copy(streaming = false, durationMs = t - b.startedAt) else b
        }
    }

    private fun now() = System.currentTimeMillis()

    private companion object {
        const val MAX_STEPS = 12
    }
}
