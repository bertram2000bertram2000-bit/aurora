import com.aurora.agent.service.DeviceState
import com.aurora.agent.service.Governor
import com.aurora.agent.service.GovernorPolicy
import com.aurora.agent.service.PerfMode
import com.aurora.agent.service.Tier
import java.util.concurrent.atomic.AtomicInteger

/*
 * The pacing rules (GovernorPolicy.kt): what the phone may be asked to do in each state, that the hard limits hold
 * in every mode, that unknown readings never throttle, and that the cached plan behaves.
 */

private var failures = 0
private fun ok(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("ok   $name") else { failures++; println("FAIL $name $detail") }
}

private val cool = DeviceState(cores = 8, thermal = 0, batteryPercent = 80, screenOn = true, load1 = 1.0)

fun main() {
    // The ordinary cases.
    GovernorPolicy.plan(cool, PerfMode.AUTO).let {
        ok("screen on, cool, charged: balanced", it.tier == Tier.BALANCED, it.tier.toString())
        ok("balanced leaves one core to the UI (6 of 8 jobs, cap 6)", it.jobs == 6, it.jobs.toString())
        ok("balanced is only slightly nice (+2), not +10", it.nice == 2 && it.threadPriority == 2)
        ok("balanced allows three commands at once", it.commandSlots == 3)
    }
    GovernorPolicy.plan(cool.copy(screenOn = false), PerfMode.AUTO).let {
        ok("screen off: burst", it.tier == Tier.BURST)
        ok("burst uses every core at normal priority", it.jobs == 8 && it.nice == 0 && it.threadPriority == 0)
        ok("burst allows four commands at once", it.commandSlots == 4)
    }
    GovernorPolicy.plan(cool.copy(thermal = 2), PerfMode.AUTO).let {
        ok("a warm phone is gentle", it.tier == Tier.GENTLE && it.reason.contains("warm"), it.reason)
        ok("gentle is nice +10, a third of the cores (min 2), two commands", it.nice == 10 && it.jobs == 2 && it.commandSlots == 2)
        ok("gentle thread priority is the background one", it.threadPriority == 10)
    }
    ok("battery saver is gentle", GovernorPolicy.plan(cool.copy(powerSave = true), PerfMode.AUTO).tier == Tier.GENTLE)
    ok("low memory is gentle", GovernorPolicy.plan(cool.copy(lowMemory = true), PerfMode.AUTO).tier == Tier.GENTLE)
    ok("a low battery (10%) not charging is gentle", GovernorPolicy.plan(cool.copy(batteryPercent = 10), PerfMode.AUTO).tier == Tier.GENTLE)
    ok("a low battery while charging is not", GovernorPolicy.plan(cool.copy(batteryPercent = 10, charging = true), PerfMode.AUTO).tier == Tier.BALANCED)
    ok("15% is not low", GovernorPolicy.plan(cool.copy(batteryPercent = 15), PerfMode.AUTO).tier == Tier.BALANCED)

    // The user's choice.
    ok("Max speed on a busy screen-on phone is burst", GovernorPolicy.plan(cool, PerfMode.MAX).tier == Tier.BURST)
    ok("Max speed overrides battery saver and a low battery", GovernorPolicy.plan(cool.copy(powerSave = true, batteryPercent = 10), PerfMode.MAX).tier == Tier.BURST)
    ok("Max speed overrides a warm phone", GovernorPolicy.plan(cool.copy(thermal = 2), PerfMode.MAX).tier == Tier.BURST)
    ok("Gentle stays gentle with the screen off", GovernorPolicy.plan(cool.copy(screenOn = false), PerfMode.GENTLE).tier == Tier.GENTLE)

    // Hard limits hold in every mode.
    for (mode in PerfMode.values()) {
        ok("a hot phone (severe) is always gentle, mode $mode", GovernorPolicy.plan(cool.copy(thermal = 3), mode).tier == Tier.GENTLE)
        ok("a critical phone is always gentle, mode $mode", GovernorPolicy.plan(cool.copy(thermal = 5), mode).tier == Tier.GENTLE)
        ok("an almost empty battery (3%) is always gentle, mode $mode", GovernorPolicy.plan(cool.copy(batteryPercent = 3), mode).tier == Tier.GENTLE)
        ok("an almost empty battery on the charger is not a hard limit, mode $mode", GovernorPolicy.plan(cool.copy(batteryPercent = 3, charging = true), mode).tier != Tier.GENTLE || mode == PerfMode.GENTLE)
    }

    // Unknown readings must not slow anything down.
    GovernorPolicy.plan(DeviceState(cores = 8), PerfMode.AUTO).let {
        ok("with nothing known the plan is the plain balanced one", it.tier == Tier.BALANCED, it.tier.toString() + " " + it.reason)
    }
    ok("unknown battery and thermal with the screen off is burst", GovernorPolicy.plan(DeviceState(cores = 8, screenOn = false), PerfMode.AUTO).tier == Tier.BURST)

    // An oversubscribed phone gets fewer workers, not more waiting.
    GovernorPolicy.plan(cool.copy(screenOn = false, load1 = 20.0), PerfMode.AUTO).let {
        ok("burst on a busy phone halves the width", it.jobs == 4 && it.reason.contains("busy"), "${it.jobs} ${it.reason}")
    }
    ok("gentle is not halved again", GovernorPolicy.plan(cool.copy(thermal = 2, load1 = 20.0), PerfMode.AUTO).jobs == 2)

    // Shape of the numbers for odd core counts.
    for (n in listOf(-3, 0, 1, 2, 3, 4, 6, 8, 12, 16)) for (mode in PerfMode.values()) for (screen in listOf(true, false)) for (hot in listOf(0, 3)) {
        val p = GovernorPolicy.plan(DeviceState(cores = n, thermal = hot, screenOn = screen), mode)
        val cores = maxOf(1, n)
        if (p.jobs < 1 || p.jobs > cores || p.nice !in 0..19 || p.commandSlots !in 1..GovernorPolicy.GATE_PERMITS || p.reason.isBlank()) {
            ok("sane plan for $n cores, $mode, screen=$screen, thermal=$hot", false, p.toString())
        }
    }
    ok("plans are sane for all core counts and modes", failures == 0)
    ok("a one-core phone never gets two workers", GovernorPolicy.plan(cool.copy(cores = 1), PerfMode.MAX).jobs == 1)

    // The command gate.
    ok("permits per command: 4 slots -> 3", GovernorPolicy.permitsFor(4) == 3)
    ok("3 slots -> 4", GovernorPolicy.permitsFor(3) == 4)
    ok("2 slots -> 6", GovernorPolicy.permitsFor(2) == 6)
    ok("1 slot -> all 12", GovernorPolicy.permitsFor(1) == 12)
    ok("0 or negative slots count as one", GovernorPolicy.permitsFor(0) == 12 && GovernorPolicy.permitsFor(-5) == 12)
    ok("a silly slot count still takes one permit", GovernorPolicy.permitsFor(1000) == 1)
    ok("slots x permits never exceeds the gate", (1..12).all { GovernorPolicy.permitsFor(it) * it <= GovernorPolicy.GATE_PERMITS })

    // The cache around the policy.
    run {
        val samples = AtomicInteger()
        var screen = true
        var mode = PerfMode.AUTO
        Governor.install({ samples.incrementAndGet(); cool.copy(screenOn = screen) }, { mode })
        val a = Governor.current()
        val b = Governor.current()
        ok("a plan is reused within its lifetime", samples.get() == 1 && a === b, samples.get().toString())
        screen = false
        ok("so a changed phone state is not seen yet", Governor.current().tier == Tier.BALANCED)
        Governor.invalidate()
        ok("invalidate() makes the next plan fresh", Governor.current().tier == Tier.BURST && samples.get() == 2)
        mode = PerfMode.GENTLE
        Governor.invalidate()
        ok("and picks up a changed mode", Governor.current().tier == Tier.GENTLE)
        val t0 = System.nanoTime()
        repeat(200_000) { Governor.current() }
        val per = (System.nanoTime() - t0) / 200_000.0
        ok("asking for the plan is cheap (under 2 microseconds)", per < 2_000.0, "%.0f ns".format(per))
        Governor.install({ throw IllegalStateException("sensor failed") }, { PerfMode.AUTO })
        ok("a failing sampler falls back to a usable plan", Governor.current().jobs >= 1)
        Governor.install({ cool }, { PerfMode.AUTO })
    }
    ok("PerfMode parsing", PerfMode.parse("MAX") == PerfMode.MAX && PerfMode.parse("GENTLE") == PerfMode.GENTLE && PerfMode.parse("AUTO") == PerfMode.AUTO && PerfMode.parse("nonsense") == PerfMode.AUTO && PerfMode.parse(null) == PerfMode.AUTO)

    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    if (failures != 0) System.exit(1)
}
