package com.aurora.agent.service

/** How hard the phone may be pushed right now. */
enum class Tier(val label: String) {
    /** Nobody is looking at the screen and the phone is cool: use everything. */
    BURST("burst"),
    /** The screen is on: fast, but leave the UI a clear lead. */
    BALANCED("balanced"),
    /** Hot, low battery, battery saver or low memory: protect the phone. */
    GENTLE("gentle"),
}

/** The user's choice in Settings → Performance. AUTO decides from the phone's state. */
enum class PerfMode {
    AUTO, MAX, GENTLE;

    companion object {
        fun parse(s: String?): PerfMode = values().firstOrNull { it.name == s } ?: AUTO
    }
}

/**
 * What the phone is doing right now, as plain values (so the policy can be tested on a computer).
 * -1 means "unknown"; unknown values never push the decision towards throttling.
 */
data class DeviceState(
    val cores: Int,
    /** PowerManager.THERMAL_STATUS_*: 0 none, 1 light, 2 moderate, 3 severe, 4 critical, 5 emergency, 6 shutdown. */
    val thermal: Int = -1,
    val powerSave: Boolean = false,
    val batteryPercent: Int = -1,
    val charging: Boolean = false,
    val screenOn: Boolean = true,
    val lowMemory: Boolean = false,
    /** The one-minute load average from /proc/loadavg. */
    val load1: Double = -1.0,
)

/** The pacing chosen for the next pieces of work. */
data class Plan(
    val tier: Tier,
    /** Parallel width for shell tools (make -j, OMP, rg, ...) and for file scans. */
    val jobs: Int,
    /** CPU niceness for shell commands (0 = normal). Children inherit it. */
    val nice: Int,
    /** android.os.Process thread priority for Aurora's own worker threads. 10 or more also moves a thread to the background cgroup. */
    val threadPriority: Int,
    /** How many foreground shell commands may run at once. */
    val commandSlots: Int,
    /** Why, in a few words (shown in the debug log and the performance probe). */
    val reason: String,
)

/**
 * The one place that decides how much of the phone Aurora may use.
 *
 * Why this exists: a fixed throttle ("always nice +10, two threads") makes every command slower on a busy phone
 * even when nobody needs the CPU for anything else, and a fixed "use everything" makes a hot phone hotter. The
 * work the user is waiting on should run as fast as the phone can safely go, and back off only for a reason.
 * Hard limits (very hot, nearly empty battery) apply in every mode, even "Max speed".
 */
object GovernorPolicy {
    const val THERMAL_MODERATE = 2
    const val THERMAL_SEVERE = 3

    fun plan(s: DeviceState, mode: PerfMode): Plan {
        val n = s.cores.coerceAtLeast(1)
        val hard = when {
            s.thermal >= THERMAL_SEVERE -> "the phone is hot"
            s.batteryPercent in 0..4 && !s.charging -> "the battery is almost empty"
            else -> null
        }
        val soft = when {
            s.thermal == THERMAL_MODERATE -> "the phone is warm"
            s.powerSave -> "battery saver is on"
            s.lowMemory -> "memory is low"
            s.batteryPercent in 5..14 && !s.charging -> "the battery is low"
            else -> null
        }
        val (tier, why) = when {
            hard != null -> Tier.GENTLE to hard
            mode == PerfMode.GENTLE -> Tier.GENTLE to "set to Gentle"
            mode == PerfMode.MAX -> Tier.BURST to "set to Max speed"
            soft != null -> Tier.GENTLE to soft
            !s.screenOn -> Tier.BURST to "the screen is off"
            else -> Tier.BALANCED to "the screen is on"
        }
        // Piling more workers onto a phone that is already oversubscribed only adds waiting.
        val busy = s.load1 > 2.0 * n
        val jobs = when (tier) {
            Tier.BURST -> n
            Tier.BALANCED -> (n - 1).coerceIn(2, 6)
            Tier.GENTLE -> maxOf(2, n / 3)
        }.let { if (busy && tier != Tier.GENTLE) maxOf(2, it / 2) else it }.coerceAtMost(n).coerceAtLeast(1)
        return when (tier) {
            Tier.BURST -> Plan(tier, jobs, 0, 0, 4, why + if (busy) " (busy)" else "")
            Tier.BALANCED -> Plan(tier, jobs, 2, 2, 3, why + if (busy) " (busy)" else "")
            Tier.GENTLE -> Plan(tier, jobs, 10, 10, 2, why)
        }
    }

    /** Total permits in the command gate; each command takes [permitsFor] of them, so [Plan.commandSlots] run at once. */
    const val GATE_PERMITS = 12

    fun permitsFor(slots: Int): Int = GATE_PERMITS / slots.coerceIn(1, GATE_PERMITS)
}

/**
 * Holds the current [Plan]. The Android side installs a sampler once at start-up; until then (and in tests) a
 * neutral "screen on" plan for this machine's core count is used. A plan is reused for a couple of seconds, so
 * asking for it is cheap enough to do per command or per search.
 */
object Governor {
    private const val TTL_NS = 2_000_000_000L

    @Volatile private var source: (() -> DeviceState)? = null
    @Volatile private var modeSource: () -> PerfMode = { PerfMode.AUTO }
    @Volatile private var cached: Plan? = null
    @Volatile private var cachedAt = 0L

    fun install(state: () -> DeviceState, mode: () -> PerfMode) {
        source = state
        modeSource = mode
        cached = null
    }

    /** Forget the cached plan, e.g. after the user changed the mode. */
    fun invalidate() { cached = null }

    fun current(): Plan {
        val now = System.nanoTime()
        val c = cached
        if (c != null && now - cachedAt < TTL_NS) return c
        val p = runCatching {
            val s = source?.invoke() ?: DeviceState(cores = Runtime.getRuntime().availableProcessors())
            GovernorPolicy.plan(s, modeSource())
        }.getOrElse { GovernorPolicy.plan(DeviceState(cores = Runtime.getRuntime().availableProcessors()), PerfMode.AUTO) }
        cachedAt = now
        cached = p
        return p
    }
}
