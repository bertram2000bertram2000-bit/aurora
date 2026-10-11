package com.aurora.agent.tools

import com.aurora.agent.data.Settings
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ToolResult
import org.json.JSONArray
import org.json.JSONObject

/** ask_user: multiple-choice questions to the user, answered on a card in the chat. */
class AskTools(
    private val asker: UserAsker,
    private val chatId: String,
    private val settings: () -> Settings,
) : ToolRuntime {

    override val specs: List<ToolSpec> = listOf(spec())

    override fun runningSummary(call: ModelEvent.ToolCall): String = "Waiting for your answer"

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> = emptyList()

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult {
        val a = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrNull()
            ?: return ToolResult(output = "Error: the arguments aren't valid JSON.", isError = true, summary = "Bad arguments")
        val q = a.optJSONArray("questions")
        if (q == null || q.length() == 0) {
            return ToolResult(output = "Error: questions is empty. Ask 1-4 questions, each with 2-5 options.", isError = true, summary = "No questions")
        }
        for (i in 0 until q.length()) {
            val o = q.optJSONObject(i)
                ?: return ToolResult(output = "Error: question ${i + 1} isn't an object with question and options.", isError = true, summary = "Bad question")
            if (o.optString("question").isBlank()) return ToolResult(output = "Error: question ${i + 1} has no text.", isError = true, summary = "Bad question")
            if ((o.optJSONArray("options")?.length() ?: 0) < 2) {
                return ToolResult(output = "Error: question ${i + 1} needs at least 2 options.", isError = true, summary = "Bad question")
            }
        }
        val limit = timeoutFor("ask_user", call.args, settings(), false)
        return when (val r = asker.askUser(chatId, call.id, limit)) {
            is AskOutcome.Answered -> ToolResult(output = r.text, summary = "Answered")
            AskOutcome.Skipped -> ToolResult(
                output = "The user dismissed the questions without answering. Continue with your best judgment and state the assumptions you make.",
                summary = "Skipped by you",
            )
            AskOutcome.TimedOut -> ToolResult(
                output = "The user didn't answer within ${limit}s. Continue with your best judgment, state the assumptions you make, " +
                    "and mention the open questions in your final reply.",
                summary = "No answer within ${limit}s",
            )
        }
    }

    override suspend fun undo(undoId: String): String = "Nothing to undo."

    private fun spec(): ToolSpec {
        val option = JSONObject().put("type", "object").put(
            "properties",
            JSONObject()
                .put("label", prop("string", "Short answer text shown on the button (1-6 words)."))
                .put("description", prop("string", "Optional one-line explanation of this choice.")),
        ).put("required", JSONArray().put("label"))
        val question = JSONObject().put("type", "object").put(
            "properties",
            JSONObject()
                .put("question", prop("string", "The full question, ending with a question mark."))
                .put("header", prop("string", "Very short topic label (max 12 characters), e.g. \"Database\"."))
                .put(
                    "options",
                    JSONObject().put("type", "array").put("minItems", 2).put("maxItems", 5).put("items", option)
                        .put("description", "2-5 distinct choices, the recommended one first. Don't add an 'Other' option: the user can always type their own answer."),
                )
                .put("multi_select", prop("boolean", "Allow picking several options. Default false.")),
        ).put("required", JSONArray().put("question").put("options"))
        return ToolSpec(
            "ask_user",
            "Ask the user 1-4 multiple-choice questions when you need a decision only they can make (a preference, " +
                "an ambiguous requirement, a risky choice). Each question shows as buttons; the user can also type " +
                "their own answer instead. Don't ask about things you can find out yourself, and don't ask for " +
                "permission to use tools (the app handles that). Set run_in_background to keep working on parts that " +
                "don't depend on the answer: you get a job id and a note when the user answers. If the user doesn't answer " +
                "within timeout_seconds (default 600), you're told so; then continue with your best judgment and say what you assumed.",
            schema(
                "questions" to JSONObject().put("type", "array").put("minItems", 1).put("maxItems", 4).put("items", question)
                    .put("description", "The questions, in the order to show them."),
                "run_in_background" to prop("boolean", "Return immediately with a job id and keep working; the answer arrives as a note."),
                "timeout_seconds" to prop("integer", "How long to wait for an answer. Default 600 (10 minutes)."),
                required = listOf("questions"),
            ),
        )
    }
}

/** Several tool sets offered together; each call goes to the set that defines the tool. */
class CompositeTools(private val parts: List<ToolRuntime>) : ToolRuntime {
    override val specs: List<ToolSpec> = parts.flatMap { it.specs }

    private fun owner(name: String): ToolRuntime? = parts.firstOrNull { p -> p.specs.any { it.name == name } }

    override fun runningSummary(call: ModelEvent.ToolCall): String =
        owner(call.name)?.runningSummary(call) ?: "Running ${call.name}"

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> = owner(call.name)?.preview(call).orEmpty()

    override suspend fun precheck(call: ModelEvent.ToolCall): String? = owner(call.name)?.precheck(call)

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult =
        owner(call.name)?.execute(call)
            ?: ToolResult(output = "Error: unknown tool \"${call.name}\".", isError = true, summary = "Unknown tool")

    /** Undo ids come from workspace tools, or from device tools (marked with their prefix). */
    override suspend fun undo(undoId: String): String {
        val owner = when {
            com.aurora.agent.safety.CheckpointScripts.validId(undoId) -> parts.firstOrNull { it is SafetyTools }
            undoId.startsWith(DeviceTools.UNDO_PREFIX) -> parts.firstOrNull { it is DeviceTools }
            undoId.startsWith(SystemTools.UNDO_PREFIX) -> parts.firstOrNull { it is SystemTools }
            else -> null
        }
        return (owner ?: parts.first()).undo(undoId)
    }

    override fun gate(call: ModelEvent.ToolCall, mode: com.aurora.agent.model.PermissionMode): GateDecision? =
        owner(call.name)?.gate(call, mode)

    override suspend fun resumeJob(callId: String): ToolResult? = parts.firstNotNullOfOrNull { it.resumeJob(callId) }
}
