# Aurora 1.11.0

The terminal is now as capable as the model: a full shell and full Python, no list of allowed commands. In exchange, every command that changes files is checkpointed first, so it can be reverted, and a guard stops the few things that must never run.

(1.10.3, the Rube/Zapier connector sign-in fix, is included.)

## What changes for you

- **Revert.** Every terminal command that changes files saves the places it will change before it runs. Three ways back:
  - the **Undo** card on the command;
  - **Revert to here** on an earlier message, which now also undoes terminal commands, newest first;
  - telling the AI "revert" / "undo that" / "revert to before X": it lists checkpoints and restores them (new `checkpoint` tool).
  A revert never deletes: what it replaces is kept aside, so a revert can itself be taken back. It refuses to overwrite changes made after the command, unless you agree.
- **Approval cards explain.** For every command that changes something, the card shows "What it does:" in plain words, written by Aurora from the command itself (not by the AI), then the risk codes, the AI's stated reason, and what was saved so Undo can restore it.
- **Error codes for the AI.** The AI sees a code, and what to do next:
  - `AUR-B###`: never runs, in any mode, including Full auto. The AI is told not to retry or work around it. Examples: deleting or formatting your home or storage root, `dd`/`mkfs` on devices, wiping or editing Aurora's own checkpoints and keys, uninstalling Aurora/Termux/Shizuku, factory reset, bootloader, fork bombs.
  - `AUR-A###`: a NOTICE. The command is risky and was **not run**. If the AI really needs it, it must tell you why: it calls again with `acknowledge` (the codes) and `reason`, and then you are asked to approve it explicitly, every time, even in Full auto. Examples: sending data to a website, `curl | sh`, `git push`, `pkg uninstall`, killing processes, `settings put`, `pm uninstall`, `am`/`input` (controlling other apps), reboot, `sudo`, deleting whole folder trees, commands on a variable it cannot resolve.
  - `AUR-E201`: no checkpoint could be made (too large, no space). Not run; the AI narrows the command, or says plainly it can't be undone and passes `allow_unrevertible`, and you approve.
- **System commands (Shizuku)** use the same guard (codes, acknowledgement, plain-language card). A command with no `undo_command` still asks every time.

## How the checkpoint works

Before a command that changes files, Aurora reads the command (and up to three scripts it runs) and works out the places it can change: the working folder, anything it names, and any paths the AI lists in `backup_paths`. Those are saved as tar archives under `~/.aurora/checkpoints` in Termux, along with a fingerprint. After the command the fingerprint is compared: nothing changed means the checkpoint is dropped; otherwise it is kept and the tool result carries its id. The newest 40 are kept, up to 4 GB; one snapshot may be at most 1.5 GB.

Dependency, cache and build folders inside a saved folder (`node_modules`, `.gradle`, `build`, `__pycache__`, `.venv`, `venv`, `.cache`, `.pytest_cache`, `.mypy_cache`, `.next`, `.dart_tool`) are not saved, and a revert leaves them as they are. They are regenerable and can be huge. If you name one of them directly (for example `rm -rf node_modules`), it is saved in full.

## Honest limits

- Checkpoints cover **files and folders**. They cannot un-send a message, undo an upload, a purchase or an API call, or reinstall a removed app. Commands like these are flagged AUR-A and need acknowledgement and your approval.
- A script that writes to places the command line doesn't show is covered only as far as Aurora's pre-scan of the script can see, plus `backup_paths`. The AI is told to list everything outside the working folder that a script touches.
- `run_system_command` (Shizuku) has the guard but no file checkpoints; its undo is the AI's `undo_command`, best effort.
- The static guard reads shell text. It is a strong filter, not a proof: it catches the common ways to do damage, not every disguised one. Checkpoints are the second layer for that reason.
- The Android code is **not compiled or run on a device here** (no Android SDK in this environment). The GitHub Actions build compiles it. The pure-Kotlin parts were tested on the host: about 100 guard cases (block/ask/allow, roots, scripts, codes, explanations) and 32 checkpoint checks with real bash and tar (changes, deletions, creations, odd file names, later-change refusal, forced revert, repeated revert, size limits, pruning, dependency folders). All pass.

## Build from Termux with GitHub Actions

Download aurora-v1.11.0.zip, then paste:

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.11.0*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```

The build script saves your previous source tree in Downloads, keeps .git, pushes your changes, watches the exact dispatched build, and downloads the APK to Downloads/aurora-apk.
