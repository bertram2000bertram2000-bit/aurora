package com.aurora.agent.provider

import com.aurora.agent.model.formatUsd
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.util.Locale

/** What a provider says about your account: credit left, spend, plan, key limits. */
data class AccountInfo(
    /** Label/value rows to show, in order. */
    val rows: List<Pair<String, String>>,
    /** Fraction of a spending limit used (0..1), for a progress bar; null when there's no limit. */
    val usedFraction: Double? = null,
    val note: String? = null,
    val error: String? = null,
    val fetchedAt: Long = System.currentTimeMillis(),
)

/**
 * Reads account usage and limits from providers that publish them (OpenRouter, Cline). Others only
 * report limits in response headers, which [RateLimits] captures with every request.
 */
object ProviderAccounts {

    fun supports(providerId: String): Boolean = providerId == "openrouter" || providerId == "cline"

    suspend fun fetch(providerId: String, baseUrl: String, apiKey: String?): AccountInfo {
        if (apiKey.isNullOrBlank()) return AccountInfo(emptyList(), error = "No API key saved.")
        val auth = mapOf("Authorization" to "Bearer $apiKey")
        return try {
            when (providerId) {
                "openrouter" -> openRouter(baseUrl.trimEnd('/'), auth)
                "cline" -> cline(baseUrl.trim().trimEnd('/').substringBefore("/api/v1"), auth)
                else -> AccountInfo(emptyList(), note = "This provider has no usage API; limits come from its responses.")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            AccountInfo(emptyList(), error = e.message)
        } catch (e: Exception) {
            AccountInfo(emptyList(), error = e.message ?: e.javaClass.simpleName)
        }
    }

    private fun usd(v: Double) = formatUsd(v)

    private suspend fun openRouter(base: String, auth: Map<String, String>): AccountInfo {
        val rows = ArrayList<Pair<String, String>>()
        var fraction: Double? = null
        val key = Http.getJson("$base/key", auth, retries = 1).optJSONObject("data") ?: JSONObject()
        val limit = key.optDouble("limit", Double.NaN).takeUnless { it.isNaN() }
        val used = key.optDouble("usage", Double.NaN).takeUnless { it.isNaN() }
        val remaining = key.optDouble("limit_remaining", Double.NaN).takeUnless { it.isNaN() }
        key.optString("label").takeIf { it.isNotBlank() && it != "null" }?.let { rows += "Key" to it }
        if (limit != null) {
            rows += "Key limit" to usd(limit) + (key.optString("limit_reset").takeIf { it.isNotBlank() && it != "null" }?.let { " per $it" } ?: "")
            remaining?.let { rows += "Left on key" to usd(it) }
            if (used != null && limit > 0) fraction = (used / limit).coerceIn(0.0, 1.0)
        }
        used?.let { rows += "Key spend (all time)" to usd(it) }
        listOf("usage_daily" to "Spend today", "usage_weekly" to "Spend this week", "usage_monthly" to "Spend this month").forEach { (f, label) ->
            key.optDouble(f, Double.NaN).takeUnless { it.isNaN() }?.let { rows += label to usd(it) }
        }
        if (key.optBoolean("is_free_tier", false)) rows += "Tier" to "Free (low daily request limit on free models)"
        key.optJSONObject("rate_limit")?.let { rl ->
            val n = rl.optInt("requests", 0)
            if (n > 0) rows += "Rate limit" to "$n requests / ${rl.optString("interval", "?")}"
        }
        runCatching {
            val c = Http.getJson("$base/credits", auth, retries = 0).optJSONObject("data")
            if (c != null) {
                val total = c.optDouble("total_credits", 0.0)
                val spent = c.optDouble("total_usage", 0.0)
                rows += "Credits left" to usd(total - spent)
                rows += "Credits bought" to usd(total)
                if (fraction == null && total > 0) fraction = (spent / total).coerceIn(0.0, 1.0)
            }
        }
        return AccountInfo(rows, usedFraction = fraction)
    }

    private suspend fun cline(root: String, auth: Map<String, String>): AccountInfo {
        fun body(o: JSONObject): JSONObject = o.optJSONObject("data") ?: o
        val rows = ArrayList<Pair<String, String>>()
        val me = body(Http.getJson("$root/api/v1/users/me", auth, retries = 1))
        val uid = me.optString("id")
        me.optString("email").takeIf { it.isNotBlank() }?.let { rows += "Account" to it }
        if (uid.isNotBlank()) {
            runCatching {
                val b = body(Http.getJson("$root/api/v1/users/$uid/balance", auth, retries = 0))
                // Cline reports the balance in cents.
                if (b.has("balance")) rows += "Credit balance" to usd(b.optDouble("balance", 0.0) / 100.0)
            }
        }
        runCatching {
            val p = body(Http.getJson("$root/api/v1/users/me/plan", auth, retries = 0))
            val plan = p.optJSONObject("plan")
            val name = plan?.optString("displayName")?.ifBlank { plan.optString("name") }
            if (!name.isNullOrBlank()) rows += "Plan" to name
            p.optString("currentPeriodEnd").takeIf { it.isNotBlank() && it != "null" }?.let { rows += "Renews" to it.take(10) }
        }
        return AccountInfo(
            rows,
            note = "ClinePass usage windows (5 h / week / month) are shown on the Cline dashboard.",
        )
    }

    internal fun pct(f: Double) = String.format(Locale.US, "%.0f%%", f * 100)
}
