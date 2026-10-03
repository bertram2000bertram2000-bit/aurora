package com.aurora.agent.provider

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach

/** How many gentler tries one request gets after the provider refuses a reasoning setting. */
internal const val REASONING_RETRIES = 4

/**
 * Streams [open]. When the request is refused before a single line arrived and [refused] says the refusal is about the reasoning
 * setting, [lower] is asked for a gentler setting (it changes the request, and returns false when nothing gentler is left) and the
 * request is sent again. If every try is refused, the first refusal is thrown, so the person sees the provider's real message.
 *
 * Only failures of [open] itself are caught: anything the consumer throws while handling lines goes straight through, and a failure
 * after data has started (a dropped connection, an error event) is never retried here, because the reply would be duplicated.
 */
internal fun withReasoningFallback(
    open: () -> Flow<String>,
    refused: (Throwable) -> Boolean,
    lower: () -> Boolean,
): Flow<String> = flow {
    var first: Throwable? = null
    var tries = 0
    while (true) {
        var any = false
        var failure: Throwable? = null
        open().onEach { any = true }.catch { e ->
            if (!any && refused(e)) failure = e else throw e
        }.collect { emit(it) }
        val f = failure ?: return@flow
        if (first == null) first = f
        tries++
        if (tries > REASONING_RETRIES || !lower()) throw first!!
    }
}
