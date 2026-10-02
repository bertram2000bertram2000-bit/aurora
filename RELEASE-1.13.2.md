# Aurora 1.13.2 — faster files, faster commands, more tools

Goal of this release: much faster file reading and writing and command start-up, more things the agent can reach, and no extra load on the phone. Speed now comes from removing repeated work and overlapping waits, and the pacing is decided from the phone's state instead of a fixed brake.

**What is and is not proven.** This was developed on a computer with no phone and no Android SDK. Every number below that says *emulated* comes from tests that reproduce the storage costs measured in your audit (about 0.19 ms per directory entry and 1.26 ms per file open on shared storage). They show that the new code does far less waiting. They are not benchmarks of your Galaxy Note 9. The Android build itself runs on GitHub (the build script below); if it reports a compile error, send `Downloads/aurora-build-errors.txt`.

## Install

Download `aurora-v1.13.2.zip` to Downloads, then paste this into Termux:

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.13.2*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```

It installs Node.js if Termux has none, saves your previous source in Downloads, pushes this one, watches the GitHub build and downloads the APK to `Downloads/aurora-apk/app-release.apk`. Install it over your current Aurora (same application ID, version code 34).

**You do not need to paste the Termux setup command again.** The first time Aurora talks to your old bridge (v3) it replaces it with v4 by itself, when no command is running, keeping the old one as `~/.aurora/bridge.py.prev` and putting it back if the new one does not start.

## Node.js

Your audit showed Node.js and npm missing. They are now handled three ways, so it does not matter which one you meet first:

- The build command above installs `nodejs-lts` when `node` is missing (it never blocks the build if that fails).
- The Termux setup command (Settings → Tools & terminal) now installs it too.
- The new `ensure_tools` tool installs it when you ask Aurora (“install node” or “install the toolbox”). By hand: `pkg install -y nodejs-lts`.

## New in 1.13.2

### Copy the answers of AI messages

Until now only code blocks had a Copy button; an AI answer itself could not be copied. Every text piece of an AI reply now has two ways to copy:

- **Tap the answer** to open options under it, the same way tapping one of your own messages does: **Copy** (the answer exactly as the model wrote it, Markdown included), **Copy plain text** (the same words without `#`, `**`, backticks or code fences; links become `text (address)`, list dashes become bullets, code is kept exactly) and, when the reply is split around tool calls into several text pieces, **Copy whole reply** (all of its text pieces, one blank line apart; tool calls and thinking are left out). The tapped option shows “Copied”. Tap the answer again to close the options.
- **Long-press the text** to select any part of it and use the system Copy bar (partial copy, “Select all”).

The text conversions are plain Kotlin and are tested (`backend-tests/reply/ReplyTextTest.kt`, 50 checks: marks, escapes, links with bold inside, nested lists, code that contains `**` and `#`, quotes, rules, tables, a 4,000-item reply, umlauts and emoji). The chat screen code that shows the options and the selection is Android UI code that could not be compiled or run here (no Android SDK): it only uses building blocks that the same screen already uses, but the first real compile is GitHub's, and the first real look is yours (see “Not verified”).

### Recursive search: guidance, and a hint when it is slow

Your latest audit (rounds 2 and 3) found that `rg -j7` and `fd` stay flat while the phone is busy (4.9 s and 1.1 s, unchanged as the load nearly doubled) and that single-threaded `grep -r` and `find` slow down with the load (75 s for a search that `rg` does in 4.9 s). Two small changes, advice only:

- The built-in instructions now tell the agent to use `rg` instead of `grep -r` and `fd` instead of `find` for big folders, to keep `grep`/`find` for one file or a small folder, and to say so when `rg` skipping hidden and `.gitignore`d files could change the answer (`--hidden --no-ignore` includes them).
- When a `grep -r`/`grep -R` or a `find` that only lists files runs 10 seconds or longer, the command result ends with one line saying how long it took and that `rg`/`fd` do the same search in parallel (`pkg install -y ripgrep fd`). It is not shown for fast runs, for `find` that runs or deletes something (`-exec`, `-delete`), or for anything else. About 40 command shapes are tested (recursive grep written in 12 ways, find as a listing, and the commands that must stay quiet).

I deliberately did **not** rewrite the agent's commands into `rg`/`fd` behind its back: `rg` skips hidden and ignored files and `grep -r` does not, so a silent swap could return a different answer from the one asked for. The pacing already works: `rg` follows `AURORA_JOBS`, which the governor sets from the phone's state, so on a busy phone Auto mode uses fewer search threads and Max speed overrides that. The load average on Android counts processes waiting on shared storage too, so a high number does not always mean the CPU is full.

Also from the audit: bugs 1, 2 and 4 were fixed in 1.12.5; the long wait before write commands (143 s of backup preparation) was addressed in 1.13 for writes; Termux's `$TMPDIR` guidance and output-truncation notices already exist; `ensure_tools` installs `ffmpeg`, `termux-api`, ImageMagick, `tesseract` and `yt-dlp`, which the audit still listed as missing. Unreadable folders still make a checkpoint refuse by design (it will not claim a safe restore it cannot give). A Debian environment (`proot-distro`) is not set up by Aurora.

## Fixed since 1.13.0

1.13.0 never produced an APK: the GitHub build stopped in its own tests (`backend-tests/run-kotlin.sh`, 8 checks in the checkpoint suite). Two real bugs were behind it, and both are fixed here.

1. **Checkpoints could not tell an unchanged folder from a changed one when Termux's tmp folder was missing.** After a command, the checkpoint code fingerprints the folder again, and it needed a temporary work folder for that. Without a `TMPDIR` it fell back to Termux's own tmp path, which only a user who can create `/data/...` can make. On the build machine (an ordinary user) that failed, the fingerprint came back empty, and every folder looked changed: the checkpoint was never dropped and a revert always said "approximate". On my own machine the tests ran as root, which can create that path, so they passed there. The work files now go to `TMPDIR`, else Termux's tmp, else beside the checkpoints (a folder the script has to write anyway). If no work folder can be made at all, the fingerprint is a value that never equals anything, so the result is "changed" and the checkpoint is kept, never "unchanged".
2. **`aurora-py` could print output in the wrong order.** Python holds `print()` output in a buffer when stdout is a file, while a program started by the code (`os.system`, `subprocess`) writes straight to the file, so its lines came out first. Output is now written through for the length of each call.

Why my tests missed them: I had run the suites as root and in a container that sets `PYTHONUNBUFFERED`. Both are now removed from the way they run, and the full run was repeated as an ordinary user with an empty environment, which is how GitHub runs it. New tests reproduce both bugs (a `TMPDIR` that can never be created; output ordering with child processes). Against the 1.13.0 files the checkpoint tests fail 12 checks as an ordinary user; with the fix they all pass.

## What changed

### Speed

| Area | Change | Evidence |
|---|---|---|
| Adaptive governor | One policy decides how many workers and what priority commands get, from screen state, temperature, battery, battery saver and memory: burst (screen off, cool), balanced (screen on), gentle (hot, low battery, battery saver, low memory). Hard limits for a very hot or nearly empty phone apply in every mode. Settings → **Performance**: Auto, Max speed, Gentle. Commands see `AURORA_JOBS` / `AURORA_TIER`; make, cmake, cargo, Go, OpenMP, BLAS and ripgrep follow them. Up to 12 permits at the command gate instead of a blanket two. | Policy and shell-prelude tests (nice values inherited by children, nested wrappers, `set -u`, missing `renice`). |
| Checkpoints (the “saving…” pause before a command) | The tree is walked once instead of three times, in parallel, and the archive is built in parallel parts. Read-only work still skips all of it. | Emulated FUSE costs, 2,400 files: 1.12.5 flow 7,484 ms → 1 job 6,614 ms, 2 jobs 3,346 ms, 4 jobs 1,889 ms, 8 jobs 1,222 ms. The gain depends on how many jobs the governor grants. |
| Directory walks and search | Parallel canonical walk (same files, same order). | Emulated 0.3 ms/entry, 2,400 files: 1,039 ms → 538 ms with 2 threads. Listing 2,441 entries at 0.19 ms/stat: 743 ms → 179 ms. |
| **File read and write** | When All files access is on and the workspace is a real folder, `read_file`, `write_file`, `edit_file`, `list_dir` and `find_files` use direct file access instead of the folder-picker provider. The provider does a whole-folder query per path segment plus a Binder round trip each; the direct path does one stat per segment and one open. Result lines end with `· fast`. | Operation counts for an edit on a path 7 folders deep with 400 entries beside each folder: provider path = 7 queries scanning 2,807 entries + 2 opens; direct path = 7 stats + open/read + open/write. Counts, not timings. |
| Undo bookkeeping | Marking a change as applied no longer rewrites the saved backup. | 2 MB backup, measured on the development computer (not the phone): 3.49 ms → 0.41 ms. |
| Bridge v4 | Commands start as a plain `bash -c` with an environment captured once from your login profile (re-captured when a profile file changes, or after 30 minutes), instead of a full login shell per command. Falls back to the old behavior if the capture fails. | Emulated: with 0.8 s of profile scripts, 4 commands took 3,235 ms on v3 and about 20–30 ms on v4. What your real Termux profile costs per command is unknown until measured on the phone. |
| Background jobs | Detached jobs keep a small niceness floor so they cannot starve the phone. | Job tests. |

File reading and writing stays as safe as before: names are checked, symlinks are never followed, files are opened with no-follow, new files are created exclusively, and every change keeps its previous bytes for Undo. Case-only renames (`a.txt` → `A.txt`) are handled explicitly. Without All files access, the old provider path is used unchanged.

### New tools

| Tool | What it does | Asks? |
|---|---|---|
| `screen_ui` | Reads the screen as text (labels, kind, on/off, position of every item) and operates it through Shizuku: `tap` by text, id or coordinates, `long`, `swipe`, `scroll`, `type`, `key` (back, home, enter, paste, power, notifications …), `open_app`, `url`, `wait`, `wait_for`. Up to 40 steps in one call, one approval; blind steps are sent to the shell as one script. Stops at the first failing step and shows the screen as it is. Password fields never reach the model. | Like other phone-control commands: asks in Ask and Auto-edit, runs in Full auto, blocked in Read-only. |
| `phone` | Termux:API: battery, Wi-Fi, volume, sensors, notification, toast, vibrate, speak, torch, brightness, volume levels, clipboard, camera photo, contacts, text messages, call log, send SMS, media scan. | Battery/Wi-Fi/volume/sensors: no. Notification, torch and similar: like file edits. Clipboard, contacts, messages, call log, photo: **always**. Sending an SMS: **always, even in Full auto**. |
| `ensure_tools` | Checks, and with `install=true` installs, a toolbox with Termux package names: node, ffmpeg, imagemagick, tesseract, poppler (PDF), zip, wget, openssl, gnupg, cmake, sqlite, ssh, rsync, termux-api, numpy + Pillow, requests + beautifulsoup4, yt-dlp, pandas. One failure does not stop the rest; failures show the reason. | Checking: no. Installing: like commands. |
| `aurora-py` (inside `run_command`) | A Python interpreter that stays alive between calls: imports and loaded data are paid for once (`aurora-py -c 'df = pd.read_csv(...)'`, later `aurora-py -c 'df.describe()'`). Time limit per call, `--reset`, `--stop`, idle exit after 30 minutes, private socket. | Same as `run_command`. |

`screen_ui`, `phone` and `ensure_tools` add about 3,900 characters (roughly 1,000 tokens) of tool descriptions to each request; providers that cache the tool list charge that once.

## Things you need for the new tools

- `screen_ui` needs Shizuku running and permitted (as for `run_system_command`). It reads the screen with `uiautomator dump`; secure screens, a locked phone, or another tool already using UiAutomation can make that fail, and the tool says so. `type` can only enter ASCII; for other text it tells the agent to use `phone` `clipboard_set` and the `paste` key.
- `phone` needs the `termux-api` package (`ensure_tools` installs it) **and** the Termux:API Android app, from the same source as Termux. Without the app, calls time out and the tool says why.
- `ensure_tools` needs network access from Termux and a working `pkg`.

## Not verified

- The chat screen's new copy options (tap options, long-press selection) are Compose code that was not compiled or run here. If GitHub's build reports a compile error in `ChatScreen.kt`, send `Downloads/aurora-build-errors.txt`. One thing to look at on the phone: whether a tap on an answer opens the options without fighting the long-press selection.
- No Android device or emulator was available. Nothing here was run on a phone: not the direct file layer, the governor's real sensors, the screen reading against real `uiautomator` output, Termux:API, or the bridge update on Termux. `screen_ui` is tested against hand-built XML in uiautomator's format, with the on-device filter (`sed`) executed for real.
- The Termux package names in `ensure_tools` come from your audit's own install list and my knowledge of the Termux repository; there was no network access to Termux's mirrors to check them. If one is wrong, that tool reports the failure with apt's message instead of stopping.
- The release build (`gradle :app:assembleRelease`) was not run here (the SDK and Maven hosts were not reachable). The new Android-facing files were compiled against stand-ins of the app's real model and tool-framework files; the one file that touches Shizuku and Termux directly (`AndroidPhoneBackend`) only had to compile.
- Emulated numbers assume the audit's FUSE costs and do not include heat or other apps. Expect gains smaller than the best emulated figures when the governor grants fewer jobs.

## Validation

All of these run in the GitHub build before the APK is compiled (a failing test stops the build and prints which one):

- `backend-tests/run-kotlin.sh`: 1,132 checks in 22 groups, including the guard and checkpoint suites, the slow-search hint and the copy-text conversions, search, governor and shell prelude, jobs, direct file layer and file tools (both modes compared on the same trees, symlink escapes, FIFOs, case renames, undo), Termux bridge (including the update of a real v3 bridge to v4 and both rollback cases, the setup command, Node.js in it), and the three new tools against a scripted phone.
- `backend-tests/pysession_test.py`: 36 tests of `aurora-py` with real processes (state persistence, capture of child processes, timeouts that `except Exception` cannot swallow, concurrency, idle exit, socket permissions).
- `backend-tests/bridge_memory_test.py`, `search_setup_test.py`, `search_launcher_test.py` and the Java process tests as before.

Logs of this run are in `validation/`. They were produced as an ordinary (non-root) user with an empty environment, like GitHub's build machine.

## Suggested checks on the phone

1. Install and open Aurora, then Settings → Tools & terminal. The line “Aurora bridge running in Termux” shows the bridge version; after the first contact it should change from (v3) to (v4) within about a minute (tap Test to refresh).
2. Settings → Performance: leave Auto, run a `grep -r` over a big folder with the screen on, then again with Max speed.
3. In a workspace, ask Aurora to edit one line of a file; the result line should end with `· fast`.
4. Ask “install node” and approve; then “what is on my screen?” (needs Shizuku).
5. Tap an AI answer: Copy, Copy plain text (and Copy whole reply when the reply had tool calls between its text) should appear under it. Paste somewhere to compare. Long-press a few words in an answer to select and copy part of it.
6. If anything misbehaves: Settings → Debug log, and the old bridge is at `~/.aurora/bridge.py.prev`.
