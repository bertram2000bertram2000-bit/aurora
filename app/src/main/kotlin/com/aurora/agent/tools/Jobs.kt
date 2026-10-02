package com.aurora.agent.tools

import com.aurora.agent.model.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** What the user or the clock did to a running tool call. */
enum class ToolControl { STOP, BACKGROUND, TIMEOUT }

/** A tool call that keeps running while the agent does other things. */
class BgJob(
    val id: String,
    val toolId: String,
    val toolName: String,
    val summary: String,
    val startedAt: Long,
    val work: Deferred<ToolResult>,
) {
    @Volatile var result: ToolResult? = null
    @Volatile var stopped: Boolean = false

    /** Completed the moment the job is stopped, so whoever watches it need not wait for its cleanup. */
    val stopSignal = CompletableDeferred<Unit>()

    /** True while the job is neither finished nor stopped. */
    val running: Boolean get() = !stopped && !work.isCompleted

    /**
     * Stops the job. It shows as stopped at once; the work itself may still need a few seconds to end
     * what it started (a detached Termux command gets its stop signal and is cleaned up meanwhile).
     */
    fun stop() {
        stopped = true
        stopSignal.complete(Unit)
        work.cancel()
    }

    /** Waits up to [ms] for the job to finish or be stopped. */
    suspend fun waitEnd(ms: Long) {
        withTimeoutOrNull(ms) { select<Unit> { work.onJoin { }; stopSignal.onAwait { } } }
    }

    val state: String
        get() = when {
            stopped -> "stopped"
            result == null -> "running"
            result?.isError == true -> "failed"
            else -> "done"
        }
}

/** Background jobs of one chat. The agent reaches them through job_output, stop_job and list_jobs. */
class JobRegistry {
    private val jobs = ConcurrentHashMap<String, BgJob>()

    fun add(job: BgJob) {
        jobs[job.id] = job
    }

    fun get(id: String): BgJob? = jobs[id.trim()]

    fun all(): List<BgJob> = jobs.values.sortedBy { it.startedAt }

    fun stopAll() {
        jobs.values.forEach { j ->
            if (j.running) j.stop()
        }
    }
}
