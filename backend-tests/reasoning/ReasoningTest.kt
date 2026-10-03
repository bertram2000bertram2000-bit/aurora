import com.aurora.agent.model.ApiFormat
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.ReasoningLevel
import com.aurora.agent.model.ReasoningLevel.*
import com.aurora.agent.model.ThinkingMode
import com.aurora.agent.provider.Reasoning
import com.aurora.agent.provider.Reasoning.ChatFlavor
import com.aurora.agent.provider.withReasoningFallback
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList

/*
 * The reasoning level: what each provider is sent for each level, what stays exactly as it was for Auto, how a level a model does not
 * accept is clamped, and how a request the provider refuses is retried one step lower.
 */
private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}
private fun <T> eq(name: String, got: T, want: T) = ok(name, got == want, "got=$got want=$want")

private fun model(id: String, provider: String = "x", thinking: ThinkingMode = ThinkingMode.UNKNOWN, reasoning: Boolean? = null, efforts: Set<ReasoningLevel>? = null) =
    ModelInfo(id = id, name = id, providerId = provider, thinking = thinking, reasoning = reasoning, efforts = efforts)

private val ALL5 = setOf(LOW, MEDIUM, HIGH, XHIGH, MAX)

fun main() {
    // ---- the levels themselves
    eq("parse by id", ReasoningLevel.parse("high"), HIGH)
    eq("parse by name, any case", ReasoningLevel.parse("XHIGH"), XHIGH)
    eq("parse trims", ReasoningLevel.parse("  medium "), MEDIUM)
    eq("parse of nothing is Auto", ReasoningLevel.parse(null), AUTO)
    eq("parse of nonsense is Auto", ReasoningLevel.parse("ultra"), AUTO)
    eq("parse of empty is Auto", ReasoningLevel.parse(""), AUTO)
    ok("asksForThinking is false for Auto and Off only", ReasoningLevel.entries.filter { !it.asksForThinking } == listOf(AUTO, OFF))
    ok("labels are unique and non-empty", ReasoningLevel.entries.map { it.label }.toSet().size == ReasoningLevel.entries.size && ReasoningLevel.entries.all { it.label.isNotBlank() })
    ok("ids round-trip through parse", ReasoningLevel.entries.all { ReasoningLevel.parse(it.id) == it })

    // ---- clamp
    eq("clamp: supported level is kept", Reasoning.clamp(HIGH, ALL5), HIGH)
    eq("clamp: unsupported goes down", Reasoning.clamp(XHIGH, setOf(LOW, MEDIUM, HIGH, MAX)), HIGH)
    eq("clamp: max falls to the highest below", Reasoning.clamp(MAX, setOf(LOW, MEDIUM, HIGH)), HIGH)
    eq("clamp: below everything goes to the lowest accepted", Reasoning.clamp(LOW, setOf(HIGH, MAX)), HIGH)
    eq("clamp: unknown support keeps the level", Reasoning.clamp(XHIGH, null), XHIGH)
    eq("clamp: nothing accepted is null", Reasoning.clamp(HIGH, emptySet()), null)
    eq("clamp: Auto and Off in the supported set are not levels to ask for", Reasoning.clamp(MEDIUM, setOf(AUTO, OFF)), null)

    // ---- effort word ladder
    eq("ladder max", Reasoning.lowerWord("max"), "xhigh")
    eq("ladder xhigh", Reasoning.lowerWord("xhigh"), "high")
    eq("ladder none", Reasoning.lowerWord("none"), "minimal")
    eq("ladder minimal", Reasoning.lowerWord("minimal"), "low")
    eq("ladder low ends", Reasoning.lowerWord("low"), null)
    eq("ladder high ends", Reasoning.lowerWord("high"), null)
    run {
        var w: String? = "max"; val seen = ArrayList<String>()
        while (w != null) { seen += w; w = Reasoning.lowerWord(w) }
        eq("ladder from max", seen, listOf("max", "xhigh", "high"))
    }

    // ---- Anthropic: Auto is exactly what 1.13.1 sent
    val adaptive = model("claude-opus-5-5", "anthropic", ThinkingMode.ADAPTIVE, true, ALL5)
    val adaptiveNoEfforts = model("claude-x", "anthropic", ThinkingMode.ADAPTIVE, true)
    val budget = model("claude-3-7-sonnet", "anthropic", ThinkingMode.BUDGET, true)
    val noThink = model("claude-haiku", "anthropic", ThinkingMode.NONE, false)
    val unknown = model("minimax-m2", "opencode", ThinkingMode.UNKNOWN)
    fun a(l: ReasoningLevel, m: ModelInfo, max: Int = 32_000, show: Boolean = true) = Reasoning.anthropic(l, m, max, show)
    eq("anthropic auto adaptive", a(AUTO, adaptive), Reasoning.AnthropicPlan("adaptive", null, null))
    eq("anthropic auto budget is half of max_tokens, capped at 16,000", a(AUTO, budget), Reasoning.AnthropicPlan("enabled", 16_000, null))
    eq("anthropic auto budget small", a(AUTO, budget, 4000), Reasoning.AnthropicPlan("enabled", 2000, null))
    eq("anthropic auto budget skipped at 2,048 or less", a(AUTO, budget, 2048), Reasoning.AnthropicPlan.NONE)
    eq("anthropic auto with Show thinking off sends nothing", a(AUTO, adaptive, show = false), Reasoning.AnthropicPlan.NONE)
    eq("anthropic auto, model without thinking", a(AUTO, noThink), Reasoning.AnthropicPlan.NONE)
    eq("anthropic auto, unknown thinking", a(AUTO, unknown), Reasoning.AnthropicPlan.NONE)
    // explicit levels
    for (l in listOf(LOW, MEDIUM, HIGH, XHIGH, MAX)) eq("anthropic ${l.id} adaptive carries its effort", a(l, adaptive), Reasoning.AnthropicPlan("adaptive", null, l.id))
    eq("anthropic level without known efforts sends adaptive only", a(HIGH, adaptiveNoEfforts), Reasoning.AnthropicPlan("adaptive", null, null))
    eq("anthropic xhigh clamps to a supported level", a(XHIGH, model("m", "anthropic", ThinkingMode.ADAPTIVE, true, setOf(LOW, MEDIUM, HIGH, MAX))), Reasoning.AnthropicPlan("adaptive", null, "high"))
    eq("anthropic explicit level ignores the Show thinking switch", a(HIGH, adaptive, show = false), Reasoning.AnthropicPlan("adaptive", null, "high"))
    eq("anthropic off sends nothing (never type disabled)", a(OFF, adaptive), Reasoning.AnthropicPlan.NONE)
    eq("anthropic level on a model without thinking sends nothing", a(HIGH, noThink), Reasoning.AnthropicPlan.NONE)
    eq("anthropic level on unknown thinking sends nothing", a(HIGH, unknown), Reasoning.AnthropicPlan.NONE)
    // budgets
    eq("budget low at 32,000", Reasoning.budgetFor(LOW, 32_000), 4_800)
    eq("budget medium at 32,000", Reasoning.budgetFor(MEDIUM, 32_000), 11_200)
    eq("budget high at 32,000", Reasoning.budgetFor(HIGH, 32_000), 17_600)
    eq("budget xhigh at 32,000", Reasoning.budgetFor(XHIGH, 32_000), 22_400)
    eq("budget max at 32,000", Reasoning.budgetFor(MAX, 32_000), 25_600)
    eq("budget keeps 4,096 for the answer", Reasoning.budgetFor(MAX, 8_000), 3_904)
    eq("budget never below 1,024", Reasoning.budgetFor(LOW, 6_000), 1_024)
    eq("budget impossible when max_tokens is too small", Reasoning.budgetFor(LOW, 5_000), null)
    eq("budget capped at 64,000", Reasoning.budgetFor(MAX, 1_000_000), 64_000)
    eq("budget is null for Auto and Off", listOf(Reasoning.budgetFor(AUTO, 32_000), Reasoning.budgetFor(OFF, 32_000)), listOf(null, null))
    ok("budget is always below max_tokens with room for the answer", (6_144..200_000 step 997).all { m -> ReasoningLevel.entries.all { l -> Reasoning.budgetFor(l, m)?.let { it >= 1024 && it <= m - 4096 } ?: true } })
    eq("anthropic manual mode: level -> budget", a(HIGH, budget), Reasoning.AnthropicPlan("enabled", 17_600, null))
    eq("anthropic manual mode with efforts also sends effort", a(HIGH, model("claude-opus-4-5", "anthropic", ThinkingMode.BUDGET, true, setOf(LOW, MEDIUM, HIGH))), Reasoning.AnthropicPlan("enabled", 17_600, "high"))
    eq("anthropic manual mode with a tiny max_tokens sends nothing", a(HIGH, budget, 3000), Reasoning.AnthropicPlan.NONE)
    // retry ladder
    run {
        var p: Reasoning.AnthropicPlan? = Reasoning.AnthropicPlan("adaptive", null, "max"); val seen = ArrayList<String>()
        while (p != null) { seen += "${p.thinking}/${p.effort}"; p = Reasoning.lowerAnthropic(p) }
        eq("anthropic retry ladder", seen, listOf("adaptive/max", "adaptive/xhigh", "adaptive/high", "adaptive/null", "null/null"))
    }
    eq("anthropic retry ends at nothing", Reasoning.lowerAnthropic(Reasoning.AnthropicPlan.NONE), null)

    // ---- OpenAI Responses
    val gpt = model("gpt-5.5", "openai", reasoning = true)
    val gptUnknown = model("gpt-x", "openai")
    val plainModel = model("gpt-4o", "openai", reasoning = false)
    eq("responses auto with Show thinking asks for the summary only", Reasoning.responses(AUTO, gpt, true), Reasoning.ResponsesPlan(null, true))
    eq("responses auto without Show thinking sends nothing", Reasoning.responses(AUTO, gpt, false), Reasoning.ResponsesPlan(null, false))
    eq("responses auto on unknown reasoning sends nothing (as before)", Reasoning.responses(AUTO, gptUnknown, true), Reasoning.ResponsesPlan(null, false))
    eq("responses off", Reasoning.responses(OFF, gpt, true), Reasoning.ResponsesPlan("none", true))
    for ((l, w) in listOf(LOW to "low", MEDIUM to "medium", HIGH to "high", XHIGH to "xhigh", MAX to "max")) eq("responses ${l.id}", Reasoning.responses(l, gpt, true).effort, w)
    eq("responses level keeps summary off when Show thinking is off", Reasoning.responses(HIGH, gpt, false), Reasoning.ResponsesPlan("high", false))
    eq("responses level on a model of unknown reasoning is sent", Reasoning.responses(HIGH, gptUnknown, true), Reasoning.ResponsesPlan("high", false))
    eq("responses on a model that does not reason sends nothing", Reasoning.responses(HIGH, plainModel, true), Reasoning.ResponsesPlan(null, false))
    eq("responses retry max -> xhigh -> high -> none left", listOf(Reasoning.lowerResponses(Reasoning.ResponsesPlan("max", true)), Reasoning.lowerResponses(Reasoning.ResponsesPlan("xhigh", true)), Reasoning.lowerResponses(Reasoning.ResponsesPlan("high", true))).map { it?.effort }, listOf("xhigh", "high", null))
    eq("responses retry with no effort is over", Reasoning.lowerResponses(Reasoning.ResponsesPlan(null, true)), null)

    // ---- Chat Completions
    val orClaude = model("anthropic/claude-sonnet-5-5", "openrouter", reasoning = true)
    val orPlain = model("meta/llama", "openrouter", reasoning = false)
    val oai = model("gpt-5.5", "openai")
    val gem = model("gemini-2.5-flash", "google")
    val ds = model("deepseek-v4-flash", "custom")
    val dsOr = model("deepseek/deepseek-v4-flash", "openrouter")
    val local = model("qwen3-8b", "custom")
    fun c(l: ReasoningLevel, m: ModelInfo) = Reasoning.chat(l, m.providerId, m)
    eq("flavor openrouter", Reasoning.chatFlavor("openrouter", dsOr), ChatFlavor.OPENROUTER)
    eq("flavor cline", Reasoning.chatFlavor("cline", ds), ChatFlavor.OPENROUTER)
    eq("flavor deepseek by model id", Reasoning.chatFlavor("custom", ds), ChatFlavor.DEEPSEEK)
    eq("flavor deepseek through opencode", Reasoning.chatFlavor("opencode-go", model("deepseek-v4", "opencode-go")), ChatFlavor.DEEPSEEK)
    eq("flavor standard", Reasoning.chatFlavor("openai", oai), ChatFlavor.STANDARD)
    for (m in listOf(orClaude, orPlain, oai, gem, ds, dsOr, local)) eq("chat auto sends nothing: ${m.id}", c(AUTO, m), Reasoning.ChatPlan.none(Reasoning.chatFlavor(m.providerId, m)))
    eq("chat: a model that does not reason gets nothing", c(HIGH, orPlain), Reasoning.ChatPlan.none(ChatFlavor.OPENROUTER))
    eq("openrouter high", c(HIGH, orClaude), Reasoning.ChatPlan(ChatFlavor.OPENROUTER, "high", null))
    eq("openrouter off is effort none", c(OFF, orClaude), Reasoning.ChatPlan(ChatFlavor.OPENROUTER, "none", null))
    eq("openrouter xhigh", c(XHIGH, orClaude).effort, "xhigh")
    eq("openrouter max", c(MAX, orClaude).effort, "max")
    eq("openrouter on deepseek uses the reasoning object, not deepseek fields", c(HIGH, dsOr), Reasoning.ChatPlan(ChatFlavor.OPENROUTER, "high", null))
    eq("deepseek low", c(LOW, ds), Reasoning.ChatPlan(ChatFlavor.DEEPSEEK, "low", "enabled"))
    eq("deepseek high", c(HIGH, ds), Reasoning.ChatPlan(ChatFlavor.DEEPSEEK, "high", "enabled"))
    eq("deepseek xhigh is max", c(XHIGH, ds), Reasoning.ChatPlan(ChatFlavor.DEEPSEEK, "max", "enabled"))
    eq("deepseek max", c(MAX, ds), Reasoning.ChatPlan(ChatFlavor.DEEPSEEK, "max", "enabled"))
    eq("deepseek off switches thinking off and sends no effort", c(OFF, ds), Reasoning.ChatPlan(ChatFlavor.DEEPSEEK, null, "disabled"))
    eq("openai off", c(OFF, oai).effort, "none")
    eq("openai xhigh", c(XHIGH, oai).effort, "xhigh")
    eq("openai max", c(MAX, oai).effort, "max")
    eq("google compat has only low, medium, high: xhigh -> high", c(XHIGH, gem).effort, "high")
    eq("google compat max -> high", c(MAX, gem).effort, "high")
    eq("a local server gets high for max", c(MAX, local).effort, "high")
    eq("a local server gets medium", c(MEDIUM, local).effort, "medium")
    eq("standard flavor never sends a thinking switch", listOf(LOW, HIGH, MAX, OFF).map { c(it, local).thinking }.toSet(), setOf<String?>(null))
    run {
        var p: Reasoning.ChatPlan? = c(MAX, ds); val seen = ArrayList<String>()
        while (p != null) { seen += "${p.effort}/${p.thinking}"; p = Reasoning.lowerChat(p) }
        eq("deepseek retry ladder", seen, listOf("max/enabled", "xhigh/enabled", "high/enabled", "null/enabled", "null/null"))
    }
    run {
        var p: Reasoning.ChatPlan? = c(OFF, oai); val seen = ArrayList<String>()
        while (p != null) { seen += "${p.effort}"; p = Reasoning.lowerChat(p) }
        eq("openai off retry ladder", seen, listOf("none", "minimal", "low", "null"))
    }

    // ---- Gemini
    fun g(l: ReasoningLevel, id: String, reasoning: Boolean? = null) = Reasoning.gemini(l, model(id, "opencode", reasoning = reasoning))
    eq("gemini auto", g(AUTO, "gemini-3-pro"), Reasoning.GeminiPlan.NONE)
    eq("gemini 3 low", g(LOW, "gemini-3-pro-preview"), Reasoning.GeminiPlan("low", null))
    eq("gemini 3 medium", g(MEDIUM, "gemini-3-flash"), Reasoning.GeminiPlan("medium", null))
    eq("gemini 3 high", g(HIGH, "gemini-3-pro"), Reasoning.GeminiPlan("high", null))
    eq("gemini 3 max is high", g(MAX, "gemini-3-pro"), Reasoning.GeminiPlan("high", null))
    eq("gemini 3 flash off is minimal", g(OFF, "gemini-3-flash"), Reasoning.GeminiPlan("minimal", null))
    eq("gemini 3 pro off is low", g(OFF, "gemini-3-pro"), Reasoning.GeminiPlan("low", null))
    eq("gemini 2.5 flash off is budget 0", g(OFF, "gemini-2.5-flash"), Reasoning.GeminiPlan(null, 0))
    eq("gemini 2.5 low", g(LOW, "gemini-2.5-pro"), Reasoning.GeminiPlan(null, 1024))
    eq("gemini 2.5 medium", g(MEDIUM, "gemini-2.5-pro"), Reasoning.GeminiPlan(null, 8192))
    eq("gemini 2.5 high", g(HIGH, "gemini-2.5-flash"), Reasoning.GeminiPlan(null, 24_576))
    eq("gemini 2.5 flash max stops at 24,576", g(MAX, "gemini-2.5-flash"), Reasoning.GeminiPlan(null, 24_576))
    eq("gemini 2.5 pro max is 32,768", g(MAX, "gemini-2.5-pro"), Reasoning.GeminiPlan(null, 32_768))
    eq("gemini 2.0 has no control", g(HIGH, "gemini-2.0-flash"), Reasoning.GeminiPlan.NONE)
    eq("gemini that does not reason", g(HIGH, "gemini-3-pro", reasoning = false), Reasoning.GeminiPlan.NONE)
    ok("gemini never sends a level and a budget together", ReasoningLevel.entries.all { l -> listOf("gemini-3-pro", "gemini-3-flash", "gemini-2.5-pro", "gemini-2.5-flash").all { id -> val p = g(l, id); !(p.level != null && p.budget != null) } })
    eq("gemini retry goes to the model's default", Reasoning.lowerGemini(Reasoning.GeminiPlan("high", null)), Reasoning.GeminiPlan.NONE)
    eq("gemini retry ends", Reasoning.lowerGemini(Reasoning.GeminiPlan.NONE), null)

    // ---- what a refusal looks like
    ok("400 about effort", Reasoning.refusesReasoning(400, "HTTP 400 from api.openai.com: Unsupported value: 'none' is not supported with this model. Supported values are: 'low', 'medium' and 'high'. (invalid_request_error) [unsupported_value]"))
    ok("400 about thinking", Reasoning.refusesReasoning(400, "thinking.type: Input tag 'disabled' found using 'type' does not match any of the expected tags"))
    ok("422 unknown field", Reasoning.refusesReasoning(422, "Extra inputs are not permitted: reasoning_effort"))
    ok("400 output_config", Reasoning.refusesReasoning(400, "output_config.effort: value is not supported for this model"))
    ok("not a 400", !Reasoning.refusesReasoning(500, "Unsupported value reasoning_effort"))
    ok("no code", !Reasoning.refusesReasoning(null, "Unsupported value reasoning_effort"))
    ok("a bad key is not retried", !Reasoning.refusesReasoning(400, "Invalid API key provided"))
    ok("a long prompt is not retried", !Reasoning.refusesReasoning(400, "Invalid request: the prompt is too long for the context window"))
    ok("no credit is not retried", !Reasoning.refusesReasoning(400, "Your credit balance is too low (invalid_request_error)"))
    ok("a 429 is not retried", !Reasoning.refusesReasoning(429, "rate limit reached, reasoning effort"))
    ok("an empty message is not retried", !Reasoning.refusesReasoning(400, ""))

    // ---- the retry wrapper
    runBlocking {
        class Refused(msg: String) : Exception(msg)
        fun refused(t: Throwable) = t is Refused

        // refused twice, then works: the person gets the lines of the third try only
        run {
            var opens = 0; var lowered = 0
            val out = withReasoningFallback(
                open = { opens++; if (opens < 3) flow { throw Refused("try $opens") } else flow { emit("a"); emit("b") } },
                refused = ::refused,
                lower = { lowered++; true },
            ).toList()
            eq("fallback: lines of the working try", out, listOf("a", "b"))
            eq("fallback: opened three times", opens, 3)
            eq("fallback: asked for a gentler setting twice", lowered, 2)
        }
        // never refused: no lowering, no second open
        run {
            var opens = 0; var lowered = 0
            val out = withReasoningFallback({ opens++; flow { emit("x") } }, ::refused, { lowered++; true }).toList()
            eq("fallback: a good request is sent once", listOf(out, opens, lowered), listOf(listOf("x"), 1, 0))
        }
        // nothing gentler left: the FIRST refusal is thrown
        run {
            var opens = 0; var seen: Throwable? = null
            try {
                withReasoningFallback({ opens++; flow<String> { throw Refused("refusal $opens") } }, ::refused, { opens < 2 }).toList()
            } catch (e: Throwable) { seen = e }
            eq("fallback: the first refusal is what the person sees", seen?.message, "refusal 1")
            eq("fallback: stopped when nothing was left to lower", opens, 2)
        }
        // an error that is not a refusal goes straight through, no retry
        run {
            var opens = 0; var lowered = 0; var seen: Throwable? = null
            try {
                withReasoningFallback({ opens++; flow<String> { throw IllegalStateException("network") } }, ::refused, { lowered++; true }).toList()
            } catch (e: Throwable) { seen = e }
            eq("fallback: other errors are not retried", listOf(seen?.message, opens, lowered), listOf("network", 1, 0))
        }
        // a failure after data arrived is never retried (the reply would be duplicated)
        run {
            var opens = 0; val got = ArrayList<String>(); var seen: Throwable? = null
            try {
                withReasoningFallback({ opens++; flow { emit("partial"); throw Refused("late") } }, ::refused, { true }).collect { got += it }
            } catch (e: Throwable) { seen = e }
            eq("fallback: no retry after data started", listOf(got, seen?.message, opens), listOf(listOf("partial"), "late", 1))
        }
        // the consumer's own exception is not mistaken for a refusal
        run {
            var opens = 0; var seen: Throwable? = null
            try {
                withReasoningFallback({ opens++; flow { emit("a") } }, { true }, { true }).collect { throw Refused("consumer") }
            } catch (e: Throwable) { seen = e }
            eq("fallback: a consumer error passes through untouched", listOf(seen?.message, opens), listOf("consumer", 1))
        }
        // never loops forever, however long the caller keeps lowering
        run {
            var opens = 0; var seen: Throwable? = null
            try {
                withReasoningFallback({ opens++; flow<String> { throw Refused("r$opens") } }, ::refused, { true }).toList()
            } catch (e: Throwable) { seen = e }
            eq("fallback: capped at five opens", opens, 5)
            eq("fallback: capped, still the first refusal", seen?.message, "r1")
        }
    }

    // ---- the line under the picker
    ok("describe: no model", Reasoning.describe(HIGH, null, null, null).contains("Pick a model"))
    ok("describe: a non-reasoning model says so", Reasoning.describe(HIGH, orPlain, "openrouter", ApiFormat.OPENAI).contains("no effect"))
    ok("describe: Claude lists its levels", Reasoning.describe(HIGH, adaptive, "anthropic", ApiFormat.ANTHROPIC).let { it.contains("Low, Medium, High, Extra high, Max") })
    ok("describe: Claude without levels says to open the model list", Reasoning.describe(HIGH, adaptiveNoEfforts, "anthropic", ApiFormat.ANTHROPIC).contains("model list"))
    ok("describe: Claude reporting no effort levels", Reasoning.describe(HIGH, model("claude-y", "anthropic", ThinkingMode.ADAPTIVE, true, emptySet()), "anthropic", ApiFormat.ANTHROPIC).let { it.contains("no effort levels") && !it.contains("accepts: .") })
    ok("describe: Claude manual budget", Reasoning.describe(HIGH, budget, "anthropic", ApiFormat.ANTHROPIC).contains("tokens"))
    ok("describe: Claude without thinking", Reasoning.describe(HIGH, noThink, "anthropic", ApiFormat.ANTHROPIC).let { it.contains("no effect") || it.contains("no thinking") })
    ok("describe: unknown thinking is ignored", Reasoning.describe(HIGH, unknown, "opencode", ApiFormat.ANTHROPIC).contains("ignored"))
    ok("describe: responses", Reasoning.describe(HIGH, gpt, "openai", ApiFormat.RESPONSES).contains("effort"))
    ok("describe: gemini 3", Reasoning.describe(HIGH, model("gemini-3-pro", "opencode"), "opencode", ApiFormat.GOOGLE).contains("Gemini"))
    ok("describe: old gemini", Reasoning.describe(HIGH, model("gemini-2.0-flash", "opencode"), "opencode", ApiFormat.GOOGLE).contains("ignored"))
    ok("describe: openrouter", Reasoning.describe(HIGH, orClaude, "openrouter", ApiFormat.OPENAI).contains("OpenRouter"))
    ok("describe: deepseek", Reasoning.describe(HIGH, ds, "custom", ApiFormat.OPENAI).contains("DeepSeek"))
    ok("describe: standard", Reasoning.describe(HIGH, local, "custom", ApiFormat.OPENAI).contains("reasoning_effort"))
    ok("describe: Auto does not promise retries", !Reasoning.describe(AUTO, local, "custom", ApiFormat.OPENAI).contains("retried one step lower"))
    ok("describe: a level mentions the retry", Reasoning.describe(HIGH, local, "custom", ApiFormat.OPENAI).contains("retried one step lower"))
    ok("describe: demo", Reasoning.describe(HIGH, model("demo", "mock"), "mock", ApiFormat.MOCK).contains("demo"))

    if (failures > 0) { println("\n$failures FAILED"); System.exit(1) }
    println("ALL PASSED")
}
