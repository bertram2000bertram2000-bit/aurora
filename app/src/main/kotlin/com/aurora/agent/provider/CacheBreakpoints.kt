package com.aurora.agent.provider

/**
 * Where to put explicit prompt-cache breakpoints in a conversation, given each message's role ("system", "user",
 * "assistant", "tool"). Pure: the providers map the indices onto their own JSON, the host tests check the choice.
 */
object CacheBreakpoints {

    /**
     * Chat Completions shape (tool results are separate "tool" messages). Returns at most two indices, newest first:
     * the newest user/tool message, and the message the previous request ended with (the last user/tool message
     * before the newest assistant reply). The previous request wrote its cache at exactly that message, so the
     * new request reads everything up to it.
     */
    fun chat(roles: List<String?>): List<Int> {
        val out = ArrayList<Int>(2)
        var i = roles.size - 1
        fun isInput(r: String?) = r == "user" || r == "tool"
        while (i >= 0 && !isInput(roles[i])) i--
        if (i < 0) return out
        out += i
        // That turn's own run of tool/user messages, then the assistant reply before it.
        while (i >= 0 && isInput(roles[i])) i--
        while (i >= 0 && roles[i] == "assistant") i--
        if (i >= 0 && isInput(roles[i])) out += i
        return out
    }

    /** Anthropic shape (tool results are user turns): the newest [count] user turns, newest first. */
    fun anthropic(roles: List<String?>, count: Int = 3): List<Int> {
        val out = ArrayList<Int>(count)
        for (i in roles.size - 1 downTo 0) {
            if (roles[i] == "user") out += i
            if (out.size == count) break
        }
        return out
    }
}
