package com.aurora.agent.tools

import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ToolResult
import kotlinx.coroutines.delay

/** Fake tools so the UI can be built and tuned without touching real storage. */
class MockTools : ToolRuntime {

    /** The demo provider scripts its own calls, so nothing is advertised. */
    override val specs: List<ToolSpec> = emptyList()

    override suspend fun undo(undoId: String): String = "The demo doesn't change real files, so there is nothing to undo."

    override fun runningSummary(call: ModelEvent.ToolCall): String = when (call.name) {
        "list_dir" -> "Listing ${argOf(call.args, "path") ?: "."}"
        "read_file" -> "Reading ${argOf(call.args, "path") ?: "file"}"
        "search_files" -> "Searching for \"${argOf(call.args, "query") ?: ""}\""
        "edit_file" -> "Editing ${argOf(call.args, "path") ?: "file"}"
        else -> "Running ${call.name}"
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> {
        if (call.name != "edit_file") return emptyList()
        val old = argOf(call.args, "old_string") ?: return emptyList()
        val new = argOf(call.args, "new_string") ?: return emptyList()
        return listOf(
            DiffLine(DiffLine.Kind.CONTEXT, "    // TODO: handle empty list"),
            DiffLine(DiffLine.Kind.REMOVE, "    $old"),
            DiffLine(DiffLine.Kind.ADD, "    $new"),
        )
    }

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult = when (call.name) {
        "list_dir" -> {
            delay(450)
            ToolResult(
                output = "AGENTS.md\nREADME.md\nbuild.gradle.kts\nnotes/\nsrc/\n.trash/",
                summary = "Listed 6 entries in ${argOf(call.args, "path") ?: "."}",
            )
        }
        "read_file" -> {
            delay(800)
            ToolResult(
                output = """
                    fun main() {
                        val items = loadItems()
                        // TODO: handle empty list
                        println(items.first().name)
                    }
                """.trimIndent(),
                summary = "Read ${argOf(call.args, "path") ?: "file"} (5 lines)",
            )
        }
        "search_files" -> {
            delay(1200)
            ToolResult(
                output = "src/main.kt:3:    // TODO: handle empty list\nnotes/ideas.md:12:- TODO: add dark mode",
                summary = "2 matches for \"${argOf(call.args, "query") ?: ""}\"",
            )
        }
        "edit_file" -> {
            delay(700)
            ToolResult(
                output = "Applied 1 edit to ${argOf(call.args, "path") ?: "file"}. Previous version saved for undo.",
                summary = "Edited ${argOf(call.args, "path") ?: "file"} +1 −1",
                diff = preview(call),
            )
        }
        else -> ToolResult(output = "Unknown tool: ${call.name}", isError = true, summary = "Unknown tool")
    }
}
