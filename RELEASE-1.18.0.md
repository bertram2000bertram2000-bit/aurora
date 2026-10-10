# Aurora 1.18.0 — the AI can open the files you attach

Goal of this release: **every file you attach reaches the AI, whatever the model**. Before, a zip (or any file type a model can't read natively) was refused with a red chip that said "Workspaces (next update) will let the agent open it with tools." That was a promise for a feature that was never wired to attachments. This release adds a tool, `read_attachment`, that opens such files in any chat, and the message is gone.

**Build fix (this build).** An earlier build of this release failed to compile: a comment in `InputBar.kt` contained `image/*`, and in Kotlin `/*` inside a block comment opens a second, nested comment. That comment never closed, so the compiler swallowed the rest of the file and reported every function in it as missing. The comment is reworded, and the same check was run over every Kotlin file in the project (no other file has the problem).

**What is and is not proven.** The reader logic, the tool's flow and the messages sent to each model are tested on a computer, against small stand-ins for the Android classes (see Validation). **The Android side has not been compiled against the SDK or run on a phone:** the chip label, the file embeds (`FileEmbeds.kt`), the paste action, the context ring and its sheet (`ContextRing.kt`), `show_file`, the PDF page renderer and the real content resolver are compiled for the first time by GitHub's build, and PDF rendering has only been seen through a fake renderer. The embeds and `show_file` have no host tests at all. The host tests ran with Kotlin 2.0.21 (the compiler available here), not the project's pinned 2.2.0.

## Install

Download `aurora-v1.18.0.zip` to Downloads, then paste this into Termux:

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.18.0*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```

It installs Node.js if Termux has none, saves your previous source in Downloads, pushes this one, watches the GitHub build and downloads the APK to `Downloads/aurora-apk/app-release.apk`. Install it over your current Aurora (same application ID, version code 40).

## The zip message, explained

It lived in `checkAttachment` (`model/Providers.kt`). Attachments were checked against the model's inputs: text always went through, images and PDFs were blocked when the model couldn't read them, and any other file type (zip, docx, unknown) got the "Workspaces (next update)" block. "Workspaces" here means the folder feature Aurora already has, which gives the agent tools over a folder you pick. The promise was that attachments would later be handed to that machinery. It never was, so the chip blocked sending and pointed at a release that did not come. Attachments never went into the folder either, so even in a chat with a folder the agent had no way to reach a zip you attached.

## New in 1.18.0

| What | Behaviour |
|---|---|
| **`read_attachment` tool** | Available in every chat, with or without a folder, and needs no approval (it only reads what you attached). Without `name` it lists the chat's attached files. With `name` it opens the file (see the table below). |
| **Automatic routing** | A file the model can't read natively is no longer refused. The model receives a line naming the file, its type and size, and telling it to call `read_attachment`. This applies to every provider (Anthropic, OpenAI-compatible, Responses, Gemini). |
| **PDFs for any model** | A model with PDF input still gets the PDF as before. A model with only image input gets the pages as pictures through the tool. A text-only model still can't take a PDF, and the chip says so. |
| **File chips** | A zip shows `ZIP`, a Word file `DOCX` and so on, instead of a generic `FILE`. |
| **No-folder prompt** | The system prompt of chats without a folder names `read_attachment`. |
| **`show_file` tool** | The AI can send you a file from the chat's folder (`path`) or one you attached (`name`), of any type, and it appears under its tool card as an embed. A zip, PDF, Word file or anything else shows as a card with a coloured type badge, its name and size, and **Open** and **Share** buttons. A picture, or an edited photo, shows as a preview you can tap to open. The file is copied into the app's storage first, so the card still works if the original moves. |
| **Context ring** | A small ring in the top-right corner of the chat fills as the conversation uses up the model's context window, and turns amber at 60% and red at 85%. Tap it for the breakdown (see Context ring below). |
| **Paste an image** | The attach menu has a Paste tile. It takes the image on the clipboard and attaches it, like a picked photo. If the clipboard holds no image, Aurora says so. |

What `read_attachment` opens:

| File | Result |
|---|---|
| Text and code (any extension that is text) | Lines with numbers, paged with `start_line` and `max_lines` |
| zip | Entry list with sizes, paged with `start_line`; `path` returns one entry's text, paged the same way |
| tar, tar.gz, tgz | Same as zip |
| gzip (single file) | Its text |
| docx, pptx, xlsx, odt, ods, odp, epub | Text. Excel keeps cell addresses (`A1: value`); pptx gives slides in order; formulas show their saved values |
| PDF | Page pictures (`pages`, e.g. `1-5`, up to 8 per call; the first 5 by default) |
| Pictures and audio/video | Not opened (pictures are already sent with the message) |
| 7z, RAR, older .doc/.xls/.ppt | Refused with what to do instead |

The tool never writes anything. Files are copied once into the app's cache so the readers can seek in them.

## Context ring

The ring shows how much of the model's context window the chat is using. Its number is the percent used (`<1` for a sliver; tokens when the model didn't report a window size; a dash before the first reply). It appears once a chat has messages.

**Where the number comes from.** Not from counting text. Every provider reports the size of each request it receives, so the last request's input plus the reply it produced is exactly what the next request starts from. After a rewind the last remaining reply decides, so the ring goes back down with the chat. The window size is the model's `contextTokens` from the model list (OpenRouter and others report it); a model without one gets a plain token count and no fill.

Tapping the ring opens a sheet with four parts:

| Part | Shows |
|---|---|
| **Window** | Percent and tokens used of the window, a stacked bar and legend for the last request: read from cache, written to cache, new input, the last reply, and what is free. A hint appears in amber and red. |
| **Cache** | Hit rate across the chat, hit rate of the last request, tokens read from and written to the cache, and what the cache saved against full input price (at the current model's list prices; requests by a different model are not priced with them). |
| **This chat so far** | Requests, input and output tokens, and cost. The cost is the provider's when it reports one, `≈` when any request was priced from list prices, and "API value" for a subscription model (ClinePass). |
| **Recent requests** | The last 12 requests, newest first: input, cache share, output, cost (and the model, if the chat used more than one). |

The totals add up every reply that is still in the chat, so rewound requests drop out; the Usage screen keeps the permanent log of everything that was spent.

## Limits

- The ring's fill is only as good as what the provider reports. A server that sends no usage (some local ones) leaves the ring empty with a dash, and the sheet says why.
- The fill is the size at the last reply. Text you have typed but not sent, and a request still in progress, are not in it yet.

- **No size limit.** A file, zip entry, tar entry or office file of any size can be read. Nothing is refused for being big.
- Text is read a page at a time: up to 2,000 lines (`max_lines` can ask for up to 5,000), and a page stops at about 48,000 characters so it fits in one reply. The reply says where the next page starts.
- A line longer than 2,000 characters is cut, and the reply says how many characters were cut.
- Archive listings are paged the same way, with `start_line` as the entry number.
- Reading a zip or tar entry, a gzip file, or a Word, Excel, PowerPoint or OpenDocument file writes a plain-text copy into the app's cache, once, and pages from that copy. A large file therefore uses disk space about the size of its text. Nothing cleans that cache up yet.
- Audio and video are not opened. 7z and RAR have no reader in the app.
- `show_file` copies each file into the app's storage (`shared/`), so a shared file takes its own disk space. Nothing cleans that up yet. Open and Share go through the app's FileProvider, and a file with no app that can open it gets a message instead.
- Images can be pasted into the message box from the keyboard (for example Yandex's clipboard strip, or a GIF or sticker picker) or from the Paste tile. The message box is now a native text view, which is the only way for a keyboard to deliver an image. Keyboards that offer only text, and text pasted as before, are unaffected. The keyboard path is not host-tested, and the new text box has not been run on a phone yet.
- PDF pages are pictures, so the model reads them the way it reads a photo of a page. Scanned and text PDFs both work, if the model reads images well.
- Excel charts, images and comments are not read; formulas are not recalculated.
- Pages render at about 1200 px wide, capped at 1800 px tall, as JPEG at quality 85.
- Rendered pages are kept in the app's files folder, as screenshots are; nothing cleans that folder up yet.

## More phone control, approval buttons, bridges that start themselves

- **Touch input in `screen_ui`.** New steps: `hold X Y [ms]`, `double_tap X Y`, `drag X1 Y1 X2 Y2 [ms]` (press, hold, move: reorder a list, move an icon), raw `touch down|move|up|cancel X Y` for any one-finger path, positions as percentages (`tap 50% 90%`), `combo ctrl+a` (keys pressed together), `clear` (empties the focused text field) and `aurora` (brings Aurora back to the front). They go through Shizuku's `input` command. Not possible from the shell: pinch and other two-finger gestures. Each raw touch event is its own command (about 0.2 s), so long drawn paths are slow; `double_tap` is two quick taps and some apps will not count it.
- **New tool `device_control`.** Wi-Fi, Bluetooth, mobile data, airplane mode, Do Not Disturb, brightness, rotation lock, volume per stream, screen on/off, stay-awake, system animations (off makes `screen_ui` steadier), force-stop an app, which app is in front, and screen info. Wi-Fi, mobile data and airplane mode always ask (blocked in read-only mode) because they can cut Aurora off from the model; the other changes follow the command rules; reading never asks. Aurora cannot force-stop itself. Only fixed words, numbers in a range and strict package names reach the shell.
- **Accept and Deny on the approval notification.** The notification (shown only while the app is off screen) now expands to show what is about to run, with Deny and Accept buttons. Accept asks for the phone to be unlocked first. The lock screen shows only the title. Each waiting request has its own notification, so answering one leaves the others. If the app was closed and nothing is waiting any more, a button just removes the notification. Questions from the agent keep the old tap-to-open alert.
- **Bridges start when Aurora opens.** On opening, the Shizuku bridge is connected in the background (if permission was granted) and the Termux bridge is started through Termux's "run commands" permission if it is not answering (only if Termux was set up before). Runs at most once a minute and only logs on failure. If the permission is off, you still need to open Termux once.
- **Background screen (`background_display`).** An invisible second display created inside the Shizuku bridge. `start` opens it (720x1280 by default) and returns its number N; `screen_ui` with `display=N` then opens apps on it (`am start --display N`) and sends every tap, swipe, key and text to it (`input -d N`), so the app runs out of sight while Aurora stays in front. `look` (and every `screen_ui` call with `display`) returns a picture of it, taken from the display's own image buffer, so no second screenshot permission is involved. `stop` closes it and everything on it. It also sets the developer setting `force_resizable_activities` while open (so apps that are not resizable still start on a second screen) and puts the old value back on stop.
  - **Not run on a phone.** Creating a display as the shell user needs Android's hidden DisplayManager constructor and a context that reports the package `com.android.shell`, both reached by reflection (`VirtualDisplayHost.java`); it tries three flag sets (trusted, trusted-minimal, plain) and reports what Android said if all are refused. The Java was compiled here only against hand-written stubs of the Android classes, so the APK build is its first real compile and a phone its first real test. If your phone refuses, `start` says so and nothing else changes.
  - Reading the text of the background screen uses `uiautomator dump --display N`, which not every Android version supports; when it fails the picture is still returned and taps use coordinates of the real display size.
  - Some apps refuse to run on a second screen or show a black picture (video, DRM, secure windows). The display ends when Aurora's Shizuku bridge restarts.

Host tests: `phone` group (ScreenUiTest, PhoneToolsTest) extended, new `approval` group (ApprovalNoticeTest). The notification, the receiver and the start-up code are Android-only and have not run on a phone; the APK build is their first compile.

## No step limit; a loop guard instead

- The 60-step cap per run is gone. A run now goes on as long as the model has work to do.
- In its place, a loop guard stops a run when the model makes the **same tool call (same tool, same arguments) 50 times in a row**, or alternates between the same two steps 50 times. Anything different in between starts the count again; polling a background job (`job_output`) is exempt. The chat then shows "Stopped: it made the same … call 50 times in a row, which looks like a loop", and sending a message continues with a fresh count. Host tests: `backend-tests/run-kotlin.sh loopguard`.

## Validation

Host tests, all green: `backend-tests/run-kotlin.sh attachments` runs three programs, 126 checks.

| Program | Checks | What |
|---|---|---|
| AttachmentReadersTest | 66 | What a file is from its first bytes; paged text (windows, CRLF, empty files, long-line cuts, the character budget, lines past 100,000); page ranges; zip, tar (including long names), gzip entries; streaming XML (comments, CDATA, entities); docx, pptx, xlsx, odt and epub text; `checkAttachment`'s rule |
| AttachmentToolsTest | 48 | `read_attachment` end to end on file-backed attachments: listing and its paging, finding (newest name wins), text paging, binary refusal, zip, tar.gz, office files, refused formats, pictures, audio, PDF page selection. Large inputs: a 1.5-million-line text file, a 6 MB zip entry read from its end, a 5,000-entry listing, and the reply size cap. Android is stood in for by `backend-tests/attachments/StubsAndroid*.kt`, so the flow and messages are tested, not the rendering or the clipboard |
| TurnsAttachmentTest | 12 | What each model is sent for each file: a native file, or the note that names `read_attachment`; order; the no-tools note |

The new `context` group (`backend-tests/run-kotlin.sh context`, one program, 57 checks) covers the context ring's numbers: the fill from the last request, the 60% and 85% thresholds, rewinds, unknown and zero windows, requests that report no size, cost totals with estimates and subscriptions, the cache saving, and the recent list. It runs on the real `ContextStats.kt`. The drawing of the ring and the sheet is Compose code with no host test.

The whole host suite passed with the 1.18.0 attachments work: 1,820 checks, no failures, 35 programs. A planted bug in the page-range parser was caught by the tests, so the group can fail.

The Android-facing files (`AttachmentTools.kt`, the chip change, the `ChatSession` registration) type-check against the stubs with `Tools.kt`, but the APK build is the real check.
