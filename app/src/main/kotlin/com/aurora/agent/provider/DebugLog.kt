package com.aurora.agent.provider

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Everything needed to understand a failure after the fact: every model request with its URL,
 * status, timing, request ids, the provider's raw error, the request body that caused it, and
 * the app's own retry and tool decisions. Secrets never get in: keys are masked before logging.
 *
 * Kept in memory for the screen and appended to debug.log in the app's private storage (trimmed
 * to the newest entries), so it survives a crash or restart and can be exported.
 */
object DebugLog {

    enum class Level { INFO, WARN, ERROR }

    data class Entry(
        val id: Long,
        val time: Long,
        val level: Level,
        /** "http", "retry", "run", "tool", "termux"… */
        val kind: String,
        val title: String,
        /** Short facts shown as a table: status, duration, model, request id… */
        val fields: List<Pair<String, String>> = emptyList(),
        /** Long text: error body, request body, stack trace. */
        val details: String? = null,
    )

    private const val MAX_MEMORY = 400
    private const val MAX_FILE_BYTES = 4_000_000L
    private const val MAX_DETAILS = 400_000

    private val ids = AtomicLong(System.currentTimeMillis())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "aurora-debuglog").apply { isDaemon = true } }
    private val crashListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    @Volatile private var file: File? = null

    /** Callbacks that run synchronously when the app crashes, before the process ends. */
    fun onCrash(listener: () -> Unit) {
        crashListeners.add(listener)
    }

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    /** Called once with the app's files folder; loads what earlier runs logged. */
    fun init(dir: File) {
        if (file != null) return
        val f = File(dir, "debug.log")
        file = f
        io.execute {
            val loaded = runCatching {
                if (!f.exists()) emptyList() else f.readLines().takeLast(MAX_MEMORY).mapNotNull { parse(it) }
            }.getOrDefault(emptyList())
            if (loaded.isNotEmpty()) _entries.update { (loaded + it).takeLast(MAX_MEMORY) }
        }
    }

    /**
     * Logs app crashes before Android kills the process, so the next launch can show what happened.
     * Written synchronously, since the process is about to die.
     */
    fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            // Listener failures must never stop the crash entry or the previous handler.
            crashListeners.forEach { listener -> runCatching { listener() } }
            runCatching {
                val e = Entry(
                    id = ids.incrementAndGet(),
                    time = System.currentTimeMillis(),
                    level = Level.ERROR,
                    kind = "crash",
                    title = "App crashed: " + t.javaClass.simpleName + (t.message?.let { ": " + it.take(200) } ?: ""),
                    fields = listOf("thread" to thread.name),
                    details = redact(t.stackTraceToString().take(20_000)),
                )
                file?.appendText(toJson(e).toString() + "\n")
            }
            previous?.uncaughtException(thread, t)
        }
    }

    fun add(
        level: Level,
        kind: String,
        title: String,
        fields: List<Pair<String, String>> = emptyList(),
        details: String? = null,
    ): Entry {
        val e = Entry(
            id = ids.incrementAndGet(),
            time = System.currentTimeMillis(),
            level = level,
            kind = kind,
            title = title,
            fields = fields.map { (k, v) -> k to redact(v) },
            details = details?.let { redact(if (it.length > MAX_DETAILS) it.take(MAX_DETAILS) + "\n… (${it.length} chars total)" else it) },
        )
        _entries.update { (it + e).takeLast(MAX_MEMORY) }
        val f = file ?: return e
        io.execute {
            runCatching {
                f.appendText(toJson(e).toString() + "\n")
                if (f.length() > MAX_FILE_BYTES) {
                    val keep = f.readLines().takeLast(MAX_MEMORY)
                    f.writeText(keep.joinToString("\n", postfix = "\n"))
                }
            }
        }
        return e
    }

    fun info(kind: String, title: String, fields: List<Pair<String, String>> = emptyList(), details: String? = null) =
        add(Level.INFO, kind, title, fields, details)

    fun warn(kind: String, title: String, fields: List<Pair<String, String>> = emptyList(), details: String? = null) =
        add(Level.WARN, kind, title, fields, details)

    fun error(kind: String, title: String, fields: List<Pair<String, String>> = emptyList(), details: String? = null) =
        add(Level.ERROR, kind, title, fields, details)

    fun clear() {
        _entries.value = emptyList()
        val f = file ?: return
        io.execute { runCatching { f.writeText("") } }
    }

    /** Plain text of [list] for copying into a bug report. */
    fun format(list: List<Entry>): String = buildString {
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        list.forEach { e ->
            append("[").append(df.format(Date(e.time))).append("] ").append(e.level).append(" ")
                .append(e.kind).append(": ").append(e.title).append('\n')
            e.fields.forEach { (k, v) -> append("  ").append(k).append(": ").append(v).append('\n') }
            e.details?.let { append("  ---\n").append(it.prependIndent("  ")).append('\n') }
            append('\n')
        }
    }

    // ---------------------------------------------------------------- secrets

    private val BEARER = Regex("(?i)(bearer\\s+)[A-Za-z0-9._\\-]{8,}")
    private val KEY_PARAM = Regex("(?i)([?&](key|api_key|apikey|token)=)[^&\\s\"]+")
    private val KEY_FIELD = Regex("(?i)(\"(api[_-]?key|x-api-key|authorization|token)\"\\s*:\\s*\")[^\"]{6,}\"")
    private val SK = Regex("\\b(sk-[A-Za-z0-9_\\-]{6})[A-Za-z0-9_\\-]{10,}")

    /** Masks anything that looks like a credential. */
    fun redact(text: String): String = text
        .replace(BEARER) { it.groupValues[1] + "•••" }
        .replace(KEY_PARAM) { it.groupValues[1] + "•••" }
        .replace(KEY_FIELD) { it.groupValues[1] + "•••\"" }
        .replace(SK) { it.groupValues[1] + "•••" }

    // ---------------------------------------------------------------- persistence

    private fun toJson(e: Entry): JSONObject {
        val o = JSONObject()
            .put("id", e.id).put("t", e.time).put("l", e.level.name).put("k", e.kind).put("title", e.title)
        if (e.fields.isNotEmpty()) {
            val f = JSONObject()
            e.fields.forEach { (k, v) -> f.put(k, v) }
            o.put("f", f)
        }
        e.details?.let { o.put("d", it) }
        return o
    }

    private fun parse(line: String): Entry? = runCatching {
        val o = JSONObject(line)
        val f = o.optJSONObject("f")
        val fields = f?.keys()?.asSequence()?.map { it to f.optString(it) }?.toList().orEmpty()
        Entry(
            id = o.getLong("id"),
            time = o.getLong("t"),
            level = runCatching { Level.valueOf(o.getString("l")) }.getOrDefault(Level.INFO),
            kind = o.optString("k", "?"),
            title = o.optString("title", ""),
            fields = fields,
            details = if (o.has("d")) o.getString("d") else null,
        )
    }.getOrNull()
}
