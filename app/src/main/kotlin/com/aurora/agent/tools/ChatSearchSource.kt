package com.aurora.agent.tools

import com.aurora.agent.session.SessionManager

/**
 * The app's chats for search_chats: the saved index for the list, open chats from memory (newest state, even
 * before the next save), the rest from their files. Loaded chats are kept as search documents in a small cache
 * shared by every chat, so the second search is fast: a chat is read again only when it was saved since.
 */
class StoreChatSource(private val mgr: SessionManager) : ChatSource {

    override fun refs(): List<ChatRef> {
        mgr.chatStore.loadIndex()
        return mgr.chatStore.index.value.map { s ->
            ChatRef(s.id, s.title, s.updatedAt, s.workspaceId, s.projectId, s.parentId, s.messageCount)
        }
    }

    override fun doc(ref: ChatRef): ChatDoc? {
        // An open chat: its live messages are newer than the file. Cheap to index, so not cached.
        mgr.session(ref.id)?.state?.value?.let { st ->
            if (st.messages.isNotEmpty()) {
                return ChatSearch.doc(ref.copy(parentId = st.parentChatId, messageCount = st.messages.size), st.messages)
            }
        }
        DocCache.get(ref.id, ref.updatedAt)?.let { return it }
        val loaded = mgr.chatStore.load(ref.id) ?: return null
        val doc = ChatSearch.doc(
            ref.copy(parentId = loaded.parentId ?: ref.parentId, messageCount = loaded.messages.size),
            loaded.messages,
        )
        DocCache.put(ref.id, ref.updatedAt, doc)
        return doc
    }

    override fun place(ref: ChatRef): String? {
        val parts = ArrayList<String>(2)
        ref.workspaceId?.let { id -> mgr.workspace(id)?.let { parts += "folder ${it.name}" } }
        ref.projectId?.let { id -> mgr.projectStore.get(id)?.let { parts += "project ${it.name}" } }
        return parts.joinToString(" · ").ifEmpty { null }
    }

    override fun workspaceIdFor(nameOrId: String): String? {
        val all = mgr.workspaceStore.state.value.workspaces
        return all.firstOrNull { it.id == nameOrId }?.id
            ?: all.firstOrNull { it.name.equals(nameOrId, ignoreCase = true) }?.id
            ?: all.firstOrNull { it.name.contains(nameOrId, ignoreCase = true) }?.id
    }

    override fun projectIdFor(nameOrId: String): String? {
        val all = mgr.projectStore.projects.value
        return all.firstOrNull { it.id == nameOrId }?.id
            ?: all.firstOrNull { it.name.equals(nameOrId, ignoreCase = true) }?.id
            ?: all.firstOrNull { it.name.contains(nameOrId, ignoreCase = true) }?.id
    }

    /** Search documents of saved chats, least recently used dropped first, about 6 million characters at most. */
    private object DocCache {
        private const val BUDGET = 6_000_000L
        private val map = LinkedHashMap<String, Pair<Long, ChatDoc>>(64, 0.75f, true)
        private var size = 0L

        @Synchronized
        fun get(id: String, updatedAt: Long): ChatDoc? {
            val e = map[id] ?: return null
            if (e.first != updatedAt) {
                map.remove(id)
                size -= e.second.size
                return null
            }
            return e.second
        }

        @Synchronized
        fun put(id: String, updatedAt: Long, doc: ChatDoc) {
            map.remove(id)?.let { size -= it.second.size }
            if (doc.size > BUDGET / 2) return
            map[id] = updatedAt to doc
            size += doc.size
            val it = map.entries.iterator()
            while (size > BUDGET && it.hasNext()) {
                val old = it.next()
                size -= old.value.second.size
                it.remove()
            }
        }
    }
}
