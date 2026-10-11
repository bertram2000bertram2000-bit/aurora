package com.aurora.agent.data

import com.aurora.agent.model.Attachment
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.Block
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.ErrorBlock
import com.aurora.agent.model.Role
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.ToolStatus
import com.aurora.agent.model.Usage
import org.json.JSONArray
import org.json.JSONObject

/** JSON form of a conversation, used for saved chats. */
internal object ChatCodec {

    fun messagesToJson(messages: List<ChatMessage>): JSONArray {
        val a = JSONArray()
        messages.forEach { a.put(messageToJson(it)) }
        return a
    }

    /** One message as JSON text, the same as an element of [messagesToJson]. */
    fun messageText(m: ChatMessage): String = messageToJson(m).toString()

    fun messagesFromJson(a: JSONArray): List<ChatMessage> =
        (0 until a.length()).mapNotNull { i -> runCatching { messageFromJson(a.getJSONObject(i)) }.getOrNull() }

    private fun messageToJson(m: ChatMessage): JSONObject {
        val o = JSONObject()
        o.put("id", m.id)
        o.put("role", m.role.name)
        o.put("text", m.text)
        o.put("steer", m.steer)
        m.modelKey?.let { o.put("model", it) }
        m.reasoningDetails?.let { o.put("rd", it) }
        m.reasoningContent?.let { o.put("rc", it) }
        m.note?.let { o.put("note", it) }
        m.compact?.let { o.put("compact", it) }
        m.usage?.let { u ->
            val uo = JSONObject().put("in", u.input).put("cached", u.cached).put("write", u.cacheWrite).put("out", u.output)
                .put("est", u.costEstimated).put("sub", u.subscription)
            u.limits?.let { uo.put("lim", it) }
            u.cost?.let { uo.put("usd", it) }
            o.put("usage", uo)
        }
        val atts = JSONArray()
        m.attachments.forEach { a ->
            atts.put(
                JSONObject().put("id", a.id).put("uri", a.uri).put("name", a.name)
                    .put("mime", a.mime).put("size", a.sizeBytes).put("kind", a.kind.name),
            )
        }
        o.put("atts", atts)
        val blocks = JSONArray()
        m.blocks.forEach { blocks.put(blockToJson(it)) }
        o.put("blocks", blocks)
        return o
    }

    private fun messageFromJson(o: JSONObject): ChatMessage {
        val atts = o.optJSONArray("atts") ?: JSONArray()
        val blocks = o.optJSONArray("blocks") ?: JSONArray()
        return ChatMessage(
            id = o.getString("id"),
            role = Role.valueOf(o.getString("role")),
            text = o.optString("text", ""),
            steer = o.optBoolean("steer", false),
            modelKey = if (o.has("model")) o.getString("model") else null,
            reasoningDetails = if (o.has("rd")) o.getString("rd") else null,
            reasoningContent = if (o.has("rc")) o.getString("rc") else null,
            note = if (o.has("note")) o.getString("note") else null,
            compact = if (o.has("compact")) o.getString("compact") else null,
            usage = o.optJSONObject("usage")?.let { u ->
                Usage(
                    u.optInt("in", 0), u.optInt("cached", 0), u.optInt("write", 0), u.optInt("out", 0),
                    cost = if (u.has("usd")) u.getDouble("usd") else null,
                    costEstimated = u.optBoolean("est", false),
                    subscription = u.optBoolean("sub", false),
                    limits = if (u.has("lim")) u.getString("lim") else null,
                )
            },
            attachments = (0 until atts.length()).map { i ->
                val a = atts.getJSONObject(i)
                Attachment(
                    id = a.getString("id"),
                    uri = a.getString("uri"),
                    name = a.getString("name"),
                    mime = a.optString("mime", "application/octet-stream"),
                    sizeBytes = a.optLong("size", 0L),
                    kind = runCatching { AttachmentKind.valueOf(a.getString("kind")) }.getOrDefault(AttachmentKind.OTHER),
                )
            },
            blocks = (0 until blocks.length()).mapNotNull { i -> blockFromJson(blocks.getJSONObject(i)) },
        )
    }

    private fun blockToJson(b: Block): JSONObject {
        val o = JSONObject().put("id", b.id)
        when (b) {
            is ThinkingBlock -> {
                o.put("t", "think").put("text", b.text)
                b.durationMs?.let { o.put("dur", it) }
                b.signature?.let { o.put("sig", it) }
                b.redacted?.let { o.put("red", it) }
            }
            is TextBlock -> o.put("t", "text").put("text", b.text)
            is ErrorBlock -> o.put("t", "err").put("msg", b.message)
            is ToolBlock -> {
                o.put("t", "tool").put("name", b.name).put("args", b.args).put("batch", b.batch)
                    .put("status", b.status.name).put("summary", b.summary).put("output", b.output)
                    .put("undone", b.undone)
                b.durationMs?.let { o.put("dur", it) }
                b.undoId?.let { o.put("undo", it) }
                b.signature?.let { o.put("sig", it) }
                b.jobId?.let { o.put("job", it) }
                b.jobState?.let { o.put("jobState", it) }
                if (b.durable) o.put("durable", true).put("started", b.startedAt)
                b.jobOutput?.let { o.put("jobOut", it.take(20_000)) }
                b.agentChatId?.let { o.put("agent", it) }
                b.artifactRef?.let { o.put("art", it) }
                b.map?.let { o.put("map", it) }
                b.trailer?.let { o.put("trail", it) }
                if (b.images.isNotEmpty()) {
                    val imgs = JSONArray()
                    b.images.forEach { a ->
                        imgs.put(JSONObject().put("id", a.id).put("uri", a.uri).put("name", a.name).put("mime", a.mime).put("size", a.sizeBytes))
                    }
                    o.put("imgs", imgs)
                }
                if (b.files.isNotEmpty()) {
                    val files = JSONArray()
                    b.files.forEach { a ->
                        files.put(
                            JSONObject().put("id", a.id).put("uri", a.uri).put("name", a.name)
                                .put("mime", a.mime).put("size", a.sizeBytes).put("kind", a.kind.name),
                        )
                    }
                    o.put("files", files)
                }
                val diff = JSONArray()
                b.diff.forEach { d -> diff.put(JSONArray().put(d.kind.name).put(d.text)) }
                o.put("diff", diff)
            }
        }
        return o
    }

    private fun blockFromJson(o: JSONObject): Block? {
        val id = o.getString("id")
        return when (o.optString("t")) {
            "think" -> ThinkingBlock(
                id = id,
                text = o.optString("text", ""),
                streaming = false,
                startedAt = 0L,
                durationMs = if (o.has("dur")) o.getLong("dur") else null,
                signature = if (o.has("sig")) o.getString("sig") else null,
                redacted = if (o.has("red")) o.getString("red") else null,
            )
            "text" -> TextBlock(id, o.optString("text", ""))
            "err" -> ErrorBlock(id, o.optString("msg", ""))
            "tool" -> {
                val diffArr = o.optJSONArray("diff") ?: JSONArray()
                val diff = (0 until diffArr.length()).mapNotNull { i ->
                    val d = diffArr.optJSONArray(i) ?: return@mapNotNull null
                    val kind = runCatching { DiffLine.Kind.valueOf(d.getString(0)) }.getOrNull() ?: return@mapNotNull null
                    DiffLine(kind, d.optString(1, ""))
                }
                val saved = runCatching { ToolStatus.valueOf(o.getString("status")) }.getOrDefault(ToolStatus.ERROR)
                // A run that was cut off by the app closing can't resume.
                val interrupted = saved == ToolStatus.RUNNING || saved == ToolStatus.AWAITING_APPROVAL
                ToolBlock(
                    id = id,
                    name = o.getString("name"),
                    args = o.optString("args", "{}"),
                    batch = o.optInt("batch", 0),
                    status = if (interrupted) ToolStatus.ERROR else saved,
                    summary = if (interrupted) "Interrupted" else o.optString("summary", ""),
                    output = if (interrupted) "Interrupted before it finished." else o.optString("output", ""),
                    diff = diff,
                    startedAt = o.optLong("started", 0L),
                    durationMs = if (o.has("dur")) o.getLong("dur") else null,
                    undoId = if (o.has("undo")) o.getString("undo") else null,
                    undone = o.optBoolean("undone", false),
                    signature = if (o.has("sig")) o.getString("sig") else null,
                    jobId = if (o.has("job")) o.getString("job") else null,
                    // An in-app job can't outlive the app; say so instead of spinning forever. A detached
                    // Termux job can, and is picked up again when the chat is opened.
                    durable = o.optBoolean("durable", false),
                    jobState = if (o.has("jobState")) o.getString("jobState").let { if (it == "running" && !o.optBoolean("durable", false)) "lost" else it } else null,
                    jobOutput = if (o.has("jobOut")) o.getString("jobOut") else null,
                    agentChatId = if (o.has("agent")) o.getString("agent") else null,
                    artifactRef = if (o.has("art")) o.getString("art") else null,
                    map = if (o.has("map")) o.getString("map") else null,
                    trailer = if (o.has("trail")) o.getString("trail") else null,
                    images = o.optJSONArray("imgs")?.let { arr ->
                        (0 until arr.length()).mapNotNull { i ->
                            val a = arr.optJSONObject(i) ?: return@mapNotNull null
                            Attachment(
                                id = a.optString("id"), uri = a.optString("uri"), name = a.optString("name"),
                                mime = a.optString("mime", "image/jpeg"), sizeBytes = a.optLong("size", 0L), kind = AttachmentKind.IMAGE,
                            )
                        }
                    }.orEmpty(),
                    files = o.optJSONArray("files")?.let { arr ->
                        (0 until arr.length()).mapNotNull { i ->
                            val a = arr.optJSONObject(i) ?: return@mapNotNull null
                            Attachment(
                                id = a.optString("id"), uri = a.optString("uri"), name = a.optString("name"),
                                mime = a.optString("mime", "application/octet-stream"), sizeBytes = a.optLong("size", 0L),
                                kind = runCatching { AttachmentKind.valueOf(a.optString("kind")) }.getOrDefault(AttachmentKind.OTHER),
                            )
                        }
                    }.orEmpty(),
                )
            }
            else -> null
        }
    }
}
