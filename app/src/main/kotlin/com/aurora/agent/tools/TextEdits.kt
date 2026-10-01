package com.aurora.agent.tools

import org.json.JSONObject

/** Exact-text replacement used by edit_file and device_edit. */
internal object TextEdits {
    private fun JSONObject.need(key: String): String =
        (if (isNull(key)) null else optString(key)) ?: throw ToolError("Missing required argument \"$key\".")

    /** Applies either the single old_string/new_string pair or every entry of "edits", in order. */
    fun apply(old: String, a: JSONObject): String {
        val list = a.optJSONArray("edits")
        if (list == null || list.length() == 0) {
            return applyOne(old, a.need("old_string"), a.need("new_string"), a.optBoolean("replace_all", false), null)
        }
        var text = old
        for (i in 0 until list.length()) {
            val e = list.optJSONObject(i) ?: throw ToolError("edits[$i] is not an object.")
            text = applyOne(text, e.need("old_string"), e.need("new_string"), e.optBoolean("replace_all", false), i)
        }
        return text
    }

    private fun applyOne(text: String, find: String, replace: String, all: Boolean, index: Int?): String {
        val where = if (index != null) "edits[$index]: " else ""
        if (find.isEmpty()) throw ToolError("${where}old_string is empty. Write the whole file instead to create or replace it.")
        val count = countOccurrences(text, find)
        return when {
            count == 0 -> throw ToolError("${where}old_string was not found. Read the file again and copy the text exactly.")
            count > 1 && !all -> throw ToolError("${where}old_string matches $count places. Include more surrounding text, or set replace_all.")
            else -> text.replace(find, replace)
        }
    }

    private fun countOccurrences(text: String, find: String): Int {
        var count = 0
        var i = text.indexOf(find)
        while (i >= 0) {
            count++
            i = text.indexOf(find, i + find.length)
        }
        return count
    }
}
