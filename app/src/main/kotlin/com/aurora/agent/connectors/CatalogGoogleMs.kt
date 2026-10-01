package com.aurora.agent.connectors

import com.aurora.agent.connectors.Category.FILES
import com.aurora.agent.connectors.Category.GOOGLE
import com.aurora.agent.connectors.Category.MICROSOFT

internal val googleConnectors: List<ConnectorDef> = listOf(
    rest(
        id = "google-drive", name = "Google Drive", category = GOOGLE, icon = "Dr", color = 0xFF1FA463,
        baseUrl = "https://www.googleapis.com",
        tagline = "Find, read, upload and organize Drive files",
        description = "Search your Google Drive, read documents (Google Docs, Sheets and Slides export as text, CSV or PDF), " +
            "upload new files, and move, rename or share them. Needs the Google Drive API enabled in your Cloud project.",
        capabilities = listOf(
            "Search files by name, type, folder and content",
            "Read Docs as text and Sheets as CSV",
            "Upload and update files",
            "Move, rename, share and trash files",
        ),
        auths = listOf(google("drive")),
        test = "/drive/v3/about?fields=user",
        hint = "Drive v3. GET /drive/v3/files?q=name contains 'x' and trashed=false&fields=files(id,name,mimeType,modifiedTime,parents)&pageSize=50, " +
            "GET /drive/v3/files/{id}?alt=media (download; binary is saved to a file), " +
            "GET /drive/v3/files/{id}/export?mimeType=text/plain (Google Docs; text/csv for Sheets), " +
            "POST /upload/drive/v3/files?uploadType=media then PATCH /drive/v3/files/{id} {\"name\":…}, " +
            "PATCH /drive/v3/files/{id}?addParents=…&removeParents=…, POST /drive/v3/files/{id}/permissions.",
        docs = "https://developers.google.com/workspace/drive/api/reference/rest/v3",
    ),
    rest(
        id = "gmail", name = "Gmail", category = GOOGLE, icon = "Gm", color = 0xFFEA4335,
        baseUrl = "https://gmail.googleapis.com/gmail/v1",
        tagline = "Search, read, draft and send email",
        description = "Search your mailbox with Gmail search syntax, read threads, create drafts, send replies and manage labels. " +
            "Needs the Gmail API enabled in your Cloud project.",
        capabilities = listOf("Search and read emails and threads", "Draft and send emails", "Label, archive and mark as read"),
        auths = listOf(google("gmail.modify")),
        test = "/users/me/profile",
        hint = "GET /users/me/messages?q=from:x newer_than:7d&maxResults=20, /users/me/messages/{id}?format=full (body parts are base64url), " +
            "/users/me/threads/{id}, POST /users/me/drafts and /users/me/messages/send with {\"raw\": base64url(RFC 2822 message)}, " +
            "POST /users/me/messages/{id}/modify {\"removeLabelIds\":[\"UNREAD\"]}.",
        docs = "https://developers.google.com/workspace/gmail/api/reference/rest",
    ),
    rest(
        id = "google-calendar", name = "Google Calendar", category = GOOGLE, icon = "Ca", color = 0xFF4285F4,
        baseUrl = "https://www.googleapis.com/calendar/v3",
        tagline = "Events, availability and invitations",
        description = "Read your calendars and events, find free time, and create, move or cancel events. Needs the Google Calendar API enabled.",
        capabilities = listOf("List upcoming events", "Check free/busy time", "Create, update and delete events"),
        auths = listOf(google("calendar")),
        readPost = listOf("^/freeBusy$"),
        test = "/users/me/calendarList?maxResults=1",
        hint = "GET /users/me/calendarList, /calendars/primary/events?timeMin=2026-01-01T00:00:00Z&singleEvents=true&orderBy=startTime, " +
            "POST /calendars/primary/events {summary, start:{dateTime,timeZone}, end:{…}, attendees}, PATCH/DELETE /calendars/primary/events/{id}, POST /freeBusy.",
        docs = "https://developers.google.com/workspace/calendar/api/v3/reference",
    ),
    rest(
        id = "google-sheets", name = "Google Sheets", category = GOOGLE, icon = "Sh", color = 0xFF0F9D58,
        baseUrl = "https://sheets.googleapis.com/v4",
        tagline = "Read and write spreadsheet data",
        description = "Read ranges, append rows, update cells and create spreadsheets. Needs the Google Sheets API enabled.",
        capabilities = listOf("Read cell ranges", "Append and update rows", "Create spreadsheets and tabs"),
        auths = listOf(google("spreadsheets", "drive.readonly")),
        readPost = listOf("^/spreadsheets/[^/]+/values:batchGetByDataFilter$"),
        hint = "GET /spreadsheets/{id}?fields=sheets.properties, /spreadsheets/{id}/values/Sheet1!A1:F100, " +
            "POST /spreadsheets/{id}/values/Sheet1!A1:append?valueInputOption=USER_ENTERED {\"values\":[[…]]}, " +
            "PUT /spreadsheets/{id}/values/{range}?valueInputOption=USER_ENTERED, POST /spreadsheets/{id}:batchUpdate. Find sheets with Google Drive.",
        docs = "https://developers.google.com/workspace/sheets/api/reference/rest",
    ),
    rest(
        id = "google-docs", name = "Google Docs", category = GOOGLE, icon = "Do", color = 0xFF4285F4,
        baseUrl = "https://docs.googleapis.com/v1",
        tagline = "Read and edit documents",
        description = "Read a document's structure and text, create documents and insert or replace text. Needs the Google Docs API enabled.",
        capabilities = listOf("Read documents", "Create documents", "Insert, replace and format text"),
        auths = listOf(google("documents", "drive.readonly")),
        hint = "GET /documents/{id}, POST /documents {\"title\":…}, POST /documents/{id}:batchUpdate {\"requests\":[{\"insertText\":{\"location\":{\"index\":1},\"text\":…}}]}. " +
            "For plain text, exporting via Google Drive is simpler.",
        docs = "https://developers.google.com/workspace/docs/api/reference/rest",
    ),
    rest(
        id = "google-slides", name = "Google Slides", category = GOOGLE, icon = "Sl", color = 0xFFF4B400,
        baseUrl = "https://slides.googleapis.com/v1",
        tagline = "Read and build presentations",
        description = "Read slide text and create or edit presentations. Needs the Google Slides API enabled.",
        capabilities = listOf("Read slides and speaker notes", "Create presentations", "Add slides, text and images"),
        auths = listOf(google("presentations", "drive.readonly")),
        hint = "GET /presentations/{id}, POST /presentations, POST /presentations/{id}:batchUpdate with createSlide / insertText requests.",
        docs = "https://developers.google.com/workspace/slides/api/reference/rest",
    ),
    rest(
        id = "google-tasks", name = "Google Tasks", category = GOOGLE, icon = "Tk", color = 0xFF1A73E8,
        baseUrl = "https://tasks.googleapis.com/tasks/v1",
        tagline = "Your Google task lists",
        description = "Read and manage Google Tasks: lists, tasks, due dates and completion. Needs the Google Tasks API enabled.",
        capabilities = listOf("List task lists and tasks", "Add tasks with due dates", "Complete and delete tasks"),
        auths = listOf(google("tasks")),
        test = "/users/@me/lists",
        hint = "GET /users/@me/lists, /lists/{list}/tasks?showCompleted=false, POST /lists/{list}/tasks {title, notes, due}, PATCH /lists/{list}/tasks/{id} {\"status\":\"completed\"}.",
        docs = "https://developers.google.com/workspace/tasks/reference/rest",
    ),
    rest(
        id = "google-contacts", name = "Google Contacts", category = GOOGLE, icon = "Ct", color = 0xFF1A73E8,
        baseUrl = "https://people.googleapis.com/v1",
        tagline = "Look up and edit contacts",
        description = "Search your Google contacts, read their details and add or update contacts. Needs the People API enabled.",
        capabilities = listOf("Search contacts", "Read phone numbers, emails and addresses", "Create and update contacts"),
        auths = listOf(google("contacts")),
        test = "/people/me?personFields=names",
        hint = "GET /people:searchContacts?query=…&readMask=names,emailAddresses,phoneNumbers, /people/me/connections?personFields=names,emailAddresses, POST /people:createContact.",
        docs = "https://developers.google.com/people/api/rest",
    ),
    rest(
        id = "youtube", name = "YouTube", category = GOOGLE, icon = "YT", color = 0xFFFF0000,
        baseUrl = "https://www.googleapis.com/youtube/v3",
        tagline = "Search videos, channels and playlists",
        description = "Search YouTube, read video and channel details, comments and playlists. Signing in also lets Aurora manage your playlists. Needs the YouTube Data API v3 enabled.",
        capabilities = listOf("Search videos and channels", "Read video stats and comments", "Manage your playlists (signed in)"),
        auths = listOf(
            google("youtube"),
            queryKey("key", setup = "Google Cloud Console → Credentials → Create credentials → API key (enable YouTube Data API v3). Read-only access to public data.", label = "API key (public data only)"),
        ),
        test = "/videos?part=snippet&chart=mostPopular&maxResults=1",
        hint = "GET /search?part=snippet&q=…&type=video&maxResults=10, /videos?part=snippet,statistics,contentDetails&id=…, /commentThreads?part=snippet&videoId=…, /playlists?part=snippet&mine=true.",
        docs = "https://developers.google.com/youtube/v3/docs",
    ),
    rest(
        id = "google-forms", name = "Google Forms", category = GOOGLE, icon = "Fo", color = 0xFF7248B9,
        baseUrl = "https://forms.googleapis.com/v1",
        tagline = "Forms and their responses",
        description = "Read form questions and collected responses, and create new forms. Needs the Google Forms API enabled.",
        capabilities = listOf("Read responses", "Read and edit questions", "Create forms"),
        auths = listOf(google("forms.body", "forms.responses.readonly")),
        hint = "GET /forms/{id}, /forms/{id}/responses, POST /forms {\"info\":{\"title\":…}}, POST /forms/{id}:batchUpdate.",
        docs = "https://developers.google.com/workspace/forms/api/reference/rest",
    ),
    rest(
        id = "google-analytics", name = "Google Analytics", category = GOOGLE, icon = "GA", color = 0xFFE37400,
        baseUrl = "https://analyticsdata.googleapis.com/v1beta",
        tagline = "GA4 reports: users, sessions, pages",
        description = "Run GA4 reports: visitors, sessions, top pages, sources and conversions over any date range. Needs the Google Analytics Data API enabled.",
        capabilities = listOf("Run reports with dimensions and metrics", "Realtime active users"),
        auths = listOf(google("analytics.readonly")),
        readPost = listOf("^/properties/[^/]+:(runReport|runRealtimeReport|batchRunReports|runPivotReport)$"),
        hint = "POST /properties/{propertyId}:runReport {\"dateRanges\":[{\"startDate\":\"7daysAgo\",\"endDate\":\"today\"}],\"dimensions\":[{\"name\":\"pagePath\"}],\"metrics\":[{\"name\":\"screenPageViews\"}]}. " +
            "Property ids: absolute URLs on analyticsadmin.googleapis.com/v1beta/accountSummaries are allowed.",
        extraHosts = listOf("analyticsadmin.googleapis.com"),
        docs = "https://developers.google.com/analytics/devguides/reporting/data/v1",
    ),
    rest(
        id = "search-console", name = "Google Search Console", category = GOOGLE, icon = "SC", color = 0xFF458CF5,
        baseUrl = "https://searchconsole.googleapis.com",
        tagline = "Search clicks, queries and indexing",
        description = "See how your sites perform in Google Search: queries, clicks, impressions, positions and URL inspection. Needs the Search Console API enabled.",
        capabilities = listOf("Query search analytics", "Inspect URLs", "List sites and sitemaps"),
        auths = listOf(google("webmasters.readonly")),
        readPost = listOf("^/webmasters/v3/sites/.+/searchAnalytics/query$", "^/v1/urlInspection/index:inspect$"),
        hint = "GET /webmasters/v3/sites, POST /webmasters/v3/sites/{urlencoded site}/searchAnalytics/query {startDate,endDate,dimensions:[\"query\"]}.",
        docs = "https://developers.google.com/webmaster-tools/v1/api_reference_index",
    ),
    rest(
        id = "bigquery", name = "BigQuery", category = GOOGLE, icon = "BQ", color = 0xFF669DF6,
        baseUrl = "https://bigquery.googleapis.com/bigquery/v2",
        tagline = "Run SQL on your datasets",
        description = "List datasets and tables and run SQL queries in BigQuery. Needs the BigQuery API enabled.",
        capabilities = listOf("List datasets and tables", "Run SQL queries", "Read table schemas"),
        auths = listOf(google("bigquery")),
        hint = "GET /projects/{p}/datasets, /projects/{p}/datasets/{d}/tables, POST /projects/{p}/queries {\"query\":\"SELECT …\",\"useLegacySql\":false}. " +
            "Queries change nothing unless they're DML/DDL, but POST always asks unless you allow writes.",
        docs = "https://cloud.google.com/bigquery/docs/reference/rest",
    ),
)

internal val microsoftConnectors: List<ConnectorDef> = listOf(
    rest(
        id = "onedrive", name = "OneDrive", category = MICROSOFT, icon = "OD", color = 0xFF0078D4,
        baseUrl = "https://graph.microsoft.com/v1.0",
        tagline = "Files in OneDrive and SharePoint",
        description = "Search and read your OneDrive files, upload new ones, and move, rename or share them, via Microsoft Graph.",
        capabilities = listOf("Search and list files", "Download and read files", "Upload, move and share files"),
        auths = listOf(microsoft("Files.ReadWrite.All")),
        test = "/me/drive",
        hint = "GET /me/drive/root/children, /me/drive/root:/{path}:/children, /me/drive/root/search(q='…'), " +
            "/me/drive/items/{id}/content (download), PUT /me/drive/root:/{path}:/content (upload ≤4 MB), PATCH /me/drive/items/{id}.",
        extraHosts = listOf("*.sharepoint.com", "*.1drv.com", "*.livefilestore.com"),
        docs = "https://learn.microsoft.com/graph/api/resources/onedrive",
    ),
    rest(
        id = "outlook-mail", name = "Outlook Mail", category = MICROSOFT, icon = "Ol", color = 0xFF0F6CBD,
        baseUrl = "https://graph.microsoft.com/v1.0",
        tagline = "Outlook and Microsoft 365 email",
        description = "Search and read your Outlook mail, reply, send and organize messages into folders.",
        capabilities = listOf("Search and read messages", "Draft, reply and send", "Move and flag messages"),
        auths = listOf(microsoft("Mail.ReadWrite", "Mail.Send")),
        test = "/me/mailFolders/inbox",
        hint = "GET /me/messages?\$search=\"…\"&\$top=20&\$select=subject,from,receivedDateTime,bodyPreview, /me/messages/{id}, " +
            "POST /me/sendMail {message:{subject, body:{contentType,content}, toRecipients:[{emailAddress:{address}}]}}, POST /me/messages/{id}/reply, POST /me/messages/{id}/move.",
        docs = "https://learn.microsoft.com/graph/api/resources/mail-api-overview",
    ),
    rest(
        id = "outlook-calendar", name = "Outlook Calendar", category = MICROSOFT, icon = "OC", color = 0xFF0F6CBD,
        baseUrl = "https://graph.microsoft.com/v1.0",
        tagline = "Outlook and Microsoft 365 calendar",
        description = "Read your Outlook calendar, find meeting times and create or change events.",
        capabilities = listOf("List events in a range", "Create, update and cancel events", "Find meeting times"),
        auths = listOf(microsoft("Calendars.ReadWrite")),
        readPost = listOf("^/me/findMeetingTimes$", "^/me/calendar/getSchedule$"),
        test = "/me/calendar",
        hint = "GET /me/calendarView?startDateTime=…&endDateTime=…, POST /me/events {subject,start:{dateTime,timeZone},end:{…}}, PATCH/DELETE /me/events/{id}.",
        docs = "https://learn.microsoft.com/graph/api/resources/calendar",
    ),
    rest(
        id = "microsoft-todo", name = "Microsoft To Do", category = MICROSOFT, icon = "TD", color = 0xFF2564CF,
        baseUrl = "https://graph.microsoft.com/v1.0",
        tagline = "Your To Do lists and tasks",
        description = "Read and manage Microsoft To Do lists: add tasks, set due dates and reminders, complete tasks.",
        capabilities = listOf("List task lists and tasks", "Add and update tasks", "Complete tasks"),
        auths = listOf(microsoft("Tasks.ReadWrite")),
        test = "/me/todo/lists",
        hint = "GET /me/todo/lists, /me/todo/lists/{id}/tasks?\$filter=status ne 'completed', POST /me/todo/lists/{id}/tasks {title, dueDateTime}, PATCH …/tasks/{taskId} {\"status\":\"completed\"}.",
        docs = "https://learn.microsoft.com/graph/api/resources/todo-overview",
    ),
    rest(
        id = "onenote", name = "OneNote", category = MICROSOFT, icon = "ON", color = 0xFF7719AA,
        baseUrl = "https://graph.microsoft.com/v1.0",
        tagline = "Notebooks, sections and pages",
        description = "Read your OneNote notebooks and pages and create new pages.",
        capabilities = listOf("List notebooks, sections and pages", "Read page content", "Create pages"),
        auths = listOf(microsoft("Notes.ReadWrite")),
        test = "/me/onenote/notebooks",
        hint = "GET /me/onenote/notebooks, /me/onenote/sections/{id}/pages, /me/onenote/pages/{id}/content (HTML), POST /me/onenote/sections/{id}/pages with an HTML body (body_format text, header Content-Type: text/html).",
        docs = "https://learn.microsoft.com/graph/api/resources/onenote-api-overview",
    ),
    rest(
        id = "teams", name = "Microsoft Teams", category = MICROSOFT, icon = "Te", color = 0xFF5059C9,
        baseUrl = "https://graph.microsoft.com/v1.0",
        tagline = "Chats, teams and channel messages",
        description = "Read your Teams chats and channel messages and send messages. Work or school accounts only.",
        capabilities = listOf("List teams, channels and chats", "Read messages", "Send chat and channel messages"),
        auths = listOf(microsoft("Chat.ReadWrite", "ChannelMessage.Send", "Team.ReadBasic.All", "Channel.ReadBasic.All")),
        test = "/me/joinedTeams",
        hint = "GET /me/joinedTeams, /teams/{id}/channels, /me/chats, /chats/{id}/messages, POST /chats/{id}/messages {\"body\":{\"content\":…}}.",
        docs = "https://learn.microsoft.com/graph/api/resources/teams-api-overview",
    ),
    rest(
        id = "excel-online", name = "Excel (online)", category = MICROSOFT, icon = "Xl", color = 0xFF107C41,
        baseUrl = "https://graph.microsoft.com/v1.0",
        tagline = "Workbooks in OneDrive",
        description = "Read and write ranges and tables in Excel workbooks stored in OneDrive or SharePoint.",
        capabilities = listOf("Read worksheets and ranges", "Update cells", "Add table rows"),
        auths = listOf(microsoft("Files.ReadWrite.All")),
        hint = "Workbook: /me/drive/items/{id}/workbook. GET …/worksheets, …/worksheets/{name}/range(address='A1:D20'), PATCH …/range(address='A1') {\"values\":[[…]]}, POST …/tables/{t}/rows {\"values\":[[…]]}.",
        docs = "https://learn.microsoft.com/graph/api/resources/excel",
    ),
    rest(
        id = "microsoft-graph", name = "Microsoft Graph (all)", category = MICROSOFT, icon = "MG", color = 0xFF737373,
        baseUrl = "https://graph.microsoft.com",
        tagline = "Anything in Microsoft 365 with your own scopes",
        description = "The whole Microsoft Graph API with broad permissions: mail, calendar, files, contacts, OneNote, To Do and more in one connector.",
        capabilities = listOf("Any Microsoft Graph endpoint (v1.0 and beta)", "Mail, calendar, files, contacts, tasks"),
        auths = listOf(microsoft("Files.ReadWrite.All", "Mail.ReadWrite", "Mail.Send", "Calendars.ReadWrite", "Contacts.ReadWrite", "Tasks.ReadWrite", "Notes.ReadWrite")),
        test = "/v1.0/me",
        hint = "Paths start with /v1.0/ or /beta/. Use \$select, \$filter, \$top and \$search query options.",
        docs = "https://learn.microsoft.com/graph/api/overview",
    ),
)

internal val fileConnectors: List<ConnectorDef> = listOf(
    rest(
        id = "dropbox", name = "Dropbox", category = FILES, icon = "Db", color = 0xFF0061FF,
        baseUrl = "https://api.dropboxapi.com/2",
        tagline = "Files and folders in Dropbox",
        description = "List, search, download and upload Dropbox files, create shared links and organize folders.",
        capabilities = listOf("List and search files", "Download and upload", "Move, copy and share"),
        auths = listOf(
            oauth(
                authorize = "https://www.dropbox.com/oauth2/authorize",
                tokenUrl = "https://api.dropboxapi.com/oauth2/token",
                scopes = listOf("files.metadata.read", "files.content.read", "files.content.write", "sharing.write", "account_info.read"),
                setup = "dropbox.com/developers/apps → Create app (Scoped access). Permissions: tick files.* and sharing.write. " +
                    "Settings → Redirect URIs: add http://127.0.0.1:47863/callback. Paste the App key as client ID (secret optional).",
                label = "Dropbox app",
                extra = mapOf("token_access_type" to "offline"),
                console = "https://www.dropbox.com/developers/apps",
            ),
            token(setup = "Dropbox app console → your app → Generate access token (expires after a few hours).", label = "Access token"),
        ),
        readPost = listOf("^/files/(list_folder(/continue)?|get_metadata|search_v2|search/continue_v2|list_revisions|get_temporary_link)$", "^/users/get_current_account$", "^/sharing/list_shared_links$"),
        extraHosts = listOf("content.dropboxapi.com"),
        hint = "RPC style: every call is POST with a JSON body. POST /files/list_folder {\"path\":\"\"}, /files/search_v2 {\"query\":…}, " +
            "/users/get_current_account (body null). Download: POST https://content.dropboxapi.com/2/files/download with header " +
            "Dropbox-API-Arg: {\"path\":\"/file\"}. Upload: POST https://content.dropboxapi.com/2/files/upload with Dropbox-API-Arg and a text body.",
        docs = "https://www.dropbox.com/developers/documentation/http/documentation",
    ),
    rest(
        id = "box", name = "Box", category = FILES, icon = "box", color = 0xFF0061D5,
        baseUrl = "https://api.box.com/2.0",
        tagline = "Files and folders in Box",
        description = "Browse and search Box, read and upload files, and manage shared links and collaborators.",
        capabilities = listOf("Browse and search files", "Download and upload", "Share and comment"),
        auths = listOf(
            oauth(
                authorize = "https://account.box.com/api/oauth2/authorize",
                tokenUrl = "https://api.box.com/oauth2/token",
                scopes = emptyList(),
                setup = "developer.box.com → My Apps → Create Platform App → User Authentication (OAuth 2.0). " +
                    "Redirect URI: http://127.0.0.1:47863/callback. Paste client ID and secret.",
                label = "Box app",
                console = "https://app.box.com/developers/console",
            ),
            token(setup = "Box developer console → your app → Configuration → Developer token (valid 60 minutes).", label = "Developer token"),
        ),
        extraHosts = listOf("upload.box.com", "dl.boxcloud.com"),
        test = "/users/me",
        hint = "GET /folders/0/items, /search?query=…, /files/{id}/content (download), POST https://upload.box.com/api/2.0/files/content (multipart is not supported here; prefer small text via /files/{id}/content).",
        docs = "https://developer.box.com/reference/",
    ),
    rest(
        id = "nextcloud", name = "Nextcloud", category = FILES, icon = "NC", color = 0xFF0082C9,
        baseUrl = "https://{host}",
        config = listOf(hostField(hint = "cloud.example.com")),
        tagline = "Your own cloud: files, shares, talk",
        description = "Read and write files in your Nextcloud over WebDAV-style GET/PUT, manage shares and use the OCS APIs (notes, deck, talk).",
        capabilities = listOf("Download and upload files", "Create shares", "Use Notes, Deck and Talk APIs"),
        auths = listOf(
            basic(
                setup = "Nextcloud → Settings → Security → Devices & sessions → Create new app password.",
                userLabel = "Username", passLabel = "App password",
            ),
        ),
        headers = mapOf("OCS-APIRequest" to "true"),
        test = "/ocs/v2.php/cloud/user?format=json",
        hint = "Files: GET/PUT /remote.php/dav/files/{user}/{path}, DELETE to remove (PROPFIND isn't available; list via /ocs/v2.php/apps/files_sharing/api/v1/shares or the Notes API). " +
            "Notes: /index.php/apps/notes/api/v1/notes. Add ?format=json to OCS calls.",
        docs = "https://docs.nextcloud.com/server/latest/developer_manual/client_apis/",
    ),
    rest(
        id = "webhook", name = "Webhook", category = Category.CUSTOM, icon = "↗", color = 0xFF8B5CFF,
        baseUrl = "{url}",
        tagline = "Post to a Discord, Slack, IFTTT, Make or n8n webhook",
        description = "Sends requests to one secret webhook URL you paste (Discord/Slack incoming webhooks, IFTTT, Make, n8n, Zapier catch hooks, Home Assistant automations…). The URL is stored encrypted and never shown to the model.",
        capabilities = listOf("POST JSON or text to your webhook", "Trigger automations"),
        auths = listOf(
            AuthSpec(
                label = "Webhook URL",
                fields = listOf(Field("url", "Webhook URL", "https://…")),
                setup = "Copy the webhook URL from the service and paste it here.",
            ),
        ),
        hint = "Use path \"\" (the URL itself). Discord: POST {\"content\":\"…\"}. Slack: POST {\"text\":\"…\"}.",
    ),
)
