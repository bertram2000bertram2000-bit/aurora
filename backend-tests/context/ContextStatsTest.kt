import com.aurora.agent.model.ChatMessage
import com.aurora.agent.model.ContextLevel
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.Role
import com.aurora.agent.model.Usage
import com.aurora.agent.model.contextStatsOf

/*
 * The context ring: how full the window is, what the chat cost, and what the cache saved. The fill comes from the last request's
 * reported input plus its reply, so these checks pin that rule, the colour thresholds, rewinds, model switches and missing data.
 */
private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}
private fun <T> eq(name: String, got: T, want: T) = ok(name, got == want, "got=$got want=$want")
private fun near(a: Double?, b: Double) = a != null && Math.abs(a - b) < 1e-9

private fun model(ctx: Int? = 100_000, inP: Double? = 3.0, outP: Double? = 15.0, readP: Double? = null, id: String = "m", provider: String = "p") =
    ModelInfo(id = id, name = id, providerId = provider, contextTokens = ctx, inputPerM = inP, outputPerM = outP, cacheReadPerM = readP)

private fun reply(u: Usage?, key: String = "p|m") = ChatMessage(id = "a" + System.nanoTime(), role = Role.ASSISTANT, modelKey = key, usage = u)
private fun user(text: String = "hi") = ChatMessage(id = "u" + System.nanoTime(), role = Role.USER, text = text)

fun main() {
    // Nothing yet.
    val empty = contextStatsOf(emptyList(), model())
    ok("empty chat is unknown", !empty.known && empty.fraction == null && empty.requests == 0)
    eq("empty chat uses nothing", empty.used, 0)
    ok("empty chat has no cost", empty.cost == null)
    ok("window still known without usage", empty.window == 100_000 && empty.free == 100_000)

    // Fill = last request's input + its reply.
    val one = contextStatsOf(listOf(user(), reply(Usage(input = 20_000, cached = 0, cacheWrite = 0, output = 1_000))), model())
    eq("used is input plus reply", one.used, 21_000)
    ok("fraction is used over window", near(one.fraction, 0.21))
    eq("free is what is left", one.free, 79_000)
    ok("21% is not warm", one.level == ContextLevel.OK)

    // Only the LAST request decides the fill; earlier ones only add to the totals.
    val grow = contextStatsOf(
        listOf(
            user(), reply(Usage(input = 10_000, cached = 0, cacheWrite = 8_000, output = 500)),
            user(), reply(Usage(input = 30_000, cached = 8_000, cacheWrite = 0, output = 700)),
            user(), reply(Usage(input = 50_000, cached = 30_000, cacheWrite = 0, output = 2_000)),
        ),
        model(),
    )
    eq("fill follows the last request", grow.used, 52_000)
    eq("three requests counted", grow.requests, 3)
    eq("input adds up", grow.inputTotal, 90_000L)
    eq("cached adds up", grow.cachedTotal, 38_000L)
    eq("cache writes add up", grow.cacheWriteTotal, 8_000L)
    eq("output adds up", grow.outputTotal, 3_200L)
    eq("cache hit rate over the chat", grow.cacheHitPercent, 42)
    eq("last request cache rate", grow.lastCachePercent, 60)
    eq("last request uncached part", grow.lastUncached, 20_000)

    // Colour thresholds: below 60% fine, 60% warm, 85% hot, and the ring never overflows.
    fun at(tokens: Int) = contextStatsOf(listOf(reply(Usage(input = tokens, cached = 0, cacheWrite = 0, output = 0))), model())
    ok("59% is OK", at(59_000).level == ContextLevel.OK)
    ok("60% is warm", at(60_000).level == ContextLevel.WARM)
    ok("84% is warm", at(84_000).level == ContextLevel.WARM)
    ok("85% is hot", at(85_000).level == ContextLevel.HOT)
    ok("over the window caps at 100%", near(at(140_000).fraction, 1.0) && at(140_000).free == 0)

    // A rewind drops the last replies: the ring follows what is left.
    val before = listOf(
        user(), reply(Usage(input = 10_000, cached = 0, cacheWrite = 0, output = 500)),
        user(), reply(Usage(input = 70_000, cached = 0, cacheWrite = 0, output = 500)),
    )
    ok("before rewind is warm", contextStatsOf(before, model()).level == ContextLevel.WARM)
    val after = contextStatsOf(before.take(2), model())
    eq("after rewind the fill goes back", after.used, 10_500)
    eq("after rewind one request is left", after.requests, 1)

    // Window unknown: no fraction, tokens still shown, never a crash.
    val noWindow = contextStatsOf(listOf(reply(Usage(input = 5_000, cached = 0, cacheWrite = 0, output = 100))), model(ctx = null))
    ok("unknown window has no fraction", noWindow.fraction == null && noWindow.free == null && noWindow.window == null)
    eq("unknown window still counts tokens", noWindow.used, 5_100)
    ok("unknown window is OK level", noWindow.level == ContextLevel.OK)
    ok("window of 0 counts as unknown", contextStatsOf(listOf(reply(Usage(1, 0, 0, 1))), model(ctx = 0)).window == null)
    ok("no model at all", contextStatsOf(listOf(reply(Usage(1000, 0, 0, 10))), null).let { it.window == null && it.savedUsd == null && it.used == 1010 })

    // Provider that reports no input size: nothing is claimed.
    val silent = contextStatsOf(listOf(reply(Usage(input = 0, cached = 0, cacheWrite = 0, output = 300))), model())
    ok("zero reported input is not known", !silent.known && silent.fraction == null)
    eq("it is still one request", silent.requests, 1)

    // Messages without usage (user turns, error cards, the reply still streaming) are skipped.
    val mixed = contextStatsOf(listOf(user(), reply(null), reply(Usage(2_000, 0, 0, 100)), user(), reply(null)), model())
    eq("replies without usage are skipped", mixed.requests, 1)
    eq("fill comes from the last reply that has usage", mixed.used, 2_100)

    // Cost: provider-reported and estimated mix; subscription flag; no cost when none is priced.
    val priced = contextStatsOf(
        listOf(
            reply(Usage(1000, 0, 0, 100, cost = 0.25)),
            reply(Usage(1000, 0, 0, 100, cost = 0.10, costEstimated = true)),
            reply(Usage(1000, 0, 0, 100, cost = null)),
        ),
        model(),
    )
    ok("cost is the sum of priced requests", near(priced.cost, 0.35))
    ok("one estimate makes the total an estimate", priced.costEstimated)
    ok("exact costs stay exact", !contextStatsOf(listOf(reply(Usage(10, 0, 0, 10, cost = 0.5))), model()).costEstimated)
    ok("no priced request gives no cost", contextStatsOf(listOf(reply(Usage(10, 0, 0, 10))), model()).cost == null)
    ok("free model costs zero, not unknown", near(contextStatsOf(listOf(reply(Usage(10, 0, 0, 10, cost = 0.0))), model()).cost, 0.0))
    ok("subscription flag carries over", contextStatsOf(listOf(reply(Usage(10, 0, 0, 10, cost = 0.2, costEstimated = true, subscription = true))), model()).subscription)

    // Cache saving: cached tokens at (input price - cache read price). Default read price is a tenth of input.
    val saving = contextStatsOf(listOf(reply(Usage(2_000_000, 1_000_000, 0, 0))), model(inP = 3.0))
    ok("1M cached tokens at \$3 saves \$2.70", near(saving.savedUsd, 2.70), saving.savedUsd.toString())
    val explicit = contextStatsOf(listOf(reply(Usage(2_000_000, 1_000_000, 0, 0))), model(inP = 3.0, readP = 0.30))
    ok("published cache price is used", near(explicit.savedUsd, 2.70))
    val cheapRead = contextStatsOf(listOf(reply(Usage(2_000_000, 1_000_000, 0, 0))), model(inP = 2.0, readP = 0.5))
    ok("saving uses the model's own prices", near(cheapRead.savedUsd, 1.5))
    ok("no price gives no saving", contextStatsOf(listOf(reply(Usage(1000, 500, 0, 0))), model(inP = null)).savedUsd == null)
    ok("zero price gives no saving", contextStatsOf(listOf(reply(Usage(1000, 500, 0, 0))), model(inP = 0.0)).savedUsd == null)
    ok("no cached tokens saves nothing", near(contextStatsOf(listOf(reply(Usage(1000, 0, 0, 0))), model()).savedUsd, 0.0))
    val other = contextStatsOf(listOf(reply(Usage(2_000_000, 1_000_000, 0, 0), key = "p|older")), model())
    ok("requests by another model are not priced with this one's prices", near(other.savedUsd, 0.0))
    ok("but they still count in the totals", other.cachedTotal == 1_000_000L && other.requests == 1)
    ok("cache price above input price never gives a negative saving", near(contextStatsOf(listOf(reply(Usage(10, 10, 0, 0))), model(inP = 1.0, readP = 2.0)).savedUsd, 0.0))

    // Recent list: newest first, capped, model names shortened.
    val many = (1..20).map { reply(Usage(input = it * 100, cached = it * 50, cacheWrite = 0, output = it), key = "openrouter|anthropic/claude-x") }
    val rec = contextStatsOf(many, model()).recent
    eq("recent is capped", rec.size, 12)
    eq("recent is newest first", rec.first().input, 2000)
    eq("recent ends at the 9th", rec.last().input, 900)
    eq("model name loses provider and vendor", rec.first().model, "claude-x")
    eq("recent cache percent", rec.first().cachedPercent, 50)
    ok("one model is not mixed", !contextStatsOf(many, model()).mixedModels)
    val two = contextStatsOf(listOf(reply(Usage(1, 0, 0, 1), key = "p|a"), reply(Usage(1, 0, 0, 1), key = "p|b")), model())
    ok("two models are mixed", two.mixedModels)
    ok("a reply with no model key is tolerated", contextStatsOf(listOf(reply(Usage(1, 0, 0, 1), key = "nokey")), model()).recent.first().model == "nokey")

    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    if (failures > 0) System.exit(1)
}
