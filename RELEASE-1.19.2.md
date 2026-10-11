# Aurora 1.19.2: cache, background screens, bridges at start, and the guard's false alarms

**What is and isn't proven.** The Kotlin logic is tested on a computer with Kotlin 2.2.0. The whole host suite passes: 2,470 checks (`validation/all-kotlin-tests-1.19.2.log`). The safety group alone has 822 checks (`validation/safety-1.19.2.log`). The bridge's new Java (`InputInjector`) was type-checked against stand-ins for the Android classes. **Not compiled here:** the Compose live view, the view model, the bridge starter and the providers' request code. GitHub's build compiles them first, and your Note 9 runs them first.

## Install

Download `aurora-v1.19.2.zip` to Downloads, then paste this into Termux (only the line itself):

```
Z=$(ls -t ~/storage/downloads/aurora-v1.19.2*.zip | head -1); T=$(mktemp -d ~/aurora-build.XXXXXX); unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z"; rm -rf "$T"
```

Install `Downloads/aurora-apk/app-release.apk` over your current Aurora (version code 43). The Shizuku bridge restarts by itself with the new version (it has new calls).

## 1. Prompt cache

The misses in the EMHQ chat (DeepSeek V4.1 Flash on OpenCode Go) came in runs: 7–18% cached, about the size of the system prompt and tools, then 97–99% again. Nothing Aurora tracked had changed, so the sheet blamed the provider. Two things in Aurora could still change an early part of the request without the miss detector noticing, and both are fixed. The rest is made visible.

| Change | Why |
|---|---|
| **Attached files are frozen at first use.** The first time an attachment goes into a request, Aurora copies it into its own storage (`attachment-snapshots/`) and from then on sends that copy. | Every request used to re-read an attached file where it lives. A file that changes on disk during the chat changed one of the first messages of every later request: a log the game keeps writing, a source file the agent edits, a save file. The cache then ended right there, around the first message. The detector couldn't see it, because the message (file name and address) stayed the same. |
| **Pictures are sent with `detail: "high"`.** | With the default "auto", a server may choose a picture's resolution from how many pictures the request has. Adding one would then re-encode all the earlier ones. |
| **The upstream server is fingerprinted.** It looks at the shape of the usage report, the model name and the form of the reply id. A change shows as the new miss reason **route**: "answered by a different upstream server". | OpenCode Go moves DeepSeek between upstream stacks with separate caches. Aurora already sends the session header that asks it to stay on one, but the gateway decides. Now you can see when that is the cause. |
| **Every miss says where the cache stopped** ("inside the system prompt and tools", or "at about message 12 of 80 (the reply with screen_ui)"), and whether the request ended with new tool pictures. | So the next miss tells us its cause from one screenshot. |

Old attachments are copied the first time the chat sends them after this update. That request can miss once, then it stays stable.

## 2. Background screens

| Change | Details |
|---|---|
| **Native resolution** | A new screen gets the phone's own resolution and density (1080x2220 at 420 dpi on a Note 9 at FHD+), not 720x1280 at 240. |
| **Landscape apps fill the screen** | After a launch, Aurora checks the picture twice, half a second apart. If the app is a full-width band with black above and below, it turns the screen to landscape in place (the app keeps running). New `background_display rotate` action, and a Rotate button in the live view. |
| **Live view uses the whole phone** | A landscape screen is shown turned a quarter, so it uses the full height. The picture is sharper (1280 px, 5 per second). |
| **Touch actually works** | Taps, holds and swipes (drag on the picture) go straight to the bridge as real touch events, a Binder call each. Before, every tap started Android's `input` program (half a second or more), and errors were thrown away. A failure now shows in red under the picture. |
| **Buttons** | Back is a real key event on that screen. "Home" did nothing, because a background screen has no home screen. It is replaced by **Restart app** (force-stop and start again on that screen). |
| **Easier for the model** | Its pictures carry a magenta grid labelled in the screen's real pixels, so it reads tap positions off the labels instead of guessing a scale. Taps hold for 80 ms, so game engines that ignore a zero-length `input tap` see a real press. Swipes, scrolls, long presses and keys on a background screen go the same direct route. |

## 3. Bridges start when Aurora opens

- **Shizuku bridge.** Shizuku hands its connection to the app a moment after the screen starts. Aurora asked right away, got "not running", and didn't try again for a minute. Now it listens for Shizuku: it connects as soon as Shizuku is there (at start, or later if you start Shizuku while Aurora is open) and as soon as the permission is granted.
- **Termux bridge.** Aurora started it inside the start command's own process group. When the start took long and was cleaned up, or Termux ended the command, the bridge it had just started died with it. It now starts in a session of its own.
- **Staying alive.** Android 12 and later kill the background child processes of an app that isn't in front, and that is what the Termux bridge is once you leave Termux. With Shizuku connected and the Termux bridge in use, Aurora turns that limit off once (the same switch as Developer options → "Disable child process restrictions"). The Debug log records it.

## 4. The Paste tile is gone

It is removed from the + menu. Pasting an image from the keyboard into the message box still works.

## 5. Safety guard: false alarms

The report: a Python script whose docstring quoted a stack trace (`at com.emhq.mod.ModPanel$8.onTouch`) was refused as Android's `at` scheduler (AUR-A105). The cause was general: **every script was read line by line as shell, whatever its language.** A probe ran the guard over a corpus of everyday commands and scripts and found these groups:

| False alarm | Fix |
|---|---|
| Scripts in any language read as shell: `at …` in a docstring, `reboot`/`su`/`kill` in comments, data files | The language comes from the program that runs the script, then its `#!` line, then its name. Only shell is read as shell. Other code is read without comments and docstrings, plus the commands it really hands to a shell (os.system, subprocess, child_process, Ruby/Perl/PHP system and backticks, Lua os.execute, Open3…), with command variables looked up where the program assigns them. |
| Shell `#` comments not recognised (`./gradlew build  # old: …; reboot`) | The tokenizer skips comments like the shell does. |
| Heredocs always read as shell (`cat > notes.md <<EOF`, `tee README.md <<EOF`, `python3 <<EOF`) | A heredoc is read as what reads it: shell for a shell, code for an interpreter, nothing for cat or tee writing a file. |
| Text rules on plain text: `echo "remember to git push"`, `git commit -m "…git push…"`, `grep -rn FACTORY_RESET src/` (**blocked**), `echo "com.aurora.agent: disable logging" > notes` (**blocked**), a fork bomb quoted in a note (**blocked**) | Shell rules read the commands, not echo/printf text, grep patterns, sed scripts or commit messages. Code rules read code. The fork bomb is matched on unquoted shell only. |
| Read-only Android commands asked as changes: `wm size`, `wm density`, `cmd package list`, `cmd package resolve-activity`, `cmd wifi status`, `service list`, `crontab -l`, `termux-media-scan` | Read-only forms allowed; the forms that change something still ask. |
| Local connections asked as remote: `nc -z 127.0.0.1 8080`, `ssh localhost -p 8022` | Allowed when every host is this phone or the local network. |
| Code rules too broad: a server socket bound to `("", 8000)`, a plain `urlopen` download, `rmtree(os.path.join(os.getcwd(), "build"))`, "wipe data" in prose, a folder named `wipe-data`, `git remote add`, `--dry-run` pushes and publishes, `am start -d https://…/payments` | A listening server, a download and a subfolder delete are allowed. The factory-reset rule needs the actual command. `am start` asks by intent action and data scheme (tel:, sms:, mailto:), not by any word containing "pay". |
| `cat <<EOF | python3` and `echo '…' | sh` asked "runs code piped into …" although the code is right there | That text is read as what it is; only input the guard can't see (`curl … | sh`, `cat file | sh`) asks. |

**Holes the fixes must not open, checked.** Each was tried and is still refused or asked: `echo 'rm -rf ~' | sh`, a heredoc into sh/bash/python, a file written with cat/tee/echo and then run in the same command (newly covered), `os.system(cmd)` with `cmd = "reboot"` set earlier, f-strings, a `"""…"""` command run with `shell=True`, `from os import system`, `cp.exec(…)` on child_process, Ruby `system "…"` and backticks, Perl `qx{}`, PHP shell_exec, Lua os.execute, Open3, line continuations, a heredoc inside a script, `termux-notification --action "…"` (its action runs when tapped; it was missed before this release too), real `at`, `reboot`, sockets that connect, POSTs, and rmtree of home or the current folder.

The harmless corpus (164 cases) must pass untouched, and the risky corpus (63 cases) must stay flagged. Both are in `backend-tests/safety/corpus/` and run as `FalseAlarmTest` in the safety group.

**Still asks, by design.** `git push`, `nohup` (Stop can't end it; use run_in_background), `am force-stop`, `pm install`, `input` on the visible screen, and deleting through a variable the guard can't resolve.
