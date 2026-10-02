# Aurora 1.12.4

Two things you asked for, and one safety hole found on the way:

1. **`read_only` could write, and nothing checked it.** It is now checked before and after the command.
2. **Every command and tool path was reviewed for speed, stutter and heat.** Eight things changed; each one lists what it was measured with.
3. **A wrapper with options hid the real command from the safety guard.** `timeout -k 2 5 rm -rf ~` was not blocked. Fixed for 25 wrapper shapes that slipped through.

This supersedes 1.12.3 and includes everything in it. **Nothing here was measured on your phone.** The numbers come from a computer (a faster one, with faster storage), so read them as ratios, not as seconds you will see.

## 1. `read_only` is checked, not trusted

**Before (1.12.3):** the AI could add `read_only: true` to any command. Aurora then skipped the safety snapshot and believed it. If the command wrote anyway, the change could not be undone, and nothing noticed.

**Now:** every command is sorted into one of three groups before it runs.

| What Aurora finds in the command | What happens |
|---|---|
| Everything in it only reads (`grep`, `ls`, `cat`, `git status`, `find` without `-delete`, `awk` that only prints, `curl` to the screen, `sqlite3 -readonly`, `pip list`, …) | No snapshot, as before. Fast. |
| It plainly writes (a `>` into a real file, `rm`, `mv`, `sed -i`, `tar x`, `git commit`, `pip install`, …) | `read_only` is **ignored**. The normal snapshot is made first, the AI is told why, and the chat is marked as not trusted. |
| It runs a program or script whose effect can't be seen from the text (`python3 x.py`, `make`, `./run.sh`) | The claim is accepted, then **verified**. Working folder up to 8 MB: a real snapshot, so Undo works. Bigger: Aurora leaves a marker and afterwards lists the files changed since (`find -newer`). |

After a command whose claim was verified and found false:
- the card shows **⚠ changed files**,
- the AI gets a WARNING listing up to 20 of the changed files,
- `read_only` is ignored for the rest of **that chat**: later commands are saved first.

The "not trusted" mark is kept in memory for the chat. Closing the app or starting a new chat starts clean.

Also decided on the safe side: if a snapshot can't be made (no space, not allowed), a read_only command falls back to watching instead of being refused; a command that is not read_only is still refused without a snapshot, as before.

**Limits you should know**
- On a big folder the watch **reports, it cannot undo**: nothing was copied. It exists to catch a wrong claim and stop trusting the AI's flag, not to prevent the write. Prevention would need a sandbox, and Termux without root has none (no mount namespaces; making files read-only would change their metadata and could leave them locked; `proot` is far too slow). This is reasoned, not tried on a phone.
- It covers what the old snapshot covered: the working folder and the files named in the command. A script that writes somewhere else (say `~/.config`) is not seen. Folders skipped as before: `node_modules`, `.gradle`, `build`, `__pycache__`, `.venv`, `venv`, `.cache`, `.pytest_cache`, `.mypy_cache`, `.next`, `.dart_tool`, and `.git/index`.
- False alarms are possible: something else writing in the folder while the command runs (a sync app, another job) looks like a violation. The cost is only that `read_only` stops working for that chat.
- Big folders are remembered for 10 minutes so the size check isn't repeated; the check itself is limited to 3 s, the scan to 20 s, and both run at low priority (`nice`).

Aurora's instruction to the AI was rewritten to match: it says the claim is checked, ignored for plain writes, and lost for the chat if wrong.

## 2. Speed, stutter and heat

Measured on a computer unless stated.

| Path | Before | Now |
|---|---|---|
| **Safety guard** (runs for every command) | A 60 KB script took 99 ms cold, 77 ms warm. | 22 ms cold, 17 ms warm (about 4 to 5 times faster). A quick check skips regular expressions that can't match, and the guard looks at one command once instead of three times (cached). Reading the guard and scripts no longer happens on the screen's thread. |
| **Read-only programs** | Many harmless programs counted as "may write" and got a snapshot. | More are recognised as reads (`zcat`, `readelf`, `nm`, `ldd`, `awk` that prints, `sed -n`, `unzip -l`, `tar t`, `git` read commands, `curl` to the screen, `pip`/`npm` listings, and others), so they skip the snapshot. In a comparison over 160,000 random generated commands, 2,173 moved from "may write" to "reads" and 22 moved the other way (random words, so this is not a share of real use). |
| **`read_only` on a program, big folder** | A full snapshot: 356 ms and about 190 MB written for a 12,000-file test folder. | Watch mode: 54 ms and nothing written. Medium folder (3,000 files, 24 MB): 143 ms to 29 ms. A folder up to 8 MB is still saved (about 50 ms for a 1 MB project), so Undo works. |
| **Heavy safety scripts** | Several tool calls at once could each save a folder at the same time. | At most 2 at a time. |
| **Termux bridge** | One health request before **every** command. 10 commands = 10 requests. | One per 30 s. 10 commands = 1 request. A stopped bridge is noticed on the very next command, and a command is never run twice or lost when that happens. |
| **Waiting on a background job** | 41 process starts in 5 seconds of waiting (a sub-shell, `cat` and `grep` every second). | 11: only `sleep`. The check uses shell built-ins. A dead-but-not-collected (zombie) job still reads as gone. |
| **Web search** | A sleeping SearXNG held every search for about 3.2 s while it started (measured against an instant fake Termux; slower on a phone). The engines ran one after the other, so a hung engine cost its whole 15 s before the next was tried. | The search returns at once and SearXNG starts in the background for a later search. A slow engine is joined by the next one after 3 s; the first real answer wins and the rest are cancelled, so a slow engine no longer holds the answer up and nothing is sent to every engine in the normal case. Reading the result pages (regular expressions over up to 3 MB) now happens off the screen's thread, for `web_search` and `web_fetch`. |
| **Stop on file tools** | Stop did not stop a file search: 1,128 more files were opened in the 600 ms after it. | At most 8. `list`, `read`, `find` and `search` (workspace and device) are interrupted at once; **writes are never interrupted**, a half-written file is worse than a late one. |

Looked at and left alone: the Python bridge in Termux (changing it risks your Termux connection), place search (its parsing already runs off the screen's thread), file tools that already run in the background.

## 3. Safety fix: wrappers with options

The guard looked for the command at the start of the line and skipped a few wrapper words (`nice`, `time`, `timeout 5`, …). A wrapper **with an option** confused it: `-k` was taken for the command and the real one was never read.

**Before:** for `rm -rf ~` and `rm -rf /storage/emulated/0`, which are blocked, 21 of 30 wrapper shapes gave **ALLOW**: `nice -n 10`, `ionice -c 3`, `time -p`, `timeout -k 2 5`, `timeout -s KILL 5`, `timeout --signal=KILL 5`, `env -i`, `env -u FOO`, `command -p`, `exec -a x`, `stdbuf -oL`, `xargs -n 1`, stacked ones, and more. Four more (`sudo -u root`, `sudo -E`, `doas -u root`, `setsid -w`) dropped from blocked to a plain question.

**Now:** all 30 give the same answer as the bare command. `sudo`, `nohup` and `setsid` still add their own "ask". Also: `awk -p`, `--profile`, `-o`, `--pretty-print`, `--dump-variables` (they write files) are no longer treated as reads.

Across about 160,000 generated and sample commands compared with 1.12.3, **nothing that was blocked or asked became allowed**; 4 went from allowed to ask.

## What was tested, and what was not

Tests are plain Kotlin programs compiled with `kotlinc` against stand-ins for Android; a real `bash` stands in for Termux. **GitHub's build does not run them** (it runs `backend-tests/run.sh` and the Python tests). They are in `backend-tests/`.

| Suite | Checks | Covers |
|---|---|---|
| `safety/CommandGuardTest` | 130 | the guard, now including 30 wrapper shapes × 3 targets |
| `safety/ReadOnlyGuardTest` (new) | 218 | read / write / unknown classification |
| `safety/CheckpointTest` | 59 | snapshot, seal, revert, and the new watch mode |
| `safety/ExecSafetyTest` (new) | 58 | the whole `read_only` flow against real bash |
| `jobs/TermuxJobsTest` | 51 | job scripts, now also with no `cat`/`grep` available and a zombie runner |
| `termux/TermuxBridgeTest` (new) | 14 | `Termux.kt` itself against a fake bridge |
| `search/HedgeTest` (new) | 16 | engine hedging and cancellation |
| `search/SearxngWarmTest` (new) | 10 | SearXNG never blocks a search |
| `search/FastSearchTest` (new) | 7 | Stop interrupts a search |
| `provider/UsageMathTest`, `jobs/BgJobTest`, Java and Python suites | all pass | unchanged code |

I also broke the new code on purpose to check the tests notice: trusting the claim on writers, never checking unknown programs, removing the "not trusted" mark, and removing zombie detection each made tests fail.

**Not verified**
- Nothing ran on a phone. Android classes were not available, so `Termux.kt`, `WebTools.kt`, `Searxng.kt` and `Hedge.kt` were compiled against stand-ins and the real project files around them; the edits in `WorkspaceTools.kt` and `DeviceTools.kt` were checked as the same code pattern in isolation. **The first real compile of those two is GitHub's build.**
- `FindPlacesTest` could not run here (it needs the real `org.json`); the code it covers is unchanged.
- `BgJobTest` was already out of date in 1.12.3 (two lines); fixed.

## Files

Changed: `safety/CommandGuard.kt`, `safety/CheckpointScripts.kt`, `safety/ExecSafety.kt`, `tools/TerminalTools.kt`, `tools/WorkspaceTools.kt`, `tools/DeviceTools.kt`, `tools/DurableCommand.kt`, `tools/WebTools.kt`, `tools/FastSearch.kt`, `service/Termux.kt`, `service/TermuxJobs.kt`, `service/Searxng.kt`, `session/Prompts.kt`, `app/build.gradle.kts` (version 1.12.4, code 30), `README.md`, `build-in-termux.sh`.
New: `safety/ReadOnlyTrust.kt`, `tools/Hedge.kt`, `RELEASE-1.12.4.md`, and the tests above.
