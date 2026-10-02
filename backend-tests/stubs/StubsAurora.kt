package com.aurora.agent.model

enum class PermissionMode(val label: String, val blurb: String) {
    READ_ONLY("Read-only", ""), ASK("Ask", ""), AUTO_EDIT("Auto-edit", ""), FULL_AUTO("Full auto", "")
}

data class DiffLine(val kind: Kind, val text: String) {
    enum class Kind { ADD, REMOVE, CONTEXT, GAP }
}
