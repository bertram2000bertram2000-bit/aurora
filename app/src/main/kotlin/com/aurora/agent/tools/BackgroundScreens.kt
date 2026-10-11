package com.aurora.agent.tools

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Collections
import java.util.WeakHashMap

/** One open background screen: what the agent opened and what runs on it. */
data class BgScreen(
    val id: Int,
    val width: Int,
    val height: Int,
    val dpi: Int,
    val label: String,
    val openedAt: Long,
    /** The app launched on it, if any (for health checks and logs). */
    val pkg: String? = null,
    /** When that app was launched (ms since epoch): logs and crashes are read from then on. */
    val launchedAt: Long? = null,
    /**
     * This phone's uiautomator ignores --display for this screen and answers with the main screen instead. Its text is
     * then never read again (it would be the user's own screen, and wrong); pictures and coordinates still work.
     */
    val textUnavailable: Boolean = false,
)

/** What the bridge measured on a background screen (see VirtualDisplayHost.stats). */
data class DisplayStats(
    val frames: Long,
    val fps: Double,
    val windowMs: Long,
    val lastFrameMsAgo: Long,
    /** Mean grey level 0-255, -1 when there is no picture yet. */
    val brightness: Int,
    /** Percent of the picture that changed since the previous measurement, -1 on the first. */
    val changedPercent: Int,
    /** Brightest minus darkest grey level: near 0 means one flat colour. */
    val contrast: Int,
    /** How much of the width and height has content (not near-black), in percent; -1 when unknown. */
    val contentWidthPercent: Int = -1,
    val contentHeightPercent: Int = -1,
) {
    /**
     * A portrait screen showing the app as a full-width band with black above and below: the app runs in landscape and is
     * letterboxed. (A dark game scene can look similar, so the caller checks twice before turning the screen.)
     */
    val looksLetterboxedLandscape: Boolean get() = contentWidthPercent >= 90 && contentHeightPercent in 1..62
    val blank: Boolean get() = brightness in 0..10 && contrast in 0..12
    val flat: Boolean get() = contrast in 0..6
}

/**
 * The background screens one phone backend has open, shared by every chat and by the chat screen's live preview. Before 1.19.0
 * this state lived in each chat's tool object, which is made anew for every run, so a screen opened in one turn was "not open"
 * in the next; and only one screen could exist.
 */
class BackgroundScreens {
    private val _open = MutableStateFlow<List<BgScreen>>(emptyList())
    val open: StateFlow<List<BgScreen>> = _open.asStateFlow()

    /** The force_resizable_activities value from before the first screen opened ("null" = unset); put back when the last closes. */
    @Volatile var savedResizable: String? = null

    fun get(id: Int): BgScreen? = _open.value.firstOrNull { it.id == id }

    fun add(s: BgScreen) = _open.update { list -> list.filterNot { it.id == s.id } + s }

    fun remove(id: Int) = _open.update { list -> list.filterNot { it.id == id } }

    fun clear() = _open.update { emptyList() }

    fun update(id: Int, f: (BgScreen) -> BgScreen) = _open.update { list -> list.map { if (it.id == id) f(it) else it } }

    /** Keeps only the screens the bridge still has (it forgets them all when it restarts). */
    fun retain(alive: Collection<Int>) = _open.update { list -> list.filter { it.id in alive } }

    /**
     * Closes screen [id] (every screen when null) and, when none is left, puts the resizable-activities setting back as it was.
     * Used by the live view's Close button; the tool's stop does the same with its own messages.
     */
    suspend fun close(backend: PhoneBackend, id: Int?) {
        runCatching { backend.displayStop(id) }
        if (id == null) clear() else remove(id)
        if (open.value.isEmpty()) {
            val old = savedResizable ?: return
            savedResizable = null
            runCatching {
                backend.system(
                    if (old == "null") "settings delete global force_resizable_activities"
                    else "settings put global force_resizable_activities ${old.filter { it.isDigit() }.ifEmpty { "0" }}",
                    10,
                )
            }
        }
    }

    companion object {
        const val MAX = 4
        private val byBackend: MutableMap<PhoneBackend, BackgroundScreens> = Collections.synchronizedMap(WeakHashMap())

        /** The registry of [backend]: one per backend, so the app shares one and every test backend starts empty. */
        fun of(backend: PhoneBackend): BackgroundScreens = synchronized(byBackend) { byBackend.getOrPut(backend) { BackgroundScreens() } }
    }
}

/** Random input for a fuzz playtest: reproducible from its seed, kept inside the screen's edges (2% margin). */
object Fuzz {
    fun events(seed: Long, count: Int, width: Int, height: Int, kinds: List<String>): List<String> {
        val rnd = kotlin.random.Random(seed)
        val mx = (width * 0.02).toInt().coerceAtLeast(1)
        val my = (height * 0.02).toInt().coerceAtLeast(1)
        fun x() = rnd.nextInt(mx, (width - mx).coerceAtLeast(mx + 1))
        fun y() = rnd.nextInt(my, (height - my).coerceAtLeast(my + 1))
        // Taps are the most useful, back presses the most disruptive (they can close the app): weight them that way.
        val weighted = kinds.flatMap { k -> List(when (k) { "tap" -> 6; "swipe" -> 3; "long" -> 1; else -> 1 }) { k } }
        return List(count) {
            when (weighted[rnd.nextInt(weighted.size)]) {
                "tap" -> ScreenScript.tap(x(), y())
                "swipe" -> ScreenScript.swipe(x(), y(), x(), y(), rnd.nextInt(80, 400))
                "long" -> ScreenScript.longPress(x(), y())
                else -> "input keyevent 4"
            }
        }
    }
}

/** Where the grid lines go. Pure, so the host tests check it. */
object GridMath {
    /** A round step that gives roughly 8 to 12 lines across the shorter side. */
    fun step(w: Int, h: Int): Int {
        val short = minOf(w, h).coerceAtLeast(1)
        return listOf(50, 100, 200, 250, 500, 1000).firstOrNull { short / it <= 12 } ?: 1000
    }

    /** Line positions from one step in up to (not on) the edge. */
    fun lines(size: Int, step: Int): List<Int> = (step until size step step).toList()
}
