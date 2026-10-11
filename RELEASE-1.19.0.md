# Aurora 1.19.0: /compact, chat search, background playtesting, cache fixes, a sharper safety guard, speed

**What is and isn't proven.** Everything below that is plain Kotlin logic was tested on a computer with the project's own Kotlin 2.2.0 compiler (see Validation). The bridge's Java was compiled against small stand-ins for the Android classes. **The Android and Compose side hasn't been compiled against the SDK or run on a phone.** That covers the sheet drag, the live screen previews, the compact card, R8 and the virtual-display frame counter. GitHub's build is its first compile, and your Note 9 is its first run.

## Install

Download `aurora-v1.19.0.zip` to Downloads, then paste this into Termux:

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.19.0*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```

The command saves your previous source in Downloads, pushes this one, waits for the GitHub build and downloads the APK to `Downloads/aurora-apk/app-release.apk`. Install it over your current Aurora (same application ID, version code 41). The script now reuses the build that the push starts instead of starting a second, identical one.

## 1. Context sheet: swipe down to close

**Cause.** The sheet had a drag handle drawn on it but no drag code at all: `AuroraSheet` was built without drag-to-dismiss, so a list fling couldn't close it by accident. The pill looked like a handle and did nothing.

**Fix.** Every Aurora sheet (context, model picker, folders, connectors, the new screen viewer) now follows your finger down:

- from the handle, which is now a full-width, 28 dp tall grab zone,
- from any part that doesn't scroll (titles, buttons),
- from a list that is already at its top: pulling further moves the sheet.

Let go past a quarter of the sheet (at most 96 dp), or flick down, and it slides away. Otherwise it springs back. A fling *inside* a long list still never closes it. Only a dragging finger moves the sheet. The "running plugin" sheet can't be swiped away.

**The ring now follows the chat's own model.** It used the model selected in the app, so after switching models an older chat showed the new model's window size and prices. It now uses the model of the chat's latest reply. Only before the first reply, or when that model is no longer in the model list, does the selected model stand in. The sheet's title names that model too.

## 2. Prompt cache: why it blew up, and what changed

The screenshot's miss came on the request after a raw command: 357K in and nothing cached, right after 355K in at 99% cached. That pattern has several possible causes. Each one below was found in the code and fixed. Any miss that still happens is now explained in the app (see "Miss detector").

| Cause | Fix |
|---|---|
| **OpenRouter changed provider between requests.** Without a session id, OpenRouter only pins a chat to one upstream provider after it has seen a cache hit. Before that, or after a failed request, a request can land on another provider with an empty cache. | Every OpenRouter request sends `session_id` (and the `x-session-id` header, also for Cline). The chat is pinned from its first request. |
| **Second cache breakpoint on the wrong message** (OpenRouter/Cline with Claude or Gemini). It was placed on the last *user* message, which in a tool run is the message that started the run, possibly dozens of steps back. Anthropic looks back only ~20 blocks from a breakpoint, so a step with many parallel tool calls missed. | The breakpoint now goes exactly where the previous request ended (`CacheBreakpoints.chat`). Direct Anthropic also uses its 4th breakpoint as insurance after a retry or a one-step rewind. |
| **A cached request shown as a full miss.** Some Anthropic-compatible gateways send the usage twice and put `0` in the cache fields the second time. Aurora kept the last value. | Usage counters only grow within a reply, so the largest value is kept (Anthropic and OpenAI formats). More field names are read: `cached_tokens`, `cache_read_input_tokens`, `cache_creation_input_tokens`. |
| **Background-job notes mid-run.** A finished job's note was sent as a separate user text block. On Anthropic, any user text that isn't a tool result drops the model's earlier reasoning, which changes the prefix. | The note now rides inside the next tool result (a new `trailer` on the tool card, not shown, saved with the chat). That turn stays a pure tool-result turn. |
| **Countdown in the system prompt.** For 10 s after start-up the prompt said "Plugins are still starting (7 s left)": a different system prompt every second. | A fixed sentence. |
| **Tool arguments re-printed.** Arguments were stored indented, and org.json writes every `/` as `\/`. OpenAI-style APIs send them back as text, so paths, URLs and `//` comments cost extra tokens on every request. | Arguments are stored exactly as the model wrote them. The card indents them for reading. |

**Miss detector.** Every request is fingerprinted: system prompt, tool list, each message, the model, retry mode and time. When a request reads less than half its input from cache, after one that did use the cache, Aurora compares the two. The reason goes to Settings → Debug log (`cache`) and to the context sheet's Cache card under "Last cache miss":

| Reason | Meaning |
|---|---|
| model | You switched models |
| system | The system prompt changed (AGENTS.md, plugins, connectors) |
| tools | The tool list changed |
| compat | A retry without the earlier reasoning |
| message | Message *N* changed after it was sent. This would be a bug, so it names the message. |
| rewind | The chat was rewound |
| expired | *X* minutes passed and the cache had expired (5 min, or 1 h for Claude with the long lifetime) |
| provider | Nothing changed. The provider lost or didn't find its cache. |

Fingerprints are hashed off the main thread and remembered per message, so a long chat only costs its new part.

## 3. `search_chats`: the agent searches your earlier chats

A read-only tool in every chat. It never asks for approval, and the current chat is left out unless `include_current` is set.

| Action | What it does |
|---|---|
| `search` (default) | Finds messages. |
| `list` | Chats, newest first, with id, title, date, size, folder and project. |
| `read` | A chat as a transcript, by id or 6+ character prefix: `from` a message number, or `around` a search hit, `count` messages per page, `max_chars` per part. Paged. |

Search options:

| Option | Values |
|---|---|
| `match` | `all` (every word in one message), `any`, `phrase`, `regex` |
| query syntax | `"quoted phrases"`, `-excluded` words |
| `scope` | `message`, or `chat` (all words anywhere in the same chat) |
| `case_sensitive`, `whole_word` | Off by default. Accents are folded (München ↔ munchen) unless case-sensitive. |
| `parts` | user, assistant, thinking, tool_call, tool_result, note, attachment, error, or all. Thinking and notes are opt-in. |
| `tools`, `tool_status` | e.g. `["edit_file"]`, `device_*`; done/error/denied/background |
| `chat_id`, `title`, `workspace`, `project` | Name, id, `current` or `none` |
| `after`, `before` | 2026-10-01, 2026-10-01 14:30, 30m, 6h, 7d, 2w, 3mo, 1y, today, yesterday |
| `include_subagents`, `include_current` | Off by default |
| `sort` | relevance, newest, oldest |
| `output` | messages (snippets with «marked» matches), chats (one entry per chat with its best hits), count |
| paging | `limit`, `offset`, `max_per_chat` (default 5, so one long chat can't fill the page), `snippet_chars`, `context` (0–3 surrounding messages per hit) |

An empty query with filters lists everything they allow, for example every `edit_file` call since yesterday. Message times come from Aurora's time stamps and tool start times.

Speed: chats are read four at a time, and loaded chats are kept as search documents (about 6 million characters, least recently used dropped first). A chat is read from disk again only after it was saved. Open chats are searched from memory. On this computer, 60,000 messages took 130–180 ms per search.

## 4. Background screens: playtest apps while you watch Aurora

`background_display` was rebuilt for testing apps:

**Several screens.** Up to 4 at once, one per app. The bridge keeps them by display number.

**Screens survive between turns.** Before, the list of open screens lived in the per-run tool object. So a screen opened in one turn was "not open" in the next, and starting another closed the first. A shared registry fixes both. It also notices when the Shizuku bridge restarted and its screens are gone.

**Never your screen instead of the hidden one.** In your second screenshot, `screen_ui display=2` returned the *main* screen's text: Aurora's own sidebar, at 1440×2960. This phone's `uiautomator` ignores `--display` and dumps what you are looking at. Three problems followed:

- The model saw the wrong items.
- Percentage taps used the main screen's size.
- Your own screen was being read.

Now a dump that shows Aurora or has the wrong size is discarded. The screen is marked as having no readable text, so it isn't asked again (which also saves a uiautomator call each time). The model is told to work from pictures and coordinates of the background screen's real size. The system prompt now also says not to fall back to the visible screen on its own, and to ask first, because you may be using the phone.

**Landscape games.** The game in your screenshot ran as a strip at the top of a portrait screen. The tool description and the launch result now say to open a landscape screen (`width 1280, height 720`) for such apps.

**`start` with `package`** opens the screen and launches the app in one call.

**`launch`**:
- resolves the launcher activity, or takes `activity`
- `apk` installs a build from shared storage first (`pm install -r -t`). Termux's private folder is refused, with how to copy the file.
- `restart` force-stops the app first (default on). `clear_data` wipes its data first.
- starts the app with `am start --display N -W` and reports the launch time
- waits up to 6 s for its first frames
- returns a picture and whether the process is alive

**`look`** takes `frames` 1–6 at `interval_ms`: a burst of pictures to see motion.

**`check`** is a health report since the launch. It needs one shell call plus two frame readings a second apart:
- process alive (pid)
- crashes, with the stack from the crash buffer
- ANR, crash and kill events
- the app's error log lines
- frames per second drawn on its screen
- how much of the picture changed
- black or flat-colour screen
- with `perf=true`: frame jank from `dumpsys gfxinfo` and memory from `dumpsys meminfo`

**`logcat`**: the app's log since launch, by pid, with `level` and `grep`.

**`fuzz`**: random taps and swipes, plus long presses and back presses if you ask for them.
- Seeded and repeatable; the seed is reported.
- Sent in chunks of 60. The process is checked between chunks, so it stops at a crash.
- Ends with a `check`. `run_in_background` works for long runs.

**`list`** shows each screen with its app and frame rate.

**`stop`** closes one screen, or all with `all=true`. The resizable-activities setting goes back when the last one closes.

**Live view in the chat.** Each open screen shows as a small live thumbnail under the context ring, refreshed once a second while Aurora is on screen. Tap one for a big live view: about 4 pictures a second. Tapping the picture taps the app at that spot, and there are Back, Home and "Close screen" buttons. The animated background pauses while screens are open.

**Approvals.** `look`, `check`, `logcat` and `list` only observe, so they never ask. In Auto-edit these run without asking:
- `start`, `launch`, `fuzz`, `stop`
- `screen_ui` on a background screen

Installing an APK or clearing data still follows the command rules. The visible screen still asks as before.

**Bridge (Java).** The bridge now holds several `VirtualDisplayHost`s, each with:
- a frame counter, for frames per second
- a 48×48 grey probe, for "changed" and "black" checks
- pictures at a requested size: 240 px thumbnails at lower JPEG quality for the live view, full size for the model

New AIDL calls: `displayShotOf`, `displayStats`, `displayList`, `displayDestroyOne`. The bridge restarts on update (its version is the app's version code), so old and new never mix.

## 5. `/compact`

Type `/compact`, or `/compact keep the API endpoint details`. Typing `/` shows the command above the message box, and the context sheet has a "Compact now" button.

1. The model writes a handover summary of the whole chat. The request has the same system prompt and tools, so the long prefix comes from the cache and the summary costs little more than its own output. The summary has fixed sections:
   - Goal (with the user's exact requirements)
   - Current state (with exact paths, commands, ids)
   - Files and code
   - Decisions and dead ends
   - Open problems
   - Next steps
   - Environment
2. A "Chat compacted" card marks the spot. Tap it to read the summary.
3. From then on the model gets the summary in place of everything before it. The old messages stay visible in the chat but are no longer sent. Compacting again replaces the summary with a new one. Rewinding to before the card brings the full history back.

The context ring drops to the summary's estimated size right away, and to the real number after the next reply. The compaction's cost counts in the chat's totals. The miss detector doesn't report the deliberate fresh start. While the agent runs, `/compact` waits: it says to stop the agent or try again when it's done.

## 6. Speed

| Change | Effect |
|---|---|
| **R8 on for the release build** (`proguard-rules.pro`, no renaming) | Compose runs and starts noticeably faster with R8 than without, most of all on older phones. Names are kept, so stack traces in the Debug log stay readable. The bridge, AIDL and Shizuku classes are kept explicitly. |
| **Connections are reused** | Every model request used to end with `disconnect()`, which closes the socket. The next step of a run then paid DNS, TCP and TLS again: several hundred ms on mobile data. Now a fully read reply leaves the connection in the pool. The same goes for JSON calls (model lists, connectors). |
| **Warm-up while you type** | The first keystroke in an empty message box opens the connection to the model's server, at most once a minute. |
| **Reads start while the reply is still streaming** | `read_file`, `list_dir`, `find_files`, `search_files`, the `device_*` reads, `read_attachment`, `search_chats`, `list_jobs` and the `source_*` reads start as soon as the model has written that call, while it is still writing the next ones. A dropped or retried reply cancels them. Nothing that writes or asks starts early. |
| **Saving a long chat** | Each step used to serialize the whole chat to JSON. Each message's JSON is now remembered, so only new messages are serialized. The end of a run also no longer copies every message, which kept those caches valid. |
| **Main thread** | Building the tool list (~100 schemas) and fingerprinting moved off the main thread. |
| **Pictures** | Photos that have to be re-encoded (HEIC, very large) used to be decoded again for every request. Now they're cached, up to 24 MB. |
| **Backdrop** | Sleeps between its 20 frames a second instead of waking on every display refresh. It also pauses while background screens are open. |

**About write_file.** Aurora's own part of a write is a few dozen milliseconds: one backup, one write, one diff. Almost all of the wait you see is the model typing the file's text, at its token speed. Aurora can't make that faster. Two things help: smaller `edit_file` changes instead of rewriting files (the system prompt already asks for that), and a faster model for big generated files.

## 7. Safety guard: says what flagged it, flags before you approve, fewer false alarms

**Your screenshot.** `run_command` with `run_in_background` came back as "Started in the background as job1". The guard then refused `loop.sh` inside the job, 0.2 s later. The model only got a one-line "failed" note and went on saying "Build is running". Two causes:

- The guard read the scripts a command runs only when the command was about to start. For a background call, that was inside the job.
- The guard ran *after* the approval card. So in Ask mode you could approve a command that the guard then refused.

**Now the guard runs first,** before the approval card and before a call can go to the background. A refusal is the call's own result right away (it shows as an error card), and you're never asked to approve something that won't run. This covers `run_command` (workspace and plain chats) and `run_system_command`. The check, including reading up to three scripts, is reused when the command really starts, so nothing is read twice. A background job that fails for any other reason now puts the first 1,200 characters of its output in the note to the model, so the model sees the error without a `job_output` call.

**Every finding says what flagged it.** For example:

```
NOTICE AUR-A106: The script loop.sh deletes a path built from a variable the guard cannot resolve ($OUT) (flagged: `line 14: rm -rf "$OUT"`).
  Safer way: give the folder as a literal path, or set the variable in the same command or script (DIR=build; rm -rf "$DIR"), or use ${DIR:?} …
```

Where the evidence comes from:

| Source of the finding | Evidence shown |
|---|---|
| Command line | The exact simple command in a chain (`a && git push && b` → `git push origin main`) |
| Script | `line N:` and that line |
| Text rule | The line it matched |

The approval card shows the same, and blocked commands carry it too. Nine common codes come with a "Safer way" hint: A101, A102, A103, A106, A108, A109, A112, A113, A119.

**Fewer false alarms.** Each change below is matched by tests that the dangerous version is still caught.

| Was flagged | Now | Still caught |
|---|---|---|
| `DIR=build; rm -rf "$DIR"`, `export OUT=dist && rm -rf $OUT/*` (AUR-A106) | Variables set earlier in the command or script are read, including `${X:?}` and `${X:-default}` | Unknown or command-output variables still ask. `D=$HOME; rm -rf "$D"` is now *blocked*, where before it only asked. The newest assignment counts. |
| `for f in build dist; do rm -rf "$f"; done` | A loop variable stands for the folder that holds all its words | A loop that includes `~` is blocked. Loops over `$(ls)` ask. |
| `T=$(mktemp -d); …; rm -rf "$T"` | A fresh temp folder may be removed again | — |
| `curl -X POST http://127.0.0.1:47231/…` (A101), Python `requests.post('http://127.0.0.1:…')`, a socket server on `('127.0.0.1', 8080)` (A103) | Requests that only go to this phone (localhost, 127.x, ::1, 0.0.0.0) or the local network (10.x, 192.168.x, 172.16–31.x, link-local, *.local) are allowed | One remote address among local ones, or code with no address at all, still asks. So does a request to the internet. |
| The word "telegram" or "discord" in a comment, string or file name (A104) | Only real use counts: `import`/`from` of the service's library, its client classes, or `require('discord.js')`-style | `import telegram`, `boto3.client(…)`, `discord.js` still ask |
| `kill 12345`, `kill $!`, `kill %1`, `kill -TERM $(cat server.pid)`, `pkill -f 'python3 server.py'` (A112) | Ending one process the task started is allowed | `kill -1`, `kill 0`, `kill 1`, `pkill python`, `pkill -f bridge.py` (the Aurora bridge), app names (`chrome`, `com.android.chrome`), `-u` user selection, and every kill in Android's shell (where a PID can be any app or Android itself) still ask |

## Validation

Host tests, all on the real code with Kotlin 2.2.0:

| Group | Checks | What |
|---|---|---|
| `cache` (new) | 31 | Breakpoint placement for both request shapes (incl. 30 parallel results); the miss explanation for every reason; what counts as a change (display-only fields don't, trailers, images and summaries do); trailer delivery; compaction in `toEntries` (summary replaces history, newest summary wins) and in the ring |
| `chatsearch` (new) | 54 | Documents from real messages (time stamps, tool times, attachments, thinking); all/any/phrase/regex, accent folding, whole words, exclusions; parts, tool wildcards, status; folder, project, title, id prefix, dates in every format; chat scope; sorting, paging, per-chat cap; all three outputs, snippets, context lines, transcripts, listing; 60,000 messages |
| `safety` → `GuardPrecisionTest` (new) | 51 | Evidence (chains, script lines, text rules, blocked commands, length); variables, `${X:?}`, `${X:-d}`, mktemp, for loops, and the dangerous versions (home, shared storage, reassignment, command output); local vs. remote requests in commands and code; service imports vs. words; narrow vs. broad kills, Android shell; the classics unchanged. The existing guard, read-only, checkpoint and ExecSafety suites all still pass. |
| `phone` (extended) | 33 new | Gates; multi-screen start; launch with resolved activity, `-W`, force-stop, APK path rules, clear data, package-name safety; bursts; check for healthy, crashed and black-screen apps; fuzz chunking, seed reproducibility, bounds, opt-in back; logcat filters; screens surviving a new tool object; stop one vs. all; pruning after a bridge restart; a main-screen dump discarded, remembered and not repeated, with taps at the background screen's real size |

The full host suite passed: 2,190 checks, no failures. Its log is `validation/all-kotlin-tests-1.19.0.log`.

## Limits

- The live view polls pictures through Shizuku. On a busy phone, expect about 1 fps for thumbnails and 3–4 fps in the big view, not a video stream.
- Frames per second are frames the hidden screen composed. A still menu correctly reads 0.
- `gfxinfo` jank figures are empty for games that draw with OpenGL or Vulkan directly.
- `fuzz` has no two-finger gestures, which the shell can't make.
- `/compact` summaries are only as good as the model writing them. A weak model may leave things out. The old messages stay in the chat, and `search_chats` with `include_current` can still find them.
