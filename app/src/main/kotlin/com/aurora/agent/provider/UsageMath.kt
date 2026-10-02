package com.aurora.agent.provider

import java.util.Locale

/**
 * The number rules behind the Usage screen's provider cards, kept free of Android so they can be tested on a computer.
 *
 * Providers report a percent as 0..100 ("percent": 1 means one percent; OpenCode Go and ClinePass do). Guessing
 * "a value up to 1 is a fraction" turns a real 1% into a full bar, so a percent-named field is always divided by 100.
 * Only fields that say they are a fraction or ratio are taken as 0..1.
 */
object UsageMath {
    /** Keys whose value is a percent on a 0..100 scale. */
    val PERCENT_KEYS = listOf(
        "percent", "percentage", "usedPercent", "used_percent", "percentUsed", "percent_used",
        "usagePercent", "usage_percent", "pct", "utilization",
    )

    /** Keys whose value is already a fraction on a 0..1 scale. */
    val FRACTION_KEYS = listOf("fraction", "ratio", "usedFraction", "used_fraction")

    /** The used share of a window, 0..1, or null when nothing says. */
    fun fractionOf(percent: Double?, fraction: Double?, used: Double?, limit: Double?): Double? = when {
        percent != null -> percent / 100.0
        fraction != null -> fraction
        used != null && limit != null && limit > 0 -> used / limit
        else -> null
    }?.takeIf { !it.isNaN() }?.coerceIn(0.0, 1.0)

    /** Cline reports money as whole numbers of millionths of a US dollar: 500000 is $0.50. */
    fun clineBalanceUsd(raw: Double): Double = raw / 1_000_000.0

    /** "35%", and one decimal below 10% so a small use isn't shown as 0 or 100. */
    fun pct(f: Double): String {
        val p = f * 100
        return if (p > 0 && p < 10 && Math.abs(p - Math.rint(p)) > 0.05) String.format(Locale.US, "%.1f%%", p) else String.format(Locale.US, "%.0f%%", p)
    }

    /**
     * Dollars for one request at per-million-token prices. [uncached] is billed at [inputPerM], cache reads at
     * [cacheReadPerM], cache writes at [cacheWritePerM], output at [outputPerM].
     */
    fun estimateUsd(
        uncached: Int, cached: Int, cacheWrite: Int, output: Int,
        inputPerM: Double, outputPerM: Double, cacheReadPerM: Double, cacheWritePerM: Double,
    ): Double = (uncached * inputPerM + cached * cacheReadPerM + cacheWrite * cacheWritePerM + output * outputPerM) / 1_000_000.0

    /** True when a price pair is usable as a list price (a subscription model's own price is 0). */
    fun hasListPrice(inputPerM: Double?, outputPerM: Double?): Boolean =
        inputPerM != null && outputPerM != null && (inputPerM > 0.0 || outputPerM > 0.0)
}
