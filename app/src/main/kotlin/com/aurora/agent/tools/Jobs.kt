package com.aurora.agent.tools

import com.aurora.agent.model.ToolResult
import kotlinx.coroutines.Deferred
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
            if (j.result == null) {
                j.stopped = true
                j.work.cancel()
            }
        }
    }
}
