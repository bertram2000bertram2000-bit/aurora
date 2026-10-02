package com.aurora.agent.safety

import java.util.concurrent.ConcurrentHashMap

/**
 * Whether the AI's "this command only reads" (read_only=true) is believed in a chat.
 *
 * read_only skips saving the working folder first, which is what makes a command on a big folder slow. It rests on the
 * AI being right, so Aurora checks it: the command is read before it runs, and after it runs whatever changed is looked
 * for. The first time a claim turns out wrong, it is not believed again in that chat: every command is saved first, as
 * if read_only had not been passed.
 *
 * Kept in memory, per chat: a chat's tools are rebuilt several times, and a new run of the app starts trusting again.
 */
object ReadOnlyTrust {
    private val strikes = ConcurrentHashMap<String, Int>()

    /** A read_only command of this chat was found to write. */
    fun strike(chatId: String) {
        if (chatId.isNotEmpty()) strikes.merge(chatId, 1, Int::plus)
    }

    fun distrusted(chatId: String): Boolean = chatId.isNotEmpty() && (strikes[chatId] ?: 0) >= 1

    fun forget(chatId: String) { strikes.remove(chatId) }

    /** For tests. */
    fun clear() = strikes.clear()
}
