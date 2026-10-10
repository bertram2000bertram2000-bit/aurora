package com.aurora.agent.tools

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import com.aurora.agent.model.Attachment
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ToolResult
import com.aurora.agent.model.classifyAttachment
import com.aurora.agent.model.formatBytes
import com.aurora.agent.model.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * show_file: shares a file with the user as an embed in the chat. The file comes from this chat's folder (path) or from the
 * files attached to the chat (name). Any type works; pictures show as previews, everything else as a card the user can open
 * or share. The file is copied into the app's own storage first, so the card keeps working if the original moves.
 */
class ShowFileTool(
    context: Context,
    /** The chat's folder, when it has one. Built when a call runs. */
    private val workspaceFs: () -> WorkspaceFs?,
    /** The files attached to this chat. */
    private val attachments: () -> List<Attachment>,
) : ToolRuntime {

    private val app = context.applicationContext

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "show_file",
            "Show the user a file in the chat as an embed: a card they can open or share (zip, PDF, Word, any type), or a " +
                "picture preview for images. Use it for files you made or changed, and for pictures you want the user to see, " +
                "such as an edited photo. Give path for a file in this chat's folder, or name for a file attached to this chat. " +
                "It only copies the file; nothing is changed.",
            schema(
                "path" to prop("string", "A file in this chat's folder, e.g. \"exports/report.zip\"."),
                "name" to prop("string", "The name of a file attached to this chat."),
                required = emptyList(),
            ),
        ),
    )

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val target = argOf(call.args, "path")?.takeIf { it.isNotBlank() } ?: argOf(call.args, "name").orEmpty()
        return if (target.isBlank()) "Showing a file" else "Showing ${target.substringAfterLast('/')}"
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> = emptyList()

    override suspend fun undo(undoId: String): String = "Nothing to undo."

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult {
        val args = runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrNull()
            ?: return failed("The arguments were not valid JSON.")
        val path = args.optString("path").trim()
        val name = args.optString("name").trim()
        if (path.isEmpty() && name.isEmpty()) {
            return failed("Give path (a file in this chat's folder) or name (a file attached to this chat).")
        }
        return withContext(Dispatchers.IO) {
            try {
                val shared = if (path.isNotEmpty()) fromFolder(path) else fromAttachment(name)
                val lines = shared.joinToString("\n") { "- ${it.name} (${formatBytes(it.sizeBytes)})" }
                ToolResult(
                    "Shown to the user in the chat as a file embed. They can open or share it from the card:\n$lines",
                    summary = if (shared.size == 1) "Showed ${shared[0].name}" else "Showed ${shared.size} files",
                    files = shared,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: ToolError) {
                failed(e.message ?: "The file can't be shown.")
            } catch (e: Exception) {
                failed("Couldn't show the file: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun failed(message: String) = ToolResult(output = message, isError = true, summary = message.take(80))

    private fun fromFolder(path: String): List<Attachment> {
        val fs = workspaceFs() ?: throw ToolError("This chat has no folder. Show an attached file by name instead.")
        val segs = path.split('/').filter { it.isNotEmpty() && it != "." }
        if (segs.isEmpty() || segs.any { it == ".." }) throw ToolError("Give a path inside this chat's folder, without \"..\".")
        val node = fs.find(segs) ?: throw ToolError("No file at \"$path\" in this chat's folder.")
        if (node.isDirectory) throw ToolError("\"$path\" is a folder. Show one file at a time.")
        val target = sharedFile(node.name)
        fs.open(node).use { input -> target.outputStream().use { input.copyTo(it) } }
        return listOf(embed(node.name, target))
    }

    private fun fromAttachment(name: String): List<Attachment> {
        val att = attachments().distinctBy { it.id }.lastOrNull { it.name == name }
            ?: throw ToolError("No attached file is named \"$name\".")
        val target = sharedFile(att.name)
        val input = app.contentResolver.openInputStream(Uri.parse(att.uri))
            ?: throw ToolError("Couldn't open ${att.name}. It may have been removed from the phone.")
        input.use { source -> target.outputStream().use { source.copyTo(it) } }
        return listOf(embed(att.name, target))
    }

    /** A fresh folder for one shared file, so two files with the same name never clash. */
    private fun sharedFile(name: String): File {
        val dir = File(File(app.filesDir, "shared"), newId()).apply { mkdirs() }
        val safe = name.replace(Regex("[/\\\\:*?\"<>|]"), "_").take(120).ifBlank { "file" }
        return File(dir, safe)
    }

    private fun embed(name: String, file: File): Attachment {
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
            ?: "application/octet-stream"
        return Attachment(newId(), Uri.fromFile(file).toString(), name, mime, file.length(), classifyAttachment(name, mime))
    }
}
