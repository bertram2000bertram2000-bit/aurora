import com.aurora.agent.model.*
import com.aurora.agent.provider.UsageMath

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}
private fun near(a: Double?, b: Double) = a != null && Math.abs(a - b) < 1e-9

fun main() {
    // The reported bug: a weekly "percent": 1 (one percent) showed as a full bar.
    ok("percent 1 is 1%, not 100%", near(UsageMath.fractionOf(1.0, null, null, null), 0.01))
    ok("percent 0 is 0%", near(UsageMath.fractionOf(0.0, null, null, null), 0.0))
    ok("percent 0.5 is half a percent", near(UsageMath.fractionOf(0.5, null, null, null), 0.005))
    ok("percent 35 is 35%", near(UsageMath.fractionOf(35.0, null, null, null), 0.35))
    ok("percent 100 is full", near(UsageMath.fractionOf(100.0, null, null, null), 1.0))
    ok("percent above 100 is capped", near(UsageMath.fractionOf(130.0, null, null, null), 1.0))
    ok("fraction key stays 0..1", near(UsageMath.fractionOf(null, 0.42, null, null), 0.42))
    ok("used and limit", near(UsageMath.fractionOf(null, null, 3.0, 12.0), 0.25))
    ok("limit 0 gives nothing", UsageMath.fractionOf(null, null, 3.0, 0.0) == null)
    ok("nothing gives nothing", UsageMath.fractionOf(null, null, null, null) == null)
    ok("percent wins over used/limit", near(UsageMath.fractionOf(10.0, null, 5.0, 10.0), 0.10))
    ok("percent keys include usagePercent", "usagePercent" in UsageMath.PERCENT_KEYS && "percent" in UsageMath.PERCENT_KEYS)

    // The reported balance: raw 500000 is fifty cents.
    ok("cline 500000 is \$0.50", near(UsageMath.clineBalanceUsd(500000.0), 0.5))
    ok("cline 5000000 is \$5", near(UsageMath.clineBalanceUsd(5_000_000.0), 5.0))
    ok("cline 0 is 0", near(UsageMath.clineBalanceUsd(0.0), 0.0))

    ok("pct whole", UsageMath.pct(0.35) == "35%", UsageMath.pct(0.35))
    ok("pct zero", UsageMath.pct(0.0) == "0%", UsageMath.pct(0.0))
    ok("pct full", UsageMath.pct(1.0) == "100%", UsageMath.pct(1.0))
    ok("pct one percent", UsageMath.pct(0.01) == "1%", UsageMath.pct(0.01))
    ok("pct small keeps a decimal", UsageMath.pct(0.004) == "0.4%", UsageMath.pct(0.004))
    ok("pct 12.4 rounds", UsageMath.pct(0.124) == "12%", UsageMath.pct(0.124))
    // Shared cost formula
    ok("estimate: 1M uncached input at \$2 plus 1M output at \$8", near(UsageMath.estimateUsd(1_000_000, 0, 0, 1_000_000, 2.0, 8.0, 0.2, 2.5), 10.0))
    ok("estimate: cache read and write", near(UsageMath.estimateUsd(0, 1_000_000, 1_000_000, 0, 2.0, 8.0, 0.2, 2.5), 2.7))
    ok("list price known", UsageMath.hasListPrice(0.3, 1.2) && !UsageMath.hasListPrice(0.0, 0.0) && !UsageMath.hasListPrice(null, 1.0))

    // ClinePass: the request is free, but shows what the tokens would cost at list price
    val pass = ModelInfo(id = "cline-pass/glm-5.3", name = "GLM-5.3 · ClinePass", providerId = "cline", inputPerM = 0.0, outputPerM = 0.0,
        refInputPerM = 1.0, refOutputPerM = 4.0, refCacheReadPerM = 0.1)
    val raw = Usage(input = 1_000_000, cached = 800_000, cacheWrite = 0, output = 100_000)
    val priced = priceUsage(raw, pass, false)
    // 200k uncached x \$1 + 800k cached x \$0.1 + 100k out x \$4 = 0.2 + 0.08 + 0.4
    ok("clinepass shows API value", priced.subscription && priced.costEstimated && near(priced.cost, 0.68), priced.toString())
    val noRef = priceUsage(raw, pass.copy(refInputPerM = null, refOutputPerM = null), false)
    ok("clinepass without a list price stays 0", noRef.subscription && noRef.cost == 0.0 && !noRef.costEstimated, noRef.toString())
    val payg = ModelInfo(id = "x/y", name = "Y", providerId = "openrouter", inputPerM = 1.0, outputPerM = 4.0)
    val p2 = priceUsage(Usage(input = 1_000_000, cached = 0, cacheWrite = 0, output = 0), payg, false)
    ok("pay-per-token unchanged", !p2.subscription && p2.costEstimated && near(p2.cost, 1.0), p2.toString())
    val own = priceUsage(Usage(input = 10, cached = 0, cacheWrite = 0, output = 10, cost = 0.5), payg, false)
    ok("provider-reported cost wins", near(own.cost, 0.5) && !own.costEstimated)
    val carried = pass.copy(refInputPerM = null, refOutputPerM = null).withReferencePricesFrom(pass)
    ok("model takes list prices from the fresh list", carried.refInputPerM == 1.0 && carried.refOutputPerM == 4.0)
    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    if (failures > 0) System.exit(1)
}
