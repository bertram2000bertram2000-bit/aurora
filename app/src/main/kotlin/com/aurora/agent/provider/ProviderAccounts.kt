package com.aurora.agent.provider

import com.aurora.agent.connectors.Net
import com.aurora.agent.model.formatUsd
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A usage window of a subscription: "5-hour", "Weekly", "Monthly", with how much of it is used. */
data class UsageWindow(
    val label: String,
    /** 0..1, null when unknown. */
    val usedFraction: Double?,
    /** When the window resets, readable ("Thu 18:40", "in 2 h 10 min"). */
    val resets: String? = null,
    val detail: String? = null,
)

/** What a provider says about your account: credit left, spend, plan, key limits, usage windows. */
data class AccountInfo(
    /** Label/value rows to show, in order. */
    val rows: List<Pair<String, String>>,
    /** Fraction of a spending limit used (0..1), for a progress bar; null when there's no limit. */
    val usedFraction: Double? = null,
    val note: String? = null,
    val error: String? = null,
    val fetchedAt: Long = System.currentTimeMillis(),
    /** Subscription windows (OpenCode Go, ClinePass): each with its own bar. */
    val windows: List<UsageWindow> = emptyList(),
)

/**
 * Reads account usage and limits from every provider that publishes them: OpenRouter (key limits,
 * credits), OpenCode Go (5-hour / weekly / monthly windows), Cline (balance, plan, ClinePass
 * windows), DeepSeek and Moonshot balances behind a custom URL. Others only report limits in
 * response headers, which [RateLimits] captures with every request.
 */
object ProviderAccounts {

    private const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"

    fun supports(providerId: String, baseUrl: String = ""): Boolean =
        providerId in setOf("openrouter", "cline", "opencode-go", "opencode") || balanceHost(baseUrl) != null

    suspend fun fetch(providerId: String, baseUrl: String, apiKey: String?): AccountInfo {
        if (apiKey.isNullOrBlank()) return AccountInfo(emptyList(), error = "No API key saved.")
        val auth = mapOf("Authorization" to "Bearer $apiKey")
        return try {
            when {
                providerId == "openrouter" -> openRouter(baseUrl.trimEnd('/'), auth)
                providerId == "cline" -> cline(baseUrl.trim().trimEnd('/').substringBefore("/api/v1"), auth)
                providerId == "opencode-go" -> openCodeGo(baseUrl.trim().trimEnd('/'), auth)
                providerId == "opencode" -> openCodeZen(baseUrl.trim().trimEnd('/'), auth)
                balanceHost(baseUrl) == "deepseek" -> deepSeek(auth)
                balanceHost(baseUrl) == "moonshot" -> moonshot(baseUrl, auth)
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

    private fun balanceHost(baseUrl: String): String? {
        val h = baseUrl.lowercase()
        return when {
            h.contains("api.deepseek.com") -> "deepseek"
            h.contains("api.moonshot.") -> "moonshot"
            else -> null
        }
    }

    private fun usd(v: Double) = formatUsd(v)

    // ---------------------------------------------------------------- OpenRouter

    private suspend fun openRouter(base: String, auth: Map<String, String>): AccountInfo {
        val rows = ArrayList<Pair<String, String>>()
        val windows = ArrayList<UsageWindow>()
        var fraction: Double? = null
        val key = Http.getJson("$base/key", auth, retries = 1).optJSONObject("data") ?: JSONObject()
        val limit = key.optDouble("limit", Double.NaN).takeUnless { it.isNaN() }
        val used = key.optDouble("usage", Double.NaN).takeUnless { it.isNaN() }
        val remaining = key.optDouble("limit_remaining", Double.NaN).takeUnless { it.isNaN() }
        val reset = key.optString("limit_reset").takeIf { it.isNotBlank() && it != "null" }
        key.optString("label").takeIf { it.isNotBlank() && it != "null" }?.let { rows += "Key" to it }
        if (limit != null) {
            rows += "Key limit" to usd(limit) + (reset?.let { " per $it" } ?: "")
            remaining?.let { rows += "Left on key" to usd(it) }
            val spentInWindow = if (remaining != null) limit - remaining else used
            if (spentInWindow != null && limit > 0) {
                fraction = (spentInWindow / limit).coerceIn(0.0, 1.0)
                windows += UsageWindow(
                    "Key limit" + (reset?.let { " ($it)" } ?: ""), fraction,
                    resets = when (reset) {
                        "daily" -> "midnight UTC"
                        "weekly" -> "Monday 00:00 UTC"
                        "monthly" -> "the 1st, 00:00 UTC"
                        else -> null
                    },
                    detail = usd(spentInWindow) + " of " + usd(limit),
                )
            }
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
                if (total > 0) windows += UsageWindow("Credits used", (spent / total).coerceIn(0.0, 1.0), detail = usd(spent) + " of " + usd(total))
                if (fraction == null && total > 0) fraction = (spent / total).coerceIn(0.0, 1.0)
            }
        }
        return AccountInfo(rows, usedFraction = fraction, windows = windows)
    }

    // ---------------------------------------------------------------- OpenCode

    /** OpenCode Go: GET {base}/usage answers rolling (5 h), weekly and monthly windows. */
    private suspend fun openCodeGo(base: String, auth: Map<String, String>): AccountInfo {
        val url = (if (base.isBlank()) "https://opencode.ai/inference/go/v1" else base) + "/usage"
        // The endpoint rejects unusual user agents, so it gets a browser's.
        val r = Net.request("GET", url, auth + mapOf("Accept" to "application/json", "User-Agent" to BROWSER_UA), timeoutMs = 20_000, maxBytes = 512 * 1024)
        if (r.code !in 200..299) {
            throw ApiException(r.code, "OpenCode Go usage: HTTP ${r.code} " + Http.errorReason(r.text()).orEmpty().ifBlank { r.text().take(160) })
        }
        val json = runCatching { JSONObject(r.text()) }.getOrElse { throw ApiException(null, "OpenCode Go usage: unexpected answer.") }
        val windows = findWindows(json)
        val rows = ArrayList<Pair<String, String>>()
        (json.optJSONObject("usage") ?: json).optString("plan").takeIf { it.isNotBlank() }?.let { rows += "Plan" to it }
        return AccountInfo(
            rows,
            usedFraction = windows.firstOrNull()?.usedFraction,
            windows = windows,
            note = if (windows.isEmpty()) "OpenCode answered, but without usage windows: " + r.text().take(200) else null,
        )
    }

    /** OpenCode Zen is pay-as-you-go; its balance isn't public yet, so try the same usage route and say so if it's missing. */
    private suspend fun openCodeZen(base: String, auth: Map<String, String>): AccountInfo {
        val url = (if (base.isBlank()) "https://opencode.ai/inference/v1" else base) + "/usage"
        val r = runCatching {
            Net.request("GET", url, auth + mapOf("Accept" to "application/json", "User-Agent" to BROWSER_UA), timeoutMs = 15_000, maxBytes = 256 * 1024)
        }.getOrNull()
        if (r != null && r.code in 200..299) {
            val json = runCatching { JSONObject(r.text()) }.getOrNull()
            if (json != null) {
                val windows = findWindows(json)
                val rows = ArrayList<Pair<String, String>>()
                listOf("balance", "credits", "remaining").forEach { k ->
                    json.optDouble(k, Double.NaN).takeUnless { it.isNaN() }?.let { rows += k.replaceFirstChar { c -> c.uppercase() } to usd(it) }
                }
                if (windows.isNotEmpty() || rows.isNotEmpty()) return AccountInfo(rows, windows = windows)
            }
        }
        return AccountInfo(emptyList(), note = "OpenCode Zen doesn't publish its balance through the API; see opencode.ai/auth. Each request's cost is still tracked here.")
    }

    // ---------------------------------------------------------------- Cline

    private suspend fun cline(root: String, auth: Map<String, String>): AccountInfo {
        fun body(o: JSONObject): JSONObject = o.optJSONObject("data") ?: o
        val rows = ArrayList<Pair<String, String>>()
        val me = body(Http.getJson("$root/api/v1/users/me", auth, retries = 1))
        val uid = me.optString("id")
        me.optString("email").takeIf { it.isNotBlank() }?.let { rows += "Account" to it }
        if (uid.isNotBlank()) {
            runCatching {
                val b = body(Http.getJson("$root/api/v1/users/$uid/balance", auth, retries = 0))
                // Cline reports money in millionths of a dollar: 500000 is $0.50 (the dashboard shows it the same way).
                if (b.has("balance")) rows += "Credit balance" to usd(UsageMath.clineBalanceUsd(b.optDouble("balance", 0.0)))
            }
        }
        runCatching {
            val p = body(Http.getJson("$root/api/v1/users/me/plan", auth, retries = 0))
            val plan = p.optJSONObject("plan")
            val name = plan?.optString("displayName")?.ifBlank { plan.optString("name") }
            if (!name.isNullOrBlank()) rows += "Plan" to name
            p.optString("currentPeriodEnd").takeIf { it.isNotBlank() && it != "null" }?.let { rows += "Renews" to it.take(10) }
        }
        // ClinePass windows (5 h / week / month). Some accounts only answer this for app sign-ins.
        var windows: List<UsageWindow> = emptyList()
        var windowNote: String? = null
        try {
            val r = Net.request("GET", "$root/api/v1/users/me/plan/usage-limits", auth + ("Accept" to "application/json"), timeoutMs = 15_000, maxBytes = 256 * 1024)
            if (r.code in 200..299) {
                windows = runCatching { findWindows(JSONObject(r.text())) }.getOrDefault(emptyList())
            } else if (r.code == 401 || r.code == 403) {
                windowNote = "Cline only shares ClinePass usage windows with its own app sign-in, not API keys; see app.cline.bot."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            windowNote = null
        }
        return AccountInfo(rows, windows = windows, usedFraction = windows.firstOrNull()?.usedFraction, note = windowNote)
    }

    // ---------------------------------------------------------------- balances

    private suspend fun deepSeek(auth: Map<String, String>): AccountInfo {
        val o = Http.getJson("https://api.deepseek.com/user/balance", auth, retries = 1)
        val rows = ArrayList<Pair<String, String>>()
        rows += "Available" to if (o.optBoolean("is_available", true)) "yes" else "no (top up)"
        val infos = o.optJSONArray("balance_infos") ?: JSONArray()
        for (i in 0 until infos.length()) {
            val b = infos.optJSONObject(i) ?: continue
            val cur = b.optString("currency")
            rows += "Balance ($cur)" to b.optString("total_balance")
            b.optString("granted_balance").takeIf { it.isNotBlank() && it != "0.00" }?.let { rows += "Granted ($cur)" to it }
            b.optString("topped_up_balance").takeIf { it.isNotBlank() }?.let { rows += "Topped up ($cur)" to it }
        }
        return AccountInfo(rows)
    }

    private suspend fun moonshot(baseUrl: String, auth: Map<String, String>): AccountInfo {
        val root = baseUrl.trim().trimEnd('/').let { if (it.endsWith("/v1")) it else "$it/v1" }
        val d = Http.getJson("$root/users/me/balance", auth, retries = 1).let { it.optJSONObject("data") ?: it }
        val rows = ArrayList<Pair<String, String>>()
        listOf("available_balance" to "Available", "cash_balance" to "Cash", "voucher_balance" to "Vouchers").forEach { (k, label) ->
            d.optDouble(k, Double.NaN).takeUnless { it.isNaN() }?.let { rows += label to String.format(Locale.US, "%.2f", it) }
        }
        return AccountInfo(rows)
    }

    // ---------------------------------------------------------------- windows

    /**
     * Finds usage windows anywhere in a JSON answer: objects named like a window (rolling, five_hour,
     * session, daily, weekly, monthly…) or carrying a percent/used+limit with a reset time.
     */
    internal fun findWindows(root: JSONObject): List<UsageWindow> {
        val out = ArrayList<Pair<Int, UsageWindow>>()
        fun visit(name: String, v: Any?, depth: Int) {
            if (depth > 4) return
            when (v) {
                is JSONObject -> {
                    windowOf(name, v)?.let { out += order(name) to it }
                    v.keys().forEach { k -> visit(k, v.opt(k), depth + 1) }
                }
                is JSONArray -> for (i in 0 until v.length()) {
                    val o = v.optJSONObject(i) ?: continue
                    val n = o.optString("name").ifBlank { o.optString("window").ifBlank { o.optString("type").ifBlank { name } } }
                    visit(n, o, depth + 1)
                }
            }
        }
        visit("", root, 0)
        return out.sortedBy { it.first }.map { it.second }.distinctBy { it.label }
    }

    private fun windowOf(name: String, o: JSONObject): UsageWindow? {
        fun num(vararg keys: String): Double? = keys.firstNotNullOfOrNull { k ->
            if (o.has(k) && !o.isNull(k)) o.optDouble(k, Double.NaN).takeUnless { it.isNaN() } else null
        }
        val percent = num(*UsageMath.PERCENT_KEYS.toTypedArray())
        val ratio = num(*UsageMath.FRACTION_KEYS.toTypedArray())
        val used = num("used", "usage", "consumed", "spent", "usageDollars")
        val limit = num("limit", "max", "quota", "total", "limitDollars")
        val fraction = UsageMath.fractionOf(percent, ratio, used, limit)
        val resetRaw = listOf("resetsAt", "resetAt", "resets_at", "reset_at", "resetTime", "reset_time", "reset", "nextReset", "windowEnd", "endsAt")
            .firstNotNullOfOrNull { k -> if (o.has(k) && !o.isNull(k)) o.opt(k)?.toString()?.takeIf { it.isNotBlank() } else null }
        if (fraction == null && resetRaw == null) return null
        if (fraction == null && used == null) return null
        val label = labelFor(name.ifBlank { o.optString("name") })
        val detail = when {
            used != null && limit != null -> "${trim(used)} of ${trim(limit)}"
            else -> o.optString("status").takeIf { it.isNotBlank() && it != "null" }
        }
        return UsageWindow(label, fraction, resetRaw?.let { readableReset(it) }, detail)
    }

    private fun labelFor(name: String): String {
        val n = name.lowercase(Locale.ROOT).replace("_", "").replace("-", "")
        return when {
            n.contains("rolling") || n.contains("fivehour") || n.contains("5h") || n.contains("5hour") || n == "session" -> "5-hour window"
            n.contains("daily") || n == "day" -> "Daily"
            n.contains("weekly") || n == "week" -> "Weekly"
            n.contains("monthly") || n == "month" || n.contains("billing") -> "Monthly"
            n.isBlank() -> "Usage"
            else -> name.replace('_', ' ').replaceFirstChar { it.uppercase() }
        }
    }

    private fun order(name: String): Int = when (labelFor(name)) {
        "5-hour window" -> 0
        "Daily" -> 1
        "Weekly" -> 2
        "Monthly" -> 3
        else -> 4
    }

    private fun trim(d: Double): String = if (d == Math.floor(d)) d.toLong().toString() else String.format(Locale.US, "%.2f", d)

    /** ISO time or epoch (s or ms) to "in 2 h 5 min · Thu 18:40". */
    internal fun readableReset(raw: String): String {
        val ms: Long? = raw.toLongOrNull()?.let { if (it < 10_000_000_000L) it * 1000 else it }
            ?: raw.toDoubleOrNull()?.let { (if (it < 1e10) it * 1000 else it).toLong() }
            ?: parseIso(raw)
        if (ms == null) return raw
        val left = ms - System.currentTimeMillis()
        val clock = SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(Date(ms))
        if (left <= 0) return "now"
        val mins = left / 60_000
        val rel = when {
            mins < 60 -> "in $mins min"
            mins < 48 * 60 -> "in ${mins / 60} h ${mins % 60} min"
            else -> "in ${mins / (60 * 24)} days"
        }
        return "$rel · $clock"
    }

    private fun parseIso(s: String): Long? {
        val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd")
        for (p in patterns) {
            val f = SimpleDateFormat(p, Locale.US)
            if (p.endsWith("'Z'")) f.timeZone = TimeZone.getTimeZone("UTC")
            val d = runCatching { f.parse(s.replace(Regex("\\.(\\d{3})\\d+"), ".$1")) }.getOrNull()
            if (d != null) return d.time
        }
        return null
    }

    internal fun pct(f: Double) = UsageMath.pct(f)
}
