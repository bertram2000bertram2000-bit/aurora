package com.aurora.agent.tools

/** Only what FastSearch.kt needs of the real WorkspaceFs. */
class WorkspaceFs {
    companion object {
        val SKIP_DIRS = setOf(".git", "node_modules", "build", ".gradle", ".idea", ".aurora-trash")
    }
}
