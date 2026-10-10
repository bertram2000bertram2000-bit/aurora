# Aurora 1.18.0 — the AI can open the files you attach

Goal of this release: **every file you attach reaches the AI, whatever the model**. Before, a zip (or any file type a model can't read natively) was refused with a red chip that said "Workspaces (next update) will let the agent open it with tools." That was a promise for a feature that was never wired to attachments. This release adds a tool, `read_attachment`, that opens such files in any chat, and the message is gone.

**What is and is not proven.** The reader logic, the tool's flow and the messages sent to each model are tested on a computer, against small stand-ins for the Android classes (see Validation). **The Android side has not been compiled against the SDK or run on a phone:** the chip label, the file embeds (`FileEmbeds.kt`), the paste action, `show_file`, the PDF page renderer and the real content resolver are compiled for the first time by GitHub's build, and PDF rendering has only been seen through a fake renderer. The embeds and `show_file` have no host tests at all. The host tests ran with Kotlin 2.0.21 (the compiler available here), not the project's pinned 2.2.0.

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

## Limits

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

## Validation

Host tests, all green: `backend-tests/run-kotlin.sh attachments` runs three programs, 126 checks.

| Program | Checks | What |
|---|---|---|
| AttachmentReadersTest | 66 | What a file is from its first bytes; paged text (windows, CRLF, empty files, long-line cuts, the character budget, lines past 100,000); page ranges; zip, tar (including long names), gzip entries; streaming XML (comments, CDATA, entities); docx, pptx, xlsx, odt and epub text; `checkAttachment`'s rule |
| AttachmentToolsTest | 48 | `read_attachment` end to end on file-backed attachments: listing and its paging, finding (newest name wins), text paging, binary refusal, zip, tar.gz, office files, refused formats, pictures, audio, PDF page selection. Large inputs: a 1.5-million-line text file, a 6 MB zip entry read from its end, a 5,000-entry listing, and the reply size cap. Android is stood in for by `backend-tests/attachments/StubsAndroid*.kt`, so the flow and messages are tested, not the rendering or the clipboard |
| TurnsAttachmentTest | 12 | What each model is sent for each file: a native file, or the note that names `read_attachment`; order; the no-tools note |

The whole host suite passes with this release: 1,820 checks, no failures, 35 programs. A planted bug in the page-range parser was caught by the tests, so the group can fail.

The Android-facing files (`AttachmentTools.kt`, the chip change, the `ChatSession` registration) type-check against the stubs with `Tools.kt`, but the APK build is the real check.
