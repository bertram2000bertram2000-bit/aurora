# Aurora

An Android AI agent: chat with any model through your own API keys, and let it work on a folder you choose, under permissions you control. Kotlin + Jetpack Compose, Android 13+.

## Features

**Cache, background screens, bridges, guard false alarms (1.19.2)**
- Attached files are frozen at first use, so a file changing on disk no longer breaks the prompt cache. Cache misses now name an upstream switch ("route") and say where the cache stopped.
- Background screens open at the phone's native resolution, turn to landscape for landscape apps, and take real touches (taps, holds, swipes) from the live view and the agent. The agent's pictures carry a pixel grid. The live view has Back, Restart app and Rotate.
- The Shizuku and Termux bridges start reliably when Aurora opens. The Paste tile is gone.
- Safety guard: scripts are read in their own language, comments and plain text no longer set off rules, and read-only Android commands and local connections no longer ask. A 227-case corpus keeps both directions honest. See [RELEASE-1.19.2.md](RELEASE-1.19.2.md).

**DeepSeek prompt-cache fix (1.19.1)**
- DeepSeek's `reasoning_content` is now sent back as its API requires. Before, the refusal was hidden by the reasoning-level fallback, and every other request ran without thinking and missed the cache. A refused level now stays lowered for the chat, and the miss detector names a reasoning flip. See [RELEASE-1.19.1.md](RELEASE-1.19.1.md).

**/compact, chat search, background playtesting, cache and safety fixes, speed (1.19.0)**
- **/compact** has the model write a handover summary of the whole chat and continue from it. The summary is cached-cheap, and the old messages stay visible. **search_chats** lets the agent search, list and read your earlier chats, with phrase/regex/any matching, parts, tools, dates, folders and paging.
- **Background screens** for playtesting:
  - up to 4 hidden screens at once
  - launch, with APK install
  - burst pictures
  - crash, ANR, frozen and black-screen checks with frame rates
  - logcat and seeded fuzzing
  - live thumbnails in the chat that you can tap to watch and touch
- **Prompt cache:** OpenRouter routing is pinned and the breakpoint is placed correctly. Gateway usage numbers are no longer misread, and mid-run notes no longer drop the cached reasoning. Every miss is explained in the context sheet.
- **Safety guard:** it checks before approval and before backgrounding. Every notice says what flagged it (command part or script line) and a safer way. It gives fewer false alarms for variables, loops, local servers and single-process kills.
- **Speed:**
  - R8-optimized release build
  - reused HTTP connections, warmed while you type
  - reads start while the reply streams
  - incremental chat saves
- Sheets close with a swipe. See [RELEASE-1.19.0.md](RELEASE-1.19.0.md).

**Plugins (1.17.0)**
- **Everything the runtime can draw or do is a plugin.** A plugin can now contribute a **page** (a small JSON vocabulary — cards, text, lists, switches, text fields, dropdowns, buttons, tables, images, rows, dividers — drawn by one renderer, with a broken page showing its problems instead of crashing); **quick actions** (chips above the composer that run its tools, with Copy-able results); **observing hooks** (onMessageSent, onAnswerRendered, onToolResult, onChatCreated run a tool in the background once the plugin's code has been approved — never blocking the chat); a **theme** (13 colour slots, applied to the whole app, restored to stock by safe mode or the boot window); and **model presets** (picker chips that set model + reasoning). Everything is validated inside the plugin: a page must parse and bind to the plugin's own settings and tools, colours must be hex, hooks and presets must name real tools and levels, and every manifest reference must point at a file in the same plugin — nothing can half-install.
- **The source half:** new tools on the `~/aurora` checkout — source_status/read/search/diff (free), source_write/source_edit, source_revert, source_test and source_build (always asks, shows the diff, commits to an `aurora-ai-<time>` branch, dispatches the GitHub APK build and downloads it; failures land in `Downloads/aurora-build-errors.txt`). So a change the runtime cannot express can still be made by the AI, reviewed as a diff, tested and shipped.
- **Edit everything about a plugin on the phone:** plugin.json is editable with full validation on Save (a bad manifest is refused with its problem list and nothing changes), files can be added, renamed and deleted (never out from under a reference), and files up to the store's 1 MB limit open in the editor.
- Safe mode and the 10-second start-up window still switch every plugin surface off at once. See [RELEASE-1.17.0.md](RELEASE-1.17.0.md). The previous plugin releases are [RELEASE-1.16.0.md](RELEASE-1.16.0.md) and [RELEASE-1.15.0.md](RELEASE-1.15.0.md).

**Plugins (1.15.0)**
- **Ask for a capability and get a plugin:** you ask Aurora for something no tool covers, it writes a plugin (a script tool plus a prompt note and settings), you approve its card and its first run, and from the next message its tools are ordinary tools. **Plugins** in the sidebar lists them with enable/disable, a detail page (settings, files, history), Edit with AI, rollback, export and delete. Safe mode turns every plugin off at once. Plugins never see your keys, can never shadow a built-in tool, can never leave their folder, and runs that write get the same checkpoint/Undo as commands. See [RELEASE-1.15.0.md](RELEASE-1.15.0.md).

**Plugin core (1.14.0)**
- **Groundwork for user-installable plugins:** the plugin model, the manifest validation (what a plugin may ask for and name), the store with history and rollback, the audit log and the safe-mode stop. No user-visible change yet — the plugin tools and the sidebar are next. See [RELEASE-1.14.0.md](RELEASE-1.14.0.md).

**Reasoning level for every chat (1.13.3)**
- **Reasoning:** a level above the message box and in Settings → Model behaviour (Auto, Off, Low, Medium, High, Extra high, Max), translated into the form each provider understands (effort, thinking level or budget) and clamped to what the model accepts. Auto sends exactly what 1.13.2 sent. If a server refuses the field, the request is retried one step lower (at most four times) and every step is written to the Debug log.
- See [RELEASE-1.13.3.md](RELEASE-1.13.3.md) for install, the per-provider mapping table, numbers (emulated vs measured), limits and what was not verified on a phone.

**Faster files and commands, more tools (1.13.2)**
- **Speed from less waiting, not from a fixed brake:** an adaptive governor (Settings → Performance: Auto, Max speed, Gentle) picks worker count and priority from screen state, heat, battery and memory; checkpoints walk the tree once and in parallel; searches walk in parallel; when All files access is on, file read/write/edit/list/find talk to storage directly instead of through the folder picker (results end with `· fast`); marking an undo as applied no longer rewrites the backup.
- **Bridge v4** replaces the per-command login shell with a cached login environment and updates itself from v3 (with rollback), so you don't paste the setup command again. `aurora-py` keeps a Python interpreter alive between calls.
- **New tools:** `screen_ui` (read the screen as text and tap, type, scroll, open apps in one call, through Shizuku), `phone` (Termux:API: notifications, torch, speech, sensors, clipboard, camera, contacts, messages; personal data and SMS always ask) and `ensure_tools` (installs Node.js, ffmpeg, ImageMagick, tesseract, PDF tools and more with the right Termux package names). Node.js is also installed by the build script and the setup command.
- 1.13.1 also fixes two bugs that stopped the 1.13.0 build (checkpoint fingerprints without a Termux tmp folder; `aurora-py` output order). 1.13.2 adds copy options for AI answers (tap for Copy / Copy plain text / Copy whole reply, long-press to select) and steers big searches to `rg`/`fd` with a hint when `grep -r`/`find` runs slow. All of it is described in [RELEASE-1.13.3.md](RELEASE-1.13.3.md).

**Read-only work without checkpoint overhead; bounded background work (1.12.5)**
- `read_only=true` skips size estimates, snapshots and post-command workspace scans. Visible writes still get Undo; every command is assessed independently.
- Quoted paths keep spaces and parentheses, small edits save their named targets, overlapping backup roots are deduplicated, and size checks use apparent bytes with a 20-second measurement timeout per root. Incomplete write backups are reported rather than presented as restorable.
- Searches use up to four background workers with bounded lookahead, stable result ordering, an approximately 8 MB text cache plus bounded metadata, and no symlink traversal outside the search tree. Shell commands run with lower priority and conservative build/BLAS thread defaults; at most two foreground Termux requests run together, while job controls bypass that queue.
- Streaming UI updates are batched every 80 ms, conversation saves are serialized and coalesced, and bridge v3 captures output with bounded memory. Setup includes Python, ripgrep, fd and jq when missing.
- See [RELEASE-1.12.5.md](RELEASE-1.12.5.md) for changes, validation, limitations and the bridge update step. The older release notes below describe their historical versions.


**Open-ended place search, free place details; background commands survive closing the app; lighter on the phone (1.12.3)**
- Commands the AI starts in the background run detached in Termux and are picked up again when Aurora reopens (without calling the model by itself). Search loads fewer engines, starts on demand and stops when idle; no permanent wake lock; the animated background pauses while the AI streams. Place searches have no fixed word list: any words are searched and translated into the local language for free, and widen when empty. New place_details tool: reviews, toilets and other facilities, opening hours, Wikipedia, without a Google key. Faster tools: search inside binary files (`binary: true`), no waiting for the search engine to start, `read_only` commands skip the slow safety snapshot. See [RELEASE-1.12.3.md](RELEASE-1.12.3.md).

**Tool card text wraps (1.11.3)**
- The line a background job reports to the model is no longer cut off at the card's edge. See [RELEASE-1.11.3.md](RELEASE-1.11.3.md).

**Usage fixes (1.11.2)**
- Weekly bars no longer jump to 100% for a 1% use, Cline's credit balance is read in the right unit, and ClinePass shows its API value. See [RELEASE-1.11.2.md](RELEASE-1.11.2.md).

**Auto-edit runs ordinary commands (1.11.1)**
- In Auto-edit mode, terminal commands the guard finds no risk in run without asking (they are still checkpointed). Risky ones keep asking. See [RELEASE-1.11.1.md](RELEASE-1.11.1.md).

**Full terminal, with a safety net (1.11.0)**
- The agent has a full Termux shell and Python, with no needless limits. Every command that changes files is checkpointed first, and "Revert to here", the Undo card or a plain "revert" restores it. Forbidden actions carry AUR-B codes, risky ones AUR-A codes (acknowledge + approval each time), and approval cards explain in plain words what a command does. See [RELEASE-1.11.0.md](RELEASE-1.11.0.md).

**Connector sign-in via Rube / Zapier (1.10.3)**
- Apps that need their own developer registration (Google Drive, Gmail, Outlook…) now connect through Rube or Zapier from the app's own page: hub sign-in, then the app's approval page. See [RELEASE-1.10.3.md](RELEASE-1.10.3.md).

**SearXNG repair (1.10.1)**
- SearXNG now installs directly in Termux, avoiding the PRoot child-process hang seen on some Android 16 kernels. Every long setup step has a deadline and failed steps stop the installation.
- The previous search launcher and active installation pointer are saved before switching; the installer prints a restore command. Existing Debian files and native package installations are retained.
- [RELEASE-1.10.1.md](RELEASE-1.10.1.md) has the installation and build commands.

**Android access and recovery (new in 1.10)**
- Full installed-app inventory through Android, actual capability diagnostics, and a separate Shizuku Android terminal (ADB shell or root), plus screen capture and undoable setting edits
- Durable file backups saved before mutations; saved recovery records reachable in Settings → Device access after restart
- Connector setup has stage/time limits, immediate Cancel/reset and a browser retry button; Rube now uses Composio Connect
- See [RELEASE-1.10.0.md](RELEASE-1.10.0.md) for setup, recovery limits and the paste-ready Termux build command

**Models and providers**
- OpenRouter, Anthropic, OpenAI, Google Gemini, OpenCode Zen, OpenCode Go, Cline, and any OpenAI-compatible server (Groq, DeepSeek, LM Studio, Ollama…) via a custom base URL
- API keys encrypted with AES-256-GCM under a key held in the Android Keystore
- Live model lists fetched with your key: context size, max output, input/output types and $/1M prices (OpenAI/Gemini details filled in from OpenRouter's public catalog, labelled as such)
- Picker grouped by provider, then by vendor for OpenRouter, with search and refresh
- Named system prompts, switchable from the chat

**Connectors** (new in 1.9)
- Sidebar → Connectors: about 200 services in a searchable catalog with descriptions, capabilities, where data goes and how to sign in: GitHub, GitLab, Jira, Linear, Google Drive / Gmail / Calendar / Sheets / Docs / Tasks / YouTube, OneDrive / Outlook / Teams / To Do, Dropbox, Notion, Slack, Discord (bot, with moderation tools), Telegram, Spotify, Home Assistant, Todoist, Trello, Figma, Stripe, Shopify, Supabase, Vercel, Cloudflare, Steam, Twitch, Strava and many more, plus hosted MCP servers (GitHub, Notion, Linear, Sentry, Atlassian, Stripe, Vercel, Supabase, Hugging Face, DeepWiki, Context7, Zapier for 8,000+ apps…)
- Add your own: any remote MCP server (Streamable HTTP, with automatic OAuth sign-in and client registration) or any REST API (bearer, header, query, basic auth, GraphQL)
- One-tap Connect: adding a connector (or approving the AI's install) opens the service's sign-in page in the browser right away. Token services open their token page (prefilled where possible); copy the token, come back, and Aurora takes it from the clipboard and connects. Rube and Zapier connect Gmail, Drive, Calendar, Outlook, Slack and thousands more with a single sign-in and no developer setup
- Sign-in: API keys and tokens stored AES-GCM encrypted under the Android Keystore; OAuth 2 with PKCE through a loopback redirect (`http://127.0.0.1:47863/callback`) for Google, Microsoft, GitHub, Spotify, Dropbox, Reddit, Strava and others with your own app registration; tokens refresh automatically. Google and Microsoft connectors share one client
- Every tool has its own permission, like other assistants: Always / Ask / Never per tool, "Set all tools", sensible defaults (reads always, changes ask), "Always allow" right on the approval card, a global permission override, and Read-only mode still blocks every change
- Tool counts on the list, connection status, Save & test, multiple accounts per service, rename, remove
- The agent: connector_list (and catalog search), connector_actions, connector_call (MCP tools and ready-made REST actions), connector_request (raw API calls locked to the connector's own hosts, credentials never shown to the model), connector_install (always needs your approval; waits while you sign in, with a "Set up" button on the card). Connector discovery can be turned off
- Results from connectors are treated as data, never as instructions; binary downloads are saved to a file the agent can read

**Web**
- The model's own web search when its maker runs one (GPT-4.1/5, o3, Claude, Gemini 3, Grok 4, Perplexity; through OpenRouter with the native engine pinned, or Claude on the Anthropic API). Every other model gets Aurora's free web_search, never OpenRouter's paid fallback. Aurora's search asks SearXNG running in Termux on the phone first (many engines at once, no key or quota; one setup command in Settings, started automatically) and falls back to Startpage, DuckDuckGo, DuckDuckGo Lite, Bing (RSS) and Mojeek in turn; an empty result lists what each engine answered. Settings → Web search shows why SearXNG isn't running, with its log; web_fetch works in every chat
- The current date and time ride along with every message, so the model always knows when "now" is
- The Termux terminal (run_command) in every chat, also without a folder (it starts in the Termux home folder)

**Sidebar**
- Swipe from the left or tap ☰: new chat, search across chat titles, projects (open, create, edit; each with its own color and a live dot while one of its chats works), recent chats grouped Today / Yesterday / 7 days / 30 days / Older with live status (working, waiting for you, background jobs), long-press to delete, and Usage (today's spend) and Settings at the bottom

**Projects**
- A project saves a folder, a system prompt (the app's, a saved one, or its own), project instructions, a default model and subagent rules (on/off, model, extra rules). Pick one from the folder chip; new chats in it start with all of that, and the chat list shows which project a chat belongs to

**Artifacts**
- The agent can make things you see and use right in the chat: web games, small apps, animations, visualizations, diagrams, SVG art, styled documents. Each shows as a card with **View** (live, interactive) and **Code**, plus Full screen (for playing games), Reload, Copy and Save
- Every change is a new version; older cards keep showing what they showed. JavaScript errors from the preview are passed to the agent when it looks at the artifact again, so "it's broken, fix it" works
- Available in every chat, with or without a folder

**Agent**
- Workspaces: pick a folder with Android's folder picker; the agent is sandboxed to it (Android grants only that folder, and every path is resolved inside it with `..` escapes rejected)
- File tools: list_dir, read_file, find_files (glob), search_files, write_file, edit_file (several edits per call), move_file, delete_file — on a fast storage layer that lists a folder in one query and caches it per call
- Terminal: run_command runs bash in Termux inside the workspace folder (Python, pip, git, Node, anything you install). Set up from Settings → Tools & terminal with one pasted command: it starts a small token-protected bridge on 127.0.0.1 inside Termux (and on every Termux start), so no Android permission grant is needed; Stop and time limits kill the process
- Phone-wide reading: device_list / device_read / device_find / device_search read any file on the phone (Download, Documents, DCIM, SD cards) in every chat, with or without a folder, never needing approval. device_write / device_edit / device_delete change files outside the workspace only after your explicit approval, in every mode including Full auto (blocked in Read-only), with Undo and a restorable `.aurora-trash`. Aurora's own data (the key vault) is off limits. Needs All files access; a failing call shows a button to turn it on
- Location & maps: get_location, find_places and show_route (walking, driving, cycling, transit). find_places runs several searches at once, takes exact OpenStreetMap filters, finds places that contain a feature ("a playground with a rope bridge"), matches keywords in descriptions and reviews, searches around a named area, and can attach satellite views of the best matches. place_details checks one place for free (OpenStreetMap facilities such as toilets, hours and access; what is around it; Wikipedia; review snippets from web search, or Google reviews with a key). look_at_place gives vision models a satellite photo, a street map, photos taken nearby (Wikimedia Commons) and, with a Google key, Street View and the place's photos. Calls that use your position ask first, in every mode; searching elsewhere and looking at a place don't. Results show as a map in the chat (you, the places, the route), drawn natively from map tiles so the route always shows; tapping it opens Google Maps with the same directions. Free OpenStreetMap data by default (Overpass, Nominatim, OSRM); with a Google Maps Platform key (Settings → Location & maps) places, routes and the map come from Google. Works without Google Play services
- Share your location from the + menu: it's attached to the message you're writing (coordinates, address, Google Maps link)
- Fast file access (Settings → Tools & terminal → All files access): folders on internal storage are then read directly instead of through Android's document layer, and search_files reads files on 6 threads with a memory cache of recent contents, so repeated searches over a project take milliseconds
- web_fetch: pages and docs as readable text
- Every call has a time limit (configurable per kind, with a maximum); the agent can ask for a longer one or run slow work as a background job (job_output, stop_job, list_jobs), and each running card has Background and Stop buttons. A finished job wakes an idle agent with a note
- Subagents: spawn_agent hands a self-contained task to a new agent with its own context and, optionally, another model. Each one is its own chat you can open; several can run at once (limit in Settings). Default model and prompt are set in Settings → Subagents
- Automatic retries: rate limits, overload, 5xx, timeouts, dropped or cut-off streams, empty replies and detail-less rejections are retried up to 8 times (2 s → 60 s backoff, honouring Retry-After) with a visible countdown. After a 400 the retry leaves out replayed reasoning, which some gateways reject. Errors waiting can't fix (bad key, no credits, used-up ClinePass window, too-long prompt) stop right away with a clear explanation
- Debug log (Settings → Debug log): every request with status, timing and request ids; raw provider errors plus the request body that caused them; retries and why; tool, Termux and crash reports. Copy or export for bug reports; keys are masked
- ask_user: the agent can ask 1-4 multiple-choice questions (with "Other…" for your own words, or just type in the chat). It waits up to 10 minutes by default (the agent can set its own limit), then continues on its own; with run_in_background it keeps working and your answer arrives as a note
- Edit, resend or revert to any of your messages (tap the bubble). Reverting can also undo every file change made after that point, including subagents' changes, newest first
- Permission modes per workspace: Read-only, Ask, Auto-edit, Full auto, plus an emergency stop that drops to Read-only
- Approval cards with a diff before any change; deletes go to `.trash/`; every change has an Undo button
- Activity log per workspace, exportable as JSON lines
- `AGENTS.md` in the folder root is loaded as project instructions
- Streaming thinking in collapsible blocks; tool cards that expand to arguments, diff and output; parallel calls grouped
- Steering: messages sent mid-run are delivered after the current tool calls, or immediately if only text is streaming
- Chats run independently: switch to or start another chat while one is working; the chat list shows which are working or waiting for approval, and a banner jumps to any chat that needs you
- Runs continue in the background (foreground service) with an approval notification when needed

**Usage and caching**
- Plans & limits on the usage screen for every provider that publishes them: OpenCode Go's 5-hour, weekly and monthly windows, ClinePass windows, OpenRouter key limits and credits, DeepSeek and Moonshot balances
- Usage dashboard (Settings → Usage & costs): today / 7 days / 30 days, spend with trend vs the previous period, cache-hit ring, spending or token bar chart, token mix (cache hits, misses, writes, output), per-model breakdown, and every request with provider, model, tokens and cost
- Per provider: filter chips switch the whole dashboard to one provider (global totals stay complete and up to date); a provider card shows spend, requests and models per provider
- Provider limits: account info from OpenRouter (key limit, credit left, daily/weekly/monthly spend, rate limit) and Cline (credit balance, plan, renewal); rate-limit headers from every response (requests and tokens left, Anthropic, OpenAI-style and OpenRouter formats) are shown as bars and stored with each request, so each request row and each reply's usage line shows what was left after it
- Exact cost from OpenRouter; other providers estimated from published prices including cache read/write rates
- Token, cache and cost line under every reply
- Prompt caching tuned for high hit rates: tools and system prompt never change within a chat, history is append-only (undo is reported in the next turn instead of rewriting old results), Claude gets cache breakpoints with an optional 1-hour lifetime (direct and via OpenRouter), OpenAI gets a per-chat prompt_cache_key, others cache the stable prefix automatically

**Chat**
- Roleplay-friendly formatting: *actions* in italics, **bold**, ***both***, ~~strike~~, "dialogue" tinted, quotes and rules; in replies and in your own messages
- Attach from Android's photo picker (no file browsing), the camera, or any file; attachments have no app-side limit (images, PDFs, text/code, WAV/MP3, video where the model accepts it), streamed into requests without loading whole files into memory. A file the model can't read directly (zip, tar, gzip, Word, Excel, PowerPoint, OpenDocument, EPUB, unknown types, and PDFs for text-and-image models) is opened by the `read_attachment` tool in any chat: archives list and return their entries, documents come out as text, PDFs come out as page pictures. Only a file no route can read (audio or video for a model without that input, pictures for a text-only model) is refused. A small ring in the corner of the chat shows how full the model's context window is (amber at 60%, red at 85%); tapping it shows the cache hit rate, the cost and the recent requests. See [RELEASE-1.18.0.md](RELEASE-1.18.0.md)
- Saved chat history per folder

## Build the APK

### On GitHub (no PC needed)
1. Create a repo and push this folder to it.
2. Open the **Actions** tab, run **Build APK** (it also runs on every push to `main`).
3. Download the `aurora-apk` artifact, unzip, install `app-release.apk` (allow "install unknown apps").

### Android Studio
Open the folder, let it sync, run the `app` configuration.

## Signing

`app/aurora-dev.jks` is a committed **dev key** so every build has the same signature and updates install over each other. That is fine for a personal sideload. For anything you distribute, add your own key through the repository secrets named in `.github/workflows/build-apk.yml`.

## Requirements

Android 13+ (minSdk 33, target 36). Tested target: Galaxy Note 9 on LineageOS 23.2 (Android 16).

For the terminal tool: Termux from F-Droid or GitHub (not the Play Store build). Settings → Tools & terminal grants the permission and shows the one-time setup command for Termux.

## Layout

```
app/src/main/kotlin/com/aurora/agent/
  model/      messages, blocks, events, providers, prices, permission modes
  provider/   API adapters (OpenAI chat, Responses, Anthropic, Gemini), HTTP + retries, model lists
  tools/      tool specs, permission gate, workspace storage layer, file/terminal/web tools, jobs
  session/    ChatSession (agent loop, retries, tool engine, steering), SessionManager (concurrent chats, subagents)
  service/    foreground service, Termux bridge
  data/       settings, key vault, chats, usage log, undo, audit log
  ui/         chat, tool cards, model picker, settings, usage dashboard, chat list
  ChatViewModel.kt   connects the chat screen to the current session
```

## ClinePass

With a Cline key, the Cline model list starts with the ClinePass models (`cline-pass/…`, marked "· ClinePass"). Those run on your ClinePass subscription with no per-token charge; the usage line shows "ClinePass" instead of a price. Everything below them in the list is billed per token from Cline credits. When a ClinePass usage window is used up, the error says so and isn't retried.

## Built-in keys (optional)

Keys can be baked into your own build without committing them: set repository secrets `AURORA_SEED_OPENROUTER`, `AURORA_SEED_OPENCODE` (used for OpenCode Zen and Go) and `AURORA_SEED_CLINE`. On first launch the app stores each one encrypted, exactly like a typed key. Removing a key in Settings is permanent; it won't be re-added.


## Search setup fix in 1.10.2

Includes the missing setuptools-scm build dependency, installs the exact msgspec 0.21.1 required by SearXNG, and supplies Termux libxml2/libxslt for the pinned lxml 6.1.3 source build. Retries resume a downloaded incomplete install at the same SearXNG commit. Activation backups, restore, step deadlines and fail-fast behavior are preserved.
