package com.aurora.agent.provider

import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.Role
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.ToolStatus
import com.aurora.agent.model.newId
import com.aurora.agent.tools.ToolSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow

/**
 * Scripted provider. It reads the transcript to decide what a model would do next,
 * so thinking, parallel tool calls, approvals and steering can all be exercised offline.
 *
 *  1. First request: thinking, then three parallel read-only calls.
 *  2. After those finish: thinking, then one edit_file call (needs approval in Ask mode).
 *  3. After the edit resolves: a final markdown answer.
 *  A steer message short-circuits to a short acknowledgement.
 *  Anything that doesn't look like a task gets an explanation of what the demo is.
 */
class MockProvider : Provider {
    override val name = "Demo"

    override fun stream(history: List<ChatMessage>, systemPrompt: String, tools: List<ToolSpec>, sessionId: String): Flow<ModelEvent> = flow {
        val lastUserIdx = history.indexOfLast { it.role == Role.USER }
        val lastUser = history[lastUserIdx]
        val tools = history.drop(lastUserIdx + 1)
            .flatMap { it.blocks }
            .filterIsInstance<ToolBlock>()

        when {
            lastUser.steer -> acknowledge(lastUser.text)
            tools.isEmpty() && lastUser.attachments.isEmpty() && !TASK_WORDS.containsMatchIn(lastUser.text) ->
                introduce()
            tools.isEmpty() -> plan(lastUser)
            tools.size < 4 -> proposeEdit()
            else -> finish(tools.last())
        }
    }

    /** Anything that isn't a workspace task gets an honest answer instead of the scripted run. */
    private suspend fun FlowCollector<ModelEvent>.introduce() {
        think("This isn't a workspace task, so there's nothing to demo. I should explain what I am.")
        say(
            "I'm the **offline demo**: a scripted stand-in with no real model behind it. " +
                "I can't actually answer questions.\n\n" +
                "To talk to a real model:\n\n" +
                "1. Tap the **gear** at the top right\n" +
                "2. Add an API key (OpenRouter, Anthropic, OpenAI, Gemini or OpenCode)\n" +
                "3. Pick a model from the model chip above the input\n\n" +
                "To see what the demo shows off (thinking, tool cards, approvals, steering), " +
                "ask me to **find and fix a bug**.",
        )
    }

    private suspend fun FlowCollector<ModelEvent>.plan(user: ChatMessage) {
        val ask = user.text.replace("\n", " ").take(70)
        val files = if (user.attachments.isEmpty()) "" else
            "\n\nThere ${if (user.attachments.size == 1) "is 1 attached file" else "are ${user.attachments.size} attached files"}: " +
                user.attachments.joinToString(", ") { it.name } + "."
        think(
            "The request is: \"$ask\".$files\n\n" +
                "I don't know this workspace yet, so I should look before changing anything. " +
                "Listing the root, reading the main source file and searching for TODO markers " +
                "don't depend on each other, so I'll run all three at once.",
        )
        say("Let me take a look around the workspace first.\n\n")
        emit(ModelEvent.ToolCall("call_" + newId(), "list_dir", "{\n  \"path\": \".\"\n}"))
        emit(ModelEvent.ToolCall("call_" + newId(), "read_file", "{\n  \"path\": \"src/main.kt\"\n}"))
        emit(ModelEvent.ToolCall("call_" + newId(), "search_files", "{\n  \"query\": \"TODO\",\n  \"path\": \".\"\n}"))
    }

    private suspend fun FlowCollector<ModelEvent>.proposeEdit() {
        think(
            "main.kt calls items.first() on a list that can be empty, and the TODO right above " +
                "it says as much. That would crash at runtime.\n\n" +
                "The smallest fix is to use firstOrNull and print a fallback. I'll make that one edit " +
                "and leave the rest of the file alone.",
        )
        say("Found a crash waiting to happen in `src/main.kt`. Applying a small fix.\n")
        emit(
            ModelEvent.ToolCall(
                "call_" + newId(),
                "edit_file",
                "{\n  \"path\": \"src/main.kt\",\n" +
                    "  \"old_string\": \"println(items.first().name)\",\n" +
                    "  \"new_string\": \"println(items.firstOrNull()?.name ?: \\\"No items\\\")\"\n}",
            ),
        )
    }

    private suspend fun FlowCollector<ModelEvent>.finish(edit: ToolBlock) {
        think("The edit has resolved. I'll summarise what happened and what I'd do next.")
        val text = when (edit.status) {
            ToolStatus.DONE ->
                "Done. Here's what I found and changed:\n\n" +
                    "- **Crash fixed** in `src/main.kt`: `items.first()` now falls back safely when the list is empty\n" +
                    "- **One more TODO** remains in `notes/ideas.md` (dark mode)\n" +
                    "- Nothing outside the workspace was touched\n\n" +
                    "The new line looks like this:\n\n" +
                    "```kotlin\nprintln(items.firstOrNull()?.name ?: \"No items\")\n```\n\n" +
                    "Want me to tackle the dark mode note next?"
            ToolStatus.DENIED ->
                "Understood, I left `src/main.kt` unchanged.\n\n" +
                    "The crash risk is still there: `items.first()` throws on an empty list. " +
                    "Tell me if you'd like a different fix, or switch the permission mode if the block was unintended."
            else ->
                "The edit didn't go through, so `src/main.kt` is unchanged. Check the tool card for details."
        }
        say(text)
    }

    private suspend fun FlowCollector<ModelEvent>.acknowledge(steer: String) {
        think("A new instruction arrived while I was working: \"${steer.take(80)}\". I should adjust to it right away.")
        say(
            "Got it, steering to: **${steer.take(120)}**\n\n" +
                "In the real app I'd continue the task with that instruction in mind. " +
                "This mock just confirms it arrived at the right moment.",
        )
    }

    private suspend fun FlowCollector<ModelEvent>.think(text: String) {
        stream(text, 14) { emit(ModelEvent.Thinking(it)) }
    }

    private suspend fun FlowCollector<ModelEvent>.say(text: String) {
        stream(text, 22) { emit(ModelEvent.Text(it)) }
    }

    private companion object {
        val TASK_WORDS = Regex(
            "(fix|bug|find|workspace|file|todo|summar|explain|build|edit|refactor|search|crash|code)",
            RegexOption.IGNORE_CASE,
        )
    }

    /** Emits the text a couple of words at a time, like a real token stream. */
    private suspend fun stream(text: String, pauseMs: Long, emit: suspend (String) -> Unit) {
        val tokens = Regex("\\S+\\s*|\\s+").findAll(text).map { it.value }.toList()
        var i = 0
        while (i < tokens.size) {
            val n = if (tokens.size - i > 1) 2 else 1
            emit(tokens.subList(i, i + n).joinToString(""))
            i += n
            delay(pauseMs)
        }
    }
}
