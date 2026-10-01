package com.aurora.agent.tools

import com.aurora.agent.data.ArtifactConsole
import com.aurora.agent.data.ArtifactStore
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The artifact tool: the agent makes something visual or interactive (a web game, an app, an
 * animation, a chart, a drawing, a styled document) and it renders live in the chat, with a View
 * tab to use it and a Code tab to read it. Every change is a new version; old ones stay viewable.
 */
class ArtifactTools(private val store: ArtifactStore, private val chatId: String) : ToolRuntime {

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "artifact",
            "Create or change an artifact: something the user sees and uses right in the chat, rendered live. Use it " +
                "whenever the result is better seen than read: web games, small apps and tools, interactive demos, " +
                "animations, generative art, data visualizations, diagrams, landing pages, styled documents. Be bold " +
                "and creative: aim for something polished and delightful, not a bare prototype.\n\n" +
                "Types: \"html\" (a complete page with inline <style> and <script>; libraries may be loaded from " +
                "https://cdnjs.cloudflare.com or https://cdn.jsdelivr.net), \"svg\" (one <svg> element), \"markdown\".\n\n" +
                "The page runs in a phone WebView (about 400×800 px portrait, also full screen and landscape): include " +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">, size to the viewport, use touch " +
                "events (no hover, no keyboard-only controls; add on-screen buttons or swipe/tap controls for games), and " +
                "avoid alert/confirm/prompt. It must load fast on mobile data: prefer system fonts (font-family: system-ui) and plain JS; " +
                "only pull a web font or library when it adds a lot. Games: requestAnimationFrame loop, a start/restart button, score, pause when " +
                "the page is hidden, and scale with devicePixelRatio for crisp canvases. localStorage works for high scores.\n\n" +
                "Commands: create (title, type, content) → returns an id; rewrite (id, content) replaces it entirely; " +
                "edit (id, old_string, new_string) changes one exact, unique piece (cheaper for small fixes); view (id) " +
                "returns the current source plus any JavaScript errors the preview reported. The user can view and play " +
                "every version; to change an artifact, update it by id rather than creating a new one.",
            schema(
                "command" to JSONObject().put("type", "string").put("enum", org.json.JSONArray().put("create").put("rewrite").put("edit").put("view"))
                    .put("description", "What to do."),
                "id" to prop("string", "The artifact's id (rewrite, edit, view). For create, an optional short id."),
                "title" to prop("string", "Short title shown on the card (create; optional for rewrite)."),
                "type" to JSONObject().put("type", "string").put("enum", org.json.JSONArray().put("html").put("svg").put("markdown"))
                    .put("description", "Content type (create). Default html."),
                "content" to prop("string", "The full source (create, rewrite)."),
                "old_string" to prop("string", "Exact text to replace (edit). Must occur exactly once."),
                "new_string" to prop("string", "Replacement text (edit)."),
                required = listOf("command"),
            ),
        ),
    )

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val a = args(call)
        val what = a.optString("title").ifBlank { a.optString("id") }.ifBlank { "artifact" }
        return when (a.optString("command")) {
            "create" -> "Creating $what"
            "rewrite" -> "Rewriting $what"
            "edit" -> "Editing $what"
            "view" -> "Reading $what"
            else -> "Artifact"
        }
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> = emptyList()

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val a = args(call)
        try {
            when (a.optString("command")) {
                "create" -> {
                    val content = a.optString("content")
                    if (content.isBlank()) throw ToolError("content is empty. Pass the complete source.")
                    val type = a.optString("type").ifBlank { guessType(content) }.lowercase()
                    if (type !in TYPES) throw ToolError("type must be html, svg or markdown.")
                    val title = a.optString("title").ifBlank { "Untitled" }
                    val m = store.create(chatId, title, type, content, a.optString("id").ifBlank { null })
                    ToolResult(
                        output = "Created artifact \"${m.title}\" (id: ${m.id}, version 1, $type, ${content.length} chars). " +
                            "It's shown live in the chat. To change it, use rewrite or edit with id \"${m.id}\".",
                        summary = "Created ${m.title}",
                        artifactRef = "${m.id}@1",
                    )
                }
                "rewrite" -> {
                    val id = need(a, "id")
                    val content = a.optString("content")
                    if (content.isBlank()) throw ToolError("content is empty. Pass the complete new source.")
                    val m = store.addVersion(chatId, id, content, a.optString("title").ifBlank { null }) ?: throw unknown(id)
                    ArtifactConsole.clear(chatId, id)
                    ToolResult(
                        output = "Rewrote \"${m.title}\" (id: ${m.id}) as version ${m.versions}.",
                        summary = "Updated ${m.title} · v${m.versions}",
                        artifactRef = "${m.id}@${m.versions}",
                    )
                }
                "edit" -> {
                    val id = need(a, "id")
                    val old = a.optString("old_string")
                    if (old.isEmpty()) throw ToolError("old_string is empty.")
                    val current = store.read(chatId, id) ?: throw unknown(id)
                    val count = countOf(current, old)
                    if (count == 0) throw ToolError("old_string wasn't found in \"$id\". Use view to see the current source.")
                    if (count > 1) throw ToolError("old_string occurs $count times in \"$id\". Include more surrounding text so it's unique.")
                    val updated = current.replaceFirst(old, a.optString("new_string"))
                    val m = store.addVersion(chatId, id, updated) ?: throw unknown(id)
                    ArtifactConsole.clear(chatId, id)
                    ToolResult(
                        output = "Edited \"${m.title}\" (id: ${m.id}), now version ${m.versions}.",
                        summary = "Edited ${m.title} · v${m.versions}",
                        artifactRef = "${m.id}@${m.versions}",
                    )
                }
                "view" -> {
                    val id = need(a, "id")
                    val m = store.meta(chatId, id) ?: throw unknown(id)
                    val content = store.read(chatId, id) ?: throw unknown(id)
                    val errors = ArtifactConsole.take(chatId, id)
                    val err = if (errors.isEmpty()) "No JavaScript errors reported by the preview." else
                        "JavaScript errors reported by the preview:\n" + errors.joinToString("\n") { "- $it" }
                    ToolResult(
                        output = "Artifact \"${m.title}\" (id: ${m.id}, version ${m.versions}, ${m.type}).\n$err\n\n--- source ---\n$content",
                        summary = "Read ${m.title}" + if (errors.isNotEmpty()) " · ${errors.size} errors" else "",
                    )
                }
                else -> throw ToolError("command must be create, rewrite, edit or view.")
            }
        } catch (e: ToolError) {
            ToolResult(output = "Error: ${e.message}", isError = true, summary = e.message ?: "Failed")
        }
    }

    override suspend fun undo(undoId: String): String = "Artifacts keep every version; nothing to undo."

    private fun args(call: ModelEvent.ToolCall): JSONObject = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrDefault(JSONObject())

    private fun need(a: JSONObject, key: String): String =
        a.optString(key).ifBlank { throw ToolError("Missing \"$key\".") }

    private fun unknown(id: String): ToolError {
        val known = store.list(chatId).joinToString(", ") { it.id }
        return ToolError("No artifact \"$id\" in this chat." + if (known.isNotEmpty()) " Existing ids: $known." else "")
    }

    private fun countOf(text: String, find: String): Int {
        var n = 0
        var i = text.indexOf(find)
        while (i >= 0) {
            n++
            i = text.indexOf(find, i + find.length)
        }
        return n
    }

    companion object {
        val TYPES = setOf("html", "svg", "markdown")

        fun guessType(content: String): String {
            val t = content.trimStart().lowercase()
            return when {
                t.startsWith("<svg") || (t.startsWith("<?xml") && t.contains("<svg")) -> "svg"
                t.startsWith("<") -> "html"
                else -> "markdown"
            }
        }
    }
}
