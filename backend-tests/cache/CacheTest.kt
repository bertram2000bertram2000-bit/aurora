import com.aurora.agent.model.Attachment
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.Role
import com.aurora.agent.model.TextBlock
import com.aurora.agent.model.ThinkingBlock
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.ToolStatus
import com.aurora.agent.provider.CacheBreakpoints
import com.aurora.agent.session.CachePrint

/* Prompt cache: where breakpoints go, and the explanation of a miss (CachePrint), on the real classes. */
private var failures = 0
private fun ok(name: String, cond: Boolean, detail: Any? = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private fun user(id: String, text: String, note: String? = null) = ChatMessage(id, Role.USER, text = text, note = note)
private fun reply(id: String, vararg tools: ToolBlock, text: String = "") =
    ChatMessage(id, Role.ASSISTANT, blocks = listOfNotNull(if (text.isEmpty()) null else TextBlock("t$id", text)) + tools, modelKey = "p|m")
private fun tool(id: String, name: String, out: String, status: ToolStatus = ToolStatus.DONE) =
    ToolBlock(id = id, name = name, args = "{\"path\":\"a\"}", batch = 1, status = status, output = out, startedAt = 0L)

fun main() {
    // ---- breakpoints, Chat Completions shape
    val agentRun = listOf("system", "user", "assistant", "tool", "assistant", "tool", "tool", "tool")
    ok("chat: newest tool message and the end of the previous request", CacheBreakpoints.chat(agentRun) == listOf(7, 3), CacheBreakpoints.chat(agentRun))
    val many = listOf("system", "user", "assistant", "tool") + List(30) { "tool" }.let { listOf("assistant") + it }
    val bp = CacheBreakpoints.chat(many)
    ok("chat: 30 parallel results still mark the previous request's end, not the run's first message", bp == listOf(many.size - 1, 3), bp)
    ok("chat: a fresh chat has one breakpoint", CacheBreakpoints.chat(listOf("system", "user")) == listOf(1))
    ok("chat: user, reply, user marks both user turns", CacheBreakpoints.chat(listOf("system", "user", "assistant", "user")) == listOf(3, 1))
    ok("chat: images after tool results (a user message) count as the same turn", CacheBreakpoints.chat(listOf("user", "assistant", "tool", "assistant", "tool", "user")) == listOf(5, 2))
    ok("chat: nothing to mark without input", CacheBreakpoints.chat(listOf("system")).isEmpty())
    ok("chat: empty", CacheBreakpoints.chat(emptyList()).isEmpty())

    // ---- breakpoints, Anthropic shape
    ok("anthropic: newest three user turns", CacheBreakpoints.anthropic(listOf("user", "assistant", "user", "assistant", "user", "assistant", "user")) == listOf(6, 4, 2))
    ok("anthropic: fewer turns than breakpoints", CacheBreakpoints.anthropic(listOf("user")) == listOf(0))

    // ---- fingerprints
    val t0 = 1_000_000L
    val h1 = listOf(user("u1", "build it", note = "[time]"), reply("a1", tool("c1", "read_file", "contents")))
    val h2 = h1 + reply("a2", tool("c2", "edit_file", "Edited a"))
    val p1 = CachePrint.of(h1, "SYS", "TOOLS", "p|m", t0, false, 300_000L)
    val p2 = CachePrint.of(h2, "SYS", "TOOLS", "p|m", t0 + 30_000L, false, 300_000L)
    ok("no miss to explain when the cache was read", CachePrint.diagnose(p1, true, p2, 100_000, 99_000) == null)
    ok("no miss for a small prompt", CachePrint.diagnose(p1, true, p2, 2_000, 0) == null)
    ok("no miss when the provider never cached before", CachePrint.diagnose(p1, false, p2, 100_000, 0) == null)
    ok("no miss for the first request", CachePrint.diagnose(null, true, p2, 100_000, 0) == null)

    val providerSide = CachePrint.diagnose(p1, true, p2, 100_000, 0)
    ok("same prefix, in time: provider side", providerSide?.kind == "provider", providerSide)

    val late = CachePrint.of(h2, "SYS", "TOOLS", "p|m", t0 + 7 * 60_000L, false, 300_000L)
    val expired = CachePrint.diagnose(p1, true, late, 100_000, 0)
    ok("7 minutes later with a 5-minute cache: expired", expired?.kind == "expired" && expired.text.contains("7 min"), expired)

    ok("system prompt changed", CachePrint.diagnose(p1, true, CachePrint.of(h2, "SYS2", "TOOLS", "p|m", t0 + 1, false, 300_000L), 100_000, 0)?.kind == "system")
    ok("tools changed", CachePrint.diagnose(p1, true, CachePrint.of(h2, "SYS", "TOOLS2", "p|m", t0 + 1, false, 300_000L), 100_000, 0)?.kind == "tools")
    ok("model changed", CachePrint.diagnose(p1, true, CachePrint.of(h2, "SYS", "TOOLS", "p|other", t0 + 1, false, 300_000L), 100_000, 0)?.kind == "model")
    ok("compat retry", CachePrint.diagnose(p1, true, CachePrint.of(h2, "SYS", "TOOLS", "p|m", t0 + 1, true, 300_000L), 100_000, 0)?.kind == "compat")

    // An earlier tool result rewritten after it was sent: names the message.
    val mutated = listOf(h1[0], reply("a1", tool("c1", "read_file", "contents CHANGED"))) + h2.drop(2)
    val m = CachePrint.diagnose(p1, true, CachePrint.of(mutated, "SYS", "TOOLS", "p|m", t0 + 1, false, 300_000L), 100_000, 0)
    ok("a changed earlier tool result is found and named", m?.kind == "message" && m.text.contains("Message 2") && m.text.contains("read_file"), m)

    ok("a rewind is recognised", CachePrint.diagnose(p2, true, CachePrint.of(h1.take(1), "SYS", "TOOLS", "p|m", t0 + 1, false, 300_000L), 100_000, 0)?.kind == "rewind")

    // Display-only changes must not count as a change.
    val displayOnly = h1[1].copy(blocks = h1[1].blocks.map { b -> if (b is ToolBlock) b.copy(durationMs = 99, undone = true, jobState = "done", summary = "x · undone") else b })
    ok("duration, undo flag, job state and summary (with output) don't change the hash", CachePrint.messageHash(displayOnly) == CachePrint.messageHash(h1[1]))
    // What reaches the model must.
    val withTrailer = h1[1].copy(blocks = h1[1].blocks.map { b -> if (b is ToolBlock) b.copy(trailer = "[note]") else b })
    ok("a trailer note changes the hash", CachePrint.messageHash(withTrailer) != CachePrint.messageHash(h1[1]))
    val img = h1[1].copy(blocks = h1[1].blocks.map { b -> if (b is ToolBlock) b.copy(images = listOf(Attachment("i", "file:///x.jpg", "x.jpg", "image/jpeg", 1, AttachmentKind.IMAGE))) else b })
    ok("tool images change the hash", CachePrint.messageHash(img) != CachePrint.messageHash(h1[1]))
    val think = ChatMessage("a9", Role.ASSISTANT, blocks = listOf(ThinkingBlock("k", "hmm", streaming = false, startedAt = 0, signature = "sig")))
    ok("compat leaves thinking out of the hash", CachePrint.messageHash(think, compat = true) == CachePrint.messageHash(think.copy(blocks = emptyList()), compat = true))
    ok("hash is stable", CachePrint.fnv("abc") == CachePrint.fnv("abc") && CachePrint.fnv("abc") != CachePrint.fnv("abd"))

    // The trailer reaches the model inside the tool result.
    val (text, _) = com.aurora.agent.provider.toolResultText(tool("c", "x", "out").copy(trailer = "[Note from Aurora: job1 finished]"))
    ok("trailer follows the tool result", text == "out\n\n[Note from Aurora: job1 finished]", text)

    // ---- /compact: the summary replaces everything before it
    val before = listOf(user("u1", "build the game"), reply("a1", tool("c1", "read_file", "contents")), user("u2", "now fix it"), reply("a2", text = "fixed"))
    val marker = ChatMessage("m1", Role.ASSISTANT, compact = "## Goal\nBuild the game.", modelKey = "p|m",
        usage = com.aurora.agent.model.Usage(input = 300_000, cached = 299_000, cacheWrite = 0, output = 900))
    val after = before + marker + user("u3", "continue")
    val entries = com.aurora.agent.provider.toEntries(after, "p|m", withTools = true)
    val first = entries.first() as com.aurora.agent.provider.Entry.User
    val firstText = first.parts.filterIsInstance<com.aurora.agent.provider.Part.Text>().joinToString("\n") { it.text }
    ok("after compaction the model gets the summary, then the new message, and nothing older", entries.size == 1 && firstText.contains("handover summary") && firstText.contains("Build the game.") && firstText.contains("continue") && !firstText.contains("build the game"), entries)
    val again = after + reply("a3", tool("c3", "edit_file", "Edited")) + ChatMessage("m2", Role.ASSISTANT, compact = "second summary", modelKey = "p|m")
    val e2 = com.aurora.agent.provider.toEntries(again, "p|m", withTools = true)
    ok("only the newest summary counts", e2.size == 1 && (e2[0] as com.aurora.agent.provider.Entry.User).parts.any { it is com.aurora.agent.provider.Part.Text && it.text.contains("second summary") && !it.text.contains("Build the game") })
    val stats = com.aurora.agent.model.contextStatsOf(after.dropLast(1), null)
    ok("right after compacting the ring shows the summary's size, the totals keep the cost", stats.used in 20..200 && stats.requests == 1 && stats.inputTotal == 300_000L, stats)
    ok("the summary is part of the fingerprint", CachePrint.messageHash(marker) != CachePrint.messageHash(marker.copy(compact = "other")))

    // ---- reasoning_content (DeepSeek and other Chat Completions servers): kept and sent back, the same every request
    val E = com.aurora.agent.provider.Entry.Assistant::class.java
    val think1 = reply("r1", tool("k1", "read_file", "contents")).copy(reasoningContent = "I should read the file.")
    val think2 = reply("r2", text = "Done.").copy(reasoningContent = "It is fine.")
    val chatR = listOf(user("ur", "check it"), think1, think2)
    val asst = com.aurora.agent.provider.toEntries(chatR, "p|m", withTools = true).filterIsInstance(E)
    ok("reasoning_content goes back with a tool-call reply", asst.getOrNull(0)?.reasoningContent == "I should read the file.", asst)
    ok("reasoning_content goes back with a reply without tool calls too", asst.getOrNull(1)?.reasoningContent == "It is fine.", asst)
    val otherModel = com.aurora.agent.provider.toEntries(chatR, "p|other", withTools = true).filterIsInstance(E)
    ok("another model never gets this model's reasoning", otherModel.all { it.reasoningContent == null }, otherModel)
    val longer = chatR + user("ur2", "and now?") + reply("r3", tool("k3", "list_dir", "a b")).copy(reasoningContent = "List it.")
    val e3 = com.aurora.agent.provider.toEntries(longer, "p|m", withTools = true).filterIsInstance(E)
    ok("earlier replies are sent the same way once the chat grows (stable prefix)", e3.take(2) == asst, e3)
    val split = listOf(user("us", "go"), reply("s1", text = "Part one.").copy(reasoningContent = "A"), reply("s2", tool("k4", "read_file", "x")).copy(reasoningContent = "B"))
    val merged = com.aurora.agent.provider.toEntries(split, "p|m", withTools = true).filterIsInstance(E)
    ok("two replies merged into one keep both reasonings, in order", merged.size == 1 && merged[0].reasoningContent == "A\n\nB", merged)
    ok("reasoning_content is part of the fingerprint", CachePrint.messageHash(think1) != CachePrint.messageHash(think1.copy(reasoningContent = "x")))
    ok("a retry without replay leaves reasoning_content out of the fingerprint", CachePrint.messageHash(think1, true) == CachePrint.messageHash(think1.copy(reasoningContent = null), true))

    // ---- the reasoning setting really sent is part of the request
    val on = CachePrint.of(h1, "SYS", "TOOLS", "p|m", t0, false, 300_000L).copy(reasoning = "ChatPlan(flavor=DEEPSEEK, effort=high, thinking=enabled)")
    val off = CachePrint.of(h2, "SYS", "TOOLS", "p|m", t0 + 5_000L, false, 300_000L).copy(reasoning = "ChatPlan(flavor=DEEPSEEK, effort=null, thinking=null)")
    val rMiss = CachePrint.diagnose(on, true, off, 150_000, 27_000)
    ok("a lowered reasoning setting is named as the cause, not the provider", rMiss?.kind == "reasoning" && rMiss.text.contains("thinking=null"), rMiss)
    ok("the same setting both times is not a reasoning miss", CachePrint.diagnose(on, true, off.copy(reasoning = on.reasoning), 150_000, 27_000)?.kind == "provider")
    ok("an unknown setting is not a reasoning miss", CachePrint.diagnose(on.copy(reasoning = null), true, off, 150_000, 27_000)?.kind == "provider")

    // ---- a gateway answering from another upstream server (OpenCode Go moves DeepSeek between two stacks)
    val stackA = "model deepseek-v4.1-flash · id #36 · usage details.cached_tokens,prompt_cache_hit_tokens,prompt_cache_miss_tokens,prompt_tokens"
    val stackB = "model deepseek-v4.1-flash · id chatcmpl-#29 · usage details.cached_tokens,prompt_tokens"
    val onA = CachePrint.of(h1, "SYS", "TOOLS", "p|m", t0, false, 300_000L).copy(route = stackA)
    val onB = CachePrint.of(h2, "SYS", "TOOLS", "p|m", t0 + 5_000L, false, 300_000L).copy(route = stackB)
    val routeMiss = CachePrint.diagnose(onA, true, onB, 269_000, 29_000)
    ok("another upstream is named as the cause, with both shapes", routeMiss?.kind == "route" && routeMiss.text.contains("prompt_cache_hit_tokens") && routeMiss.text.contains("chatcmpl-#29"), routeMiss)
    ok("the same upstream twice is still a provider-side miss", CachePrint.diagnose(onA, true, onB.copy(route = stackA), 269_000, 29_000)?.kind == "provider")
    ok("an unknown upstream is not a route miss", CachePrint.diagnose(onA.copy(route = null), true, onB, 269_000, 29_000)?.kind == "provider")
    ok("a changed message still outranks the route (Aurora's own bug first)", CachePrint.diagnose(onA, true, CachePrint.of(listOf(user("u1", "other")) + h2.drop(1), "SYS", "TOOLS", "p|m", t0 + 1, false, 300_000L).copy(route = stackB), 269_000, 29_000)?.kind == "message")

    // ---- the shape of a reply id never contains its random part (the 1.19.2 bug: "chatcmpl-RG…" and "chatcmpl-RN…" looked like two servers)
    val idA = "chatcmpl-RGabcdefghijklmnopqrstuv"
    val idB = "chatcmpl-RN1234567890abcdefghijkl"
    ok("two ids of one server have one shape, whatever letters their random part starts with", CachePrint.idShape(idA) == "chatcmpl-#24" && CachePrint.idShape(idB) == "chatcmpl-#24", listOf(CachePrint.idShape(idA), CachePrint.idShape(idB)))
    ok("a different id length is a different shape", CachePrint.idShape("chatcmpl-" + "x".repeat(29)) != CachePrint.idShape(idA))
    ok("a bare UUID is a UUID, even when it starts with hex letters and a dash follows", CachePrint.idShape("abcdefab-1234-4d5e-8f90-1234567890ab") == "uuid" && CachePrint.idShape("3f2a1c9e-1b2c-4d5e-8f90-1234567890ab") == "uuid")
    ok("a prefixed UUID keeps its prefix", CachePrint.idShape("resp_3f2a1c9e-1b2c-4d5e-8f90-1234567890ab") == "resp_uuid", CachePrint.idShape("resp_3f2a1c9e-1b2c-4d5e-8f90-1234567890ab"))
    ok("an id without a prefix is only its length", CachePrint.idShape("A1b2C3d4E5f6A1b2C3d4E5f6A1b2C3d4E5f6") == "#36", CachePrint.idShape("A1b2C3d4E5f6A1b2C3d4E5f6A1b2C3d4E5f6"))
    val sameStackA = "model deepseek-v4.1-flash · id ${CachePrint.idShape(idA)} · usage details.cached_tokens,prompt_cache_hit_tokens,prompt_tokens,prompt_tokens_details"
    val sameStackB = "model deepseek-v4.1-flash · id ${CachePrint.idShape(idB)} · usage details.cached_tokens,prompt_cache_hit_tokens,prompt_tokens,prompt_tokens_details"
    val fullMiss = CachePrint.diagnose(
        CachePrint.of(h1, "SYS", "TOOLS", "p|m", t0, false, 300_000L).copy(route = sameStackA), true,
        CachePrint.of(h2, "SYS", "TOOLS", "p|m", t0 + 5_000L, false, 300_000L).copy(route = sameStackB), 269_000, 0,
    )
    ok("a full miss on the same upstream is not blamed on a route change (the screenshot case)", fullMiss?.kind == "provider" && fullMiss.text.contains("identical"), fullMiss)

    // ---- where the cache stopped, and whether the request ended with tool pictures
    val pic = Attachment("i1", "file:///shot.jpg", "shot.jpg", "image/jpeg", 10, AttachmentKind.IMAGE)
    val big = listOf(user("u1", "x".repeat(1_000)), reply("a1", tool("c1", "read_file", "y".repeat(50_000))), reply("a2", tool("c2", "screen", "z").copy(images = listOf(pic))))
    val pBig = CachePrint.of(big, "S".repeat(20_000), "T".repeat(80_000), "p|m", t0, false, 300_000L)
    ok("the request knows it ended with tool pictures", pBig.endsWithPictures && !CachePrint.of(big.dropLast(1), "S", "T", "p|m", t0, false, 300_000L).endsWithPictures)
    ok("a cache that read only the system part stopped before the first message", CachePrint.stopPoint(pBig, 155_000, 10_000)?.startsWith("inside the system prompt") == true, CachePrint.stopPoint(pBig, 155_000, 10_000))
    ok("a cache that read most of it stopped at a later message", CachePrint.stopPoint(pBig, 155_000, 130_000)?.contains("message 2 of 3") == true, CachePrint.stopPoint(pBig, 155_000, 130_000))
    val pBig2 = CachePrint.of(big, "S".repeat(20_000), "T".repeat(80_000), "p|m", t0 + 5_000, false, 300_000L)
    val pm = CachePrint.diagnose(pBig.copy(endsWithPictures = false), true, pBig2, 155_000, 10_000)
    ok("a provider-side miss says where the cache stopped and that pictures came last", pm?.kind == "provider" && pm.text.contains("The cache stopped inside the system prompt") && pm.text.contains("ended with new pictures"), pm)

    // ---- a refused level stays lowered for the chat, so requests keep one shape
    val R = com.aurora.agent.provider.Reasoning
    val lvl = com.aurora.agent.model.ReasoningLevel.HIGH
    val dsModel = com.aurora.agent.model.ModelInfo(id = "deepseek-v4.1-flash", name = "DeepSeek V4.1 Flash", providerId = "custom")
    val fresh = R.chat(lvl, "custom", dsModel)
    val key = R.settledKey("chat1", "custom", dsModel.id, lvl)
    ok("nothing settled: the chosen level is sent", R.recall(key, fresh) == fresh)
    val lowered = R.lowerChat(R.lowerChat(fresh)!!)!!
    R.settle(key, lowered)
    ok("after a refusal the next request starts at the lowered level", R.recall(key, R.chat(lvl, "custom", dsModel)) == lowered, R.recall(key, fresh))
    ok("another chat still starts at the chosen level", R.recall(R.settledKey("chat2", "custom", dsModel.id, lvl), fresh) == fresh)
    ok("choosing another level starts over", R.recall(R.settledKey("chat1", "custom", dsModel.id, com.aurora.agent.model.ReasoningLevel.MAX), fresh) == fresh)
    val gem = R.gemini(lvl, dsModel)
    ok("a plan of another API type is never returned", R.recall(key, gem) == gem)

    println(if (failures == 0) "ALL OK" else "$failures FAILED")
    if (failures > 0) kotlin.system.exitProcess(1)
}
