package com.aurora.agent.connectors

import org.json.JSONArray
import org.json.JSONObject

/** Where an action argument goes in the request. */
enum class Loc { PATH, QUERY, BODY, HEADER, RAW_BODY, WHOLE_BODY }

data class Param(
    val name: String,
    val description: String,
    val type: String = "string",
    val required: Boolean = false,
    val loc: Loc? = null,
    /** Header name for [Loc.HEADER]. */
    val header: String = "",
    /** PATH params keep their slashes (file paths) instead of being encoded as one segment. */
    val rawPath: Boolean = false,
    /** Sent base64-encoded (GitHub file contents). */
    val base64: Boolean = false,
    val default: String? = null,
)

/**
 * A named operation of a REST connector, shown in the tool list with its own permission like an
 * MCP tool. {name} in [path] is filled from PATH params; other arguments go to the query (GET,
 * DELETE) or the JSON body (POST, PUT, PATCH) unless their [Param.loc] says otherwise.
 */
data class RestAction(
    val name: String,
    val title: String,
    val method: String,
    val path: String,
    val description: String,
    val params: List<Param> = emptyList(),
    val kind: ActionKind? = null,
    val fixedQuery: Map<String, String> = emptyMap(),
    val fixedBody: JSONObject? = null,
    val headers: Map<String, String> = emptyMap(),
    /** Special body builders: "gmail" (RFC 2822 message from to/subject/body), "gmail_draft". */
    val compose: String? = null,
) {
    val actionKind: ActionKind get() = kind ?: when (method) {
        "GET", "HEAD" -> ActionKind.READ
        "DELETE" -> ActionKind.DELETE
        else -> ActionKind.WRITE
    }

    /** JSON Schema of the arguments, for connector_actions. */
    fun schema(): JSONObject {
        val props = JSONObject()
        val req = JSONArray()
        params.forEach { p ->
            val o = JSONObject().put("type", p.type).put("description", p.description)
            if (p.type == "array") o.put("items", JSONObject())
            p.default?.let { o.put("default", it) }
            props.put(p.name, o)
            if (p.required) req.put(p.name)
        }
        return JSONObject().put("type", "object").put("properties", props).put("required", req)
    }
}

/** A tool as the UI and connector_actions show it: an MCP tool, a REST action, or a raw request kind. */
data class ConnectorAction(
    val name: String,
    val title: String,
    val description: String,
    val kind: ActionKind,
    val schema: String,
)

/** The three raw-request pseudo actions every REST connector has. */
object RawRequest {
    const val READ = "request_read"
    const val WRITE = "request_write"
    const val DELETE = "request_delete"

    fun nameFor(kind: ActionKind) = when (kind) {
        ActionKind.READ -> READ
        ActionKind.WRITE -> WRITE
        ActionKind.DELETE -> DELETE
    }

    val actions = listOf(
        ConnectorAction(READ, "Any read request", "connector_request with GET, or a POST the connector marks as read-only (search, query).", ActionKind.READ, "{}"),
        ConnectorAction(WRITE, "Any write request", "connector_request with POST, PUT or PATCH: creates or changes data.", ActionKind.WRITE, "{}"),
        ConnectorAction(DELETE, "Any delete request", "connector_request with DELETE.", ActionKind.DELETE, "{}"),
    )
}

private fun p(name: String, description: String, type: String = "string", required: Boolean = false, loc: Loc? = null, default: String? = null) =
    Param(name, description, type, required, loc, default = default)

private fun path(name: String, description: String, raw: Boolean = false) = Param(name, description, required = true, loc = Loc.PATH, rawPath = raw)

private fun q(name: String, description: String, type: String = "string", required: Boolean = false, default: String? = null) =
    Param(name, description, type, required, Loc.QUERY, default = default)

private fun reason() = Param("reason", "Reason shown in the server's audit log.", loc = Loc.HEADER, header = "X-Audit-Log-Reason")

private fun body(vararg pairs: Pair<String, Any>): JSONObject = JSONObject().apply { pairs.forEach { (k, v) -> put(k, v) } }

/** Curated actions per connector id. Connectors without an entry use raw requests only. */
object RestActions {
    private val map: Map<String, List<RestAction>> by lazy {
        mapOf(
            "github" to github,
            "google-drive" to drive,
            "gmail" to gmail,
            "google-calendar" to calendar,
            "notion" to notion,
            "slack" to slack,
            "discord" to discord,
            "todoist" to todoist,
            "spotify" to spotify,
            "home-assistant" to homeAssistant,
            "telegram-bot" to telegram,
        )
    }

    fun forDef(defId: String): List<RestAction> = map[defId].orEmpty()

    private val github = listOf(
        RestAction("list_my_repos", "List my repositories", "GET", "/user/repos", "Your repositories, most recently updated first.",
            listOf(q("per_page", "Results per page (max 100).", "integer", default = "30"), q("page", "Page number.", "integer")), fixedQuery = mapOf("sort" to "updated")),
        RestAction("search_repositories", "Search repositories", "GET", "/search/repositories", "Search GitHub repositories.",
            listOf(q("q", "Search query, e.g. \"compose language:kotlin stars:>100\".", required = true), q("per_page", "Max results.", "integer"))),
        RestAction("search_code", "Search code", "GET", "/search/code", "Search code across GitHub.",
            listOf(q("q", "Query with qualifiers, e.g. \"fun main repo:owner/name\".", required = true), q("per_page", "Max results.", "integer"))),
        RestAction("get_file", "Get file or folder", "GET", "/repos/{owner}/{repo}/contents/{path}", "A file's raw text, or a folder listing.",
            listOf(path("owner", "Repository owner."), path("repo", "Repository name."), Param("path", "File or folder path; \"\" for the root.", required = true, loc = Loc.PATH, rawPath = true), q("ref", "Branch, tag or commit.")),
            headers = mapOf("Accept" to "application/vnd.github.raw+json")),
        RestAction("create_or_update_file", "Create or update file", "PUT", "/repos/{owner}/{repo}/contents/{path}", "Commit a file. For an existing file pass its current sha (from get_file without the raw header, or list).",
            listOf(path("owner", "Owner."), path("repo", "Repository."), Param("path", "File path.", required = true, loc = Loc.PATH, rawPath = true),
                p("message", "Commit message.", required = true), Param("content", "New file content as plain text.", required = true, loc = Loc.BODY, base64 = true),
                p("sha", "Current blob sha when updating."), p("branch", "Branch (default: the default branch)."))),
        RestAction("list_issues", "List issues", "GET", "/repos/{owner}/{repo}/issues", "Issues and pull requests of a repository.",
            listOf(path("owner", "Owner."), path("repo", "Repository."), q("state", "open, closed or all.", default = "open"), q("labels", "Comma-separated labels."), q("per_page", "Max results.", "integer"))),
        RestAction("get_issue", "Get issue", "GET", "/repos/{owner}/{repo}/issues/{number}", "One issue or pull request with its body.",
            listOf(path("owner", "Owner."), path("repo", "Repository."), path("number", "Issue number."))),
        RestAction("list_issue_comments", "List issue comments", "GET", "/repos/{owner}/{repo}/issues/{number}/comments", "Comments on an issue or PR.",
            listOf(path("owner", "Owner."), path("repo", "Repository."), path("number", "Issue number."))),
        RestAction("create_issue", "Create issue", "POST", "/repos/{owner}/{repo}/issues", "Open a new issue.",
            listOf(path("owner", "Owner."), path("repo", "Repository."), p("title", "Title.", required = true), p("body", "Markdown body."), p("labels", "Label names.", "array"), p("assignees", "Logins.", "array"))),
        RestAction("update_issue", "Update issue", "PATCH", "/repos/{owner}/{repo}/issues/{number}", "Edit title/body, close or reopen.",
            listOf(path("owner", "Owner."), path("repo", "Repository."), path("number", "Issue number."), p("title", "Title."), p("body", "Body."), p("state", "open or closed."), p("labels", "Labels.", "array"))),
        RestAction("comment_on_issue", "Comment on issue or PR", "POST", "/repos/{owner}/{repo}/issues/{number}/comments", "Add a comment.",
            listOf(path("owner", "Owner."), path("repo", "Repository."), path("number", "Issue or PR number."), p("body", "Markdown comment.", required = true))),
        RestAction("list_pull_requests", "List pull requests", "GET", "/repos/{owner}/{repo}/pulls", "Pull requests of a repository.",
            listOf(path("owner", "Owner."), path("repo", "Repository."), q("state", "open, closed or all.", default = "open"))),
        RestAction("get_pull_request_diff", "Get pull request diff", "GET", "/repos/{owner}/{repo}/pulls/{number}", "The PR's unified diff.",
            listOf(path("owner", "Owner."), path("repo", "Repository."), path("number", "PR number.")), headers = mapOf("Accept" to "application/vnd.github.diff")),
        RestAction("merge_pull_request", "Merge pull request", "PUT", "/repos/{owner}/{repo}/pulls/{number}/merge", "Merge a PR.",
            listOf(path("owner", "Owner."), path("repo", "Repository."), path("number", "PR number."), p("merge_method", "merge, squash or rebase."), p("commit_title", "Title of the merge commit."))),
        RestAction("list_workflow_runs", "List Actions runs", "GET", "/repos/{owner}/{repo}/actions/runs", "Recent GitHub Actions runs with status and conclusion.",
            listOf(path("owner", "Owner."), path("repo", "Repository."), q("branch", "Filter by branch."), q("per_page", "Max results.", "integer", default = "10"))),
        RestAction("rerun_workflow", "Re-run workflow", "POST", "/repos/{owner}/{repo}/actions/runs/{run_id}/rerun", "Re-run a workflow run.",
            listOf(path("owner", "Owner."), path("repo", "Repository."), path("run_id", "Run id."))),
    )

    private const val DRIVE_FIELDS = "files(id,name,mimeType,modifiedTime,size,parents,webViewLink),nextPageToken"

    private val drive = listOf(
        RestAction("search_files", "Search files", "GET", "/drive/v3/files", "Search Drive with a query, e.g. name contains 'report' and mimeType = 'application/pdf'.",
            listOf(q("q", "Drive query (add \"and trashed = false\").", required = true), q("pageSize", "Max results.", "integer", default = "30"), q("pageToken", "Next page token.")),
            fixedQuery = mapOf("fields" to DRIVE_FIELDS)),
        RestAction("list_recent_files", "List recent files", "GET", "/drive/v3/files", "Recently modified files.",
            listOf(q("pageSize", "Max results.", "integer", default = "20")),
            fixedQuery = mapOf("orderBy" to "modifiedTime desc", "q" to "trashed = false", "fields" to DRIVE_FIELDS)),
        RestAction("get_file_metadata", "Get file metadata", "GET", "/drive/v3/files/{fileId}", "All metadata of a file.",
            listOf(path("fileId", "File id.")), fixedQuery = mapOf("fields" to "*")),
        RestAction("read_file_content", "Read file content", "GET", "/drive/v3/files/{fileId}", "Download a regular (non-Google) file. Text comes back as text; binaries are saved to a file.",
            listOf(path("fileId", "File id.")), fixedQuery = mapOf("alt" to "media")),
        RestAction("export_google_doc", "Export Google Doc/Sheet/Slides", "GET", "/drive/v3/files/{fileId}/export", "Export a Google Docs file: text/plain for Docs, text/csv for Sheets, application/pdf for anything.",
            listOf(path("fileId", "File id."), q("mimeType", "Target type.", required = true, default = "text/plain"))),
        RestAction("get_file_permissions", "Get file permissions", "GET", "/drive/v3/files/{fileId}/permissions", "Who has access to a file.",
            listOf(path("fileId", "File id.")), fixedQuery = mapOf("fields" to "permissions(id,type,role,emailAddress,displayName)")),
        RestAction("create_file", "Create file or folder", "POST", "/drive/v3/files", "Create an empty file, Google Doc or folder (mimeType application/vnd.google-apps.folder / .document / .spreadsheet). Fill content with update_file_content.",
            listOf(p("name", "Name.", required = true), p("mimeType", "MIME type."), p("parents", "Parent folder ids.", "array"), p("description", "Description."))),
        RestAction("update_file_content", "Update file content", "PATCH", "/upload/drive/v3/files/{fileId}", "Replace a regular file's content with text.",
            listOf(path("fileId", "File id."), Param("content", "New content.", required = true, loc = Loc.RAW_BODY), Param("content_type", "MIME type of the content.", loc = Loc.HEADER, header = "Content-Type", default = "text/plain")),
            fixedQuery = mapOf("uploadType" to "media")),
        RestAction("copy_file", "Copy file", "POST", "/drive/v3/files/{fileId}/copy", "Copy a file.",
            listOf(path("fileId", "File id."), p("name", "Name of the copy."), p("parents", "Target folder ids.", "array"))),
        RestAction("update_file", "Update file", "PATCH", "/drive/v3/files/{fileId}", "Rename, describe or move a file.",
            listOf(path("fileId", "File id."), p("name", "New name."), p("description", "Description."), q("addParents", "Folder id to move into."), q("removeParents", "Folder id to remove from."))),
        RestAction("share_file", "Share file", "POST", "/drive/v3/files/{fileId}/permissions", "Give someone access.",
            listOf(path("fileId", "File id."), p("role", "reader, commenter or writer.", required = true), p("type", "user, group, domain or anyone.", required = true), p("emailAddress", "For user/group."))),
        RestAction("trash_file", "Trash file", "PATCH", "/drive/v3/files/{fileId}", "Move a file to the trash.",
            listOf(path("fileId", "File id.")), kind = ActionKind.DELETE, fixedBody = body("trashed" to true)),
    )

    private val gmail = listOf(
        RestAction("search_emails", "Search emails", "GET", "/users/me/messages", "Search with Gmail syntax (from:, subject:, newer_than:7d, is:unread…). Returns ids; read them with read_email.",
            listOf(q("q", "Gmail search query."), q("maxResults", "Max results.", "integer", default = "15"), q("pageToken", "Next page."))),
        RestAction("read_email", "Read email", "GET", "/users/me/messages/{id}", "One message with headers and body (base64url parts).",
            listOf(path("id", "Message id."), q("format", "full, metadata or minimal.", default = "full"))),
        RestAction("read_thread", "Read thread", "GET", "/users/me/threads/{id}", "A whole conversation.",
            listOf(path("id", "Thread id."), q("format", "full or metadata.", default = "full"))),
        RestAction("list_labels", "List labels", "GET", "/users/me/labels", "Labels and their ids."),
        RestAction("send_email", "Send email", "POST", "/users/me/messages/send", "Send a plain-text email (reply by passing thread_id and in_reply_to).",
            listOf(p("to", "Recipients, comma-separated.", required = true), p("subject", "Subject.", required = true), p("body", "Plain-text body.", required = true),
                p("cc", "Cc."), p("thread_id", "Thread to reply in."), p("in_reply_to", "Message-ID header of the mail you reply to.")),
            compose = "gmail"),
        RestAction("create_draft", "Create draft", "POST", "/users/me/drafts", "Save a draft without sending.",
            listOf(p("to", "Recipients.", required = true), p("subject", "Subject.", required = true), p("body", "Plain-text body.", required = true), p("cc", "Cc."), p("thread_id", "Thread."), p("in_reply_to", "Message-ID replied to.")),
            compose = "gmail_draft"),
        RestAction("modify_labels", "Label, archive or mark read", "POST", "/users/me/messages/{id}/modify", "Add/remove labels: remove UNREAD to mark read, remove INBOX to archive.",
            listOf(path("id", "Message id."), p("addLabelIds", "Labels to add.", "array"), p("removeLabelIds", "Labels to remove.", "array"))),
        RestAction("trash_email", "Trash email", "POST", "/users/me/messages/{id}/trash", "Move a message to the trash.",
            listOf(path("id", "Message id.")), kind = ActionKind.DELETE),
    )

    private val calendar = listOf(
        RestAction("list_calendars", "List calendars", "GET", "/users/me/calendarList", "Your calendars and their ids."),
        RestAction("list_events", "List events", "GET", "/calendars/{calendarId}/events", "Events in a time range, expanded and sorted.",
            listOf(Param("calendarId", "Calendar id, \"primary\" for the main one.", required = true, loc = Loc.PATH, default = "primary"),
                q("timeMin", "Start, RFC 3339 (2026-10-01T00:00:00+02:00)."), q("timeMax", "End, RFC 3339."), q("q", "Text search."), q("maxResults", "Max events.", "integer", default = "50")),
            fixedQuery = mapOf("singleEvents" to "true", "orderBy" to "startTime")),
        RestAction("create_event", "Create event", "POST", "/calendars/{calendarId}/events", "Add an event. start/end: {\"dateTime\": RFC 3339, \"timeZone\": \"Europe/Berlin\"} or {\"date\": \"2026-10-03\"} for all-day.",
            listOf(Param("calendarId", "Calendar id.", required = true, loc = Loc.PATH, default = "primary"), p("summary", "Title.", required = true),
                p("start", "Start object.", "object", required = true), p("end", "End object.", "object", required = true), p("description", "Notes."), p("location", "Place."),
                p("attendees", "[{\"email\":…}]", "array"), p("reminders", "{\"useDefault\":false,\"overrides\":[{\"method\":\"popup\",\"minutes\":30}]}", "object"))),
        RestAction("update_event", "Update event", "PATCH", "/calendars/{calendarId}/events/{eventId}", "Change fields of an event.",
            listOf(Param("calendarId", "Calendar id.", required = true, loc = Loc.PATH, default = "primary"), path("eventId", "Event id."), p("summary", "Title."),
                p("start", "Start object.", "object"), p("end", "End object.", "object"), p("description", "Notes."), p("location", "Place."))),
        RestAction("delete_event", "Delete event", "DELETE", "/calendars/{calendarId}/events/{eventId}", "Cancel and remove an event.",
            listOf(Param("calendarId", "Calendar id.", required = true, loc = Loc.PATH, default = "primary"), path("eventId", "Event id."))),
        RestAction("find_free_busy", "Check free/busy", "POST", "/freeBusy", "Busy times of calendars in a range.",
            listOf(p("timeMin", "Start.", required = true), p("timeMax", "End.", required = true), p("items", "[{\"id\":\"primary\"}]", "array", required = true)), kind = ActionKind.READ),
    )

    private val notion = listOf(
        RestAction("search", "Search", "POST", "/search", "Search pages and databases shared with the integration.",
            listOf(p("query", "Text to find."), p("filter", "{\"property\":\"object\",\"value\":\"page\"}", "object"), p("page_size", "Max results.", "integer")), kind = ActionKind.READ),
        RestAction("get_page", "Get page", "GET", "/pages/{page_id}", "A page's properties.", listOf(path("page_id", "Page id."))),
        RestAction("get_page_content", "Get page content", "GET", "/blocks/{block_id}/children", "The blocks (content) of a page or block.",
            listOf(path("block_id", "Page or block id."), q("page_size", "Max blocks.", "integer", default = "100"), q("start_cursor", "Next page cursor."))),
        RestAction("query_database", "Query database", "POST", "/databases/{database_id}/query", "Rows of a database with filters and sorts.",
            listOf(path("database_id", "Database id."), p("filter", "Notion filter object.", "object"), p("sorts", "Sort list.", "array"), p("page_size", "Max rows.", "integer")), kind = ActionKind.READ),
        RestAction("create_page", "Create page", "POST", "/pages", "New page under a page or a database row.",
            listOf(p("parent", "{\"page_id\":…} or {\"database_id\":…}", "object", required = true), p("properties", "Properties (title etc.).", "object", required = true), p("children", "Content blocks.", "array"))),
        RestAction("append_blocks", "Append content", "PATCH", "/blocks/{block_id}/children", "Add blocks to the end of a page.",
            listOf(path("block_id", "Page or block id."), p("children", "Blocks to add.", "array", required = true))),
        RestAction("update_page", "Update page", "PATCH", "/pages/{page_id}", "Change properties, or archive with archived: true.",
            listOf(path("page_id", "Page id."), p("properties", "Properties to change.", "object"), p("archived", "Archive the page.", "boolean"))),
    )

    private val slack = listOf(
        RestAction("list_channels", "List channels", "GET", "/conversations.list", "Channels the token can see.",
            listOf(q("types", "public_channel,private_channel,im,mpim", default = "public_channel,private_channel"), q("limit", "Max.", "integer", default = "200"), q("cursor", "Next cursor."))),
        RestAction("read_channel", "Read channel", "GET", "/conversations.history", "Recent messages of a channel.",
            listOf(q("channel", "Channel id.", required = true), q("limit", "Max messages.", "integer", default = "50"), q("oldest", "Unix ts lower bound."))),
        RestAction("read_thread", "Read thread", "GET", "/conversations.replies", "A message and its replies.",
            listOf(q("channel", "Channel id.", required = true), q("ts", "Parent message ts.", required = true))),
        RestAction("search_messages", "Search messages", "GET", "/search.messages", "Search all messages (needs a user token).",
            listOf(q("query", "Search query.", required = true), q("count", "Max results.", "integer", default = "20"))),
        RestAction("list_users", "List users", "GET", "/users.list", "People in the workspace.", listOf(q("limit", "Max.", "integer", default = "200"))),
        RestAction("post_message", "Post message", "POST", "/chat.postMessage", "Send a message or a thread reply.",
            listOf(p("channel", "Channel or user id.", required = true), p("text", "Message (mrkdwn).", required = true), p("thread_ts", "Reply in this thread."))),
        RestAction("add_reaction", "Add reaction", "POST", "/reactions.add", "React with an emoji.",
            listOf(p("channel", "Channel id.", required = true), p("timestamp", "Message ts.", required = true), p("name", "Emoji name without colons.", required = true))),
    )

    private val discord = listOf(
        RestAction("list_servers", "List servers", "GET", "/users/@me/guilds", "Servers the bot is in."),
        RestAction("list_channels", "List channels", "GET", "/guilds/{guild_id}/channels", "Channels of a server.", listOf(path("guild_id", "Server id."))),
        RestAction("read_messages", "Read messages", "GET", "/channels/{channel_id}/messages", "Recent messages of a channel, newest first.",
            listOf(path("channel_id", "Channel id."), q("limit", "1-100.", "integer", default = "50"), q("before", "Message id to page back from."))),
        RestAction("send_message", "Send message", "POST", "/channels/{channel_id}/messages", "Post a message (optionally as a reply).",
            listOf(path("channel_id", "Channel id."), p("content", "Text (up to 2000 chars).", required = true), p("message_reference", "{\"message_id\":…} to reply.", "object"))),
        RestAction("delete_message", "Delete message", "DELETE", "/channels/{channel_id}/messages/{message_id}", "Delete a message.",
            listOf(path("channel_id", "Channel id."), path("message_id", "Message id."), reason())),
        RestAction("get_member", "Get member", "GET", "/guilds/{guild_id}/members/{user_id}", "A member's roles, nickname and join date.",
            listOf(path("guild_id", "Server id."), path("user_id", "User id."))),
        RestAction("search_members", "Search members", "GET", "/guilds/{guild_id}/members/search", "Find members by name.",
            listOf(path("guild_id", "Server id."), q("query", "Name prefix.", required = true), q("limit", "Max.", "integer", default = "20"))),
        RestAction("timeout_member", "Timeout member", "PATCH", "/guilds/{guild_id}/members/{user_id}", "Time out a member until an ISO time (null removes the timeout).",
            listOf(path("guild_id", "Server id."), path("user_id", "User id."), p("communication_disabled_until", "ISO 8601 time, max 28 days ahead.", required = true), reason())),
        RestAction("kick_member", "Kick member", "DELETE", "/guilds/{guild_id}/members/{user_id}", "Remove a member from the server.",
            listOf(path("guild_id", "Server id."), path("user_id", "User id."), reason())),
        RestAction("ban_member", "Ban member", "PUT", "/guilds/{guild_id}/bans/{user_id}", "Ban a user, optionally deleting their recent messages.",
            listOf(path("guild_id", "Server id."), path("user_id", "User id."), p("delete_message_seconds", "Delete messages from the last N seconds (max 604800).", "integer"), reason()),
            kind = ActionKind.DELETE),
        RestAction("unban_member", "Unban member", "DELETE", "/guilds/{guild_id}/bans/{user_id}", "Lift a ban.",
            listOf(path("guild_id", "Server id."), path("user_id", "User id."), reason()), kind = ActionKind.WRITE),
        RestAction("audit_log", "Read audit log", "GET", "/guilds/{guild_id}/audit-logs", "Recent moderation and settings actions.",
            listOf(path("guild_id", "Server id."), q("limit", "1-100.", "integer", default = "50"), q("user_id", "Only actions by this user."), q("action_type", "Audit log event type number.", "integer"))),
    )

    private val todoist = listOf(
        RestAction("list_tasks", "List tasks", "GET", "/api/v1/tasks/filter", "Tasks matching a Todoist filter (today, overdue, #Project, @label, p1…).",
            listOf(q("query", "Filter query.", required = true, default = "today | overdue"))),
        RestAction("list_projects", "List projects", "GET", "/api/v1/projects", "Your projects."),
        RestAction("add_task", "Add task", "POST", "/api/v1/tasks", "Create a task with natural-language due date.",
            listOf(p("content", "Task text.", required = true), p("description", "Notes."), p("due_string", "e.g. \"tomorrow 9am\", \"every monday\"."), p("priority", "1 (normal) to 4 (urgent).", "integer"), p("project_id", "Project id."), p("labels", "Label names.", "array"))),
        RestAction("update_task", "Update task", "POST", "/api/v1/tasks/{task_id}", "Change text, due date or priority.",
            listOf(path("task_id", "Task id."), p("content", "Text."), p("due_string", "New due date."), p("priority", "1-4.", "integer"), p("description", "Notes."))),
        RestAction("complete_task", "Complete task", "POST", "/api/v1/tasks/{task_id}/close", "Mark a task done.", listOf(path("task_id", "Task id."))),
        RestAction("delete_task", "Delete task", "DELETE", "/api/v1/tasks/{task_id}", "Delete a task.", listOf(path("task_id", "Task id."))),
    )

    private val spotify = listOf(
        RestAction("now_playing", "Now playing", "GET", "/me/player", "Current playback: track, device, progress, shuffle."),
        RestAction("search", "Search music", "GET", "/search", "Search tracks, albums, artists or playlists.",
            listOf(q("q", "Query.", required = true), q("type", "track,album,artist,playlist", default = "track"), q("limit", "Max.", "integer", default = "10"))),
        RestAction("play", "Play", "PUT", "/me/player/play", "Resume, or play tracks/a context. Needs Premium and an active device.",
            listOf(p("uris", "Track URIs.", "array"), p("context_uri", "Album/playlist URI."), q("device_id", "Device id."))),
        RestAction("pause", "Pause", "PUT", "/me/player/pause", "Pause playback."),
        RestAction("next_track", "Next track", "POST", "/me/player/next", "Skip to the next track."),
        RestAction("add_to_queue", "Add to queue", "POST", "/me/player/queue", "Queue a track.", listOf(q("uri", "Track URI.", required = true))),
        RestAction("recently_played", "Recently played", "GET", "/me/player/recently-played", "Your last played tracks.", listOf(q("limit", "Max (50).", "integer", default = "20"))),
        RestAction("top_items", "Top artists or tracks", "GET", "/me/top/{type}", "Your top artists or tracks.",
            listOf(path("type", "artists or tracks."), q("time_range", "short_term, medium_term or long_term.", default = "medium_term"), q("limit", "Max.", "integer", default = "20"))),
        RestAction("my_playlists", "My playlists", "GET", "/me/playlists", "Your playlists.", listOf(q("limit", "Max.", "integer", default = "50"))),
        RestAction("create_playlist", "Create playlist", "POST", "/users/{user_id}/playlists", "Create a playlist in your account (your user id comes from GET /me).",
            listOf(path("user_id", "Your Spotify user id."), p("name", "Name.", required = true), p("description", "Description."), p("public", "Public?", "boolean"))),
        RestAction("add_to_playlist", "Add to playlist", "POST", "/playlists/{playlist_id}/tracks", "Add tracks to a playlist.",
            listOf(path("playlist_id", "Playlist id."), p("uris", "Track URIs.", "array", required = true))),
    )

    private val homeAssistant = listOf(
        RestAction("get_states", "Get all states", "GET", "/states", "Every entity with its state and attributes (large: filter what you need)."),
        RestAction("get_state", "Get entity state", "GET", "/states/{entity_id}", "One entity's state and attributes.", listOf(path("entity_id", "e.g. light.kitchen."))),
        RestAction("call_service", "Call service", "POST", "/services/{domain}/{service}", "Do something: light.turn_on, switch.toggle, climate.set_temperature, scene.turn_on, script.turn_on…",
            listOf(path("domain", "Service domain, e.g. light."), path("service", "Service, e.g. turn_on."), Param("data", "Service data, e.g. {\"entity_id\":\"light.kitchen\",\"brightness_pct\":60}.", "object", true, Loc.WHOLE_BODY))),
        RestAction("history", "History", "GET", "/history/period/{start}", "State changes since a time.",
            listOf(path("start", "ISO time, e.g. 2026-10-01T00:00:00+02:00."), q("filter_entity_id", "Entity ids, comma-separated.", required = true), q("end_time", "ISO end time."))),
        RestAction("render_template", "Render template", "POST", "/template", "Evaluate a Jinja template, e.g. \"{{ states.light | selectattr('state','eq','on') | map(attribute='entity_id') | list }}\".",
            listOf(p("template", "Template.", required = true)), kind = ActionKind.READ),
    )

    private val telegram = listOf(
        RestAction("get_updates", "Get updates", "GET", "/getUpdates", "Recent messages to the bot (shows chat ids).", listOf(q("offset", "Update id to start from.", "integer"))),
        RestAction("send_message", "Send message", "POST", "/sendMessage", "Send a text message.",
            listOf(p("chat_id", "Chat id or @channelname.", required = true), p("text", "Text.", required = true), p("parse_mode", "Markdown or HTML."))),
    )
}
