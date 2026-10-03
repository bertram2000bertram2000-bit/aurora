# Aurora 1.16.0 — plugins you can see, edit, and survive

Goal of this release: make plugins easy to make and impossible to fear. The AI now writes a plugin from a script and a few fields instead of a fragile hand-written manifest, invalid content is refused with the exact fix list before you ever see an approval card, the Plugins tab shows every plugin's code (and lets you edit a script on the phone), and a plugin can no longer take the app down: cold starts give you a 10-second window with one-tap safe mode, and if the app ever crashes while plugins were active, the next launch turns safe mode on by itself.

**What is and is not proven.** The plugin model, validation, store, boot window and crash recovery were developed and tested on a computer (see Validation). **The Android UI is compiled for the first time by GitHub's build** (this environment has no Android SDK): the code viewer/editor, the boot banner and the changed Plugins screen are Compose code that has never been compiled. Nothing was run on a phone.

## Install

Download `aurora-v1.16.0.zip` to Downloads, then paste this into Termux:

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.16.0*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```

It installs Node.js if Termux has none, saves your previous source in Downloads, pushes this one, watches the GitHub build and downloads the APK to `Downloads/aurora-apk/app-release.apk`. Install it over your current Aurora (same application ID, version code 38).

## New in 1.16.0

### Making a plugin is now much easier (for the AI, which means for you)

| Before | Now |
|---|---|
| The AI hand-wrote a full `plugin.json`; one typo (a stray key, `timeout` instead of `timeout_sec`, a non-object schema) was refused only after you had already approved the card. | `plugin_scaffold` takes a name, the script code and a few fields (runtime, kind, args, permissions) and **Aurora writes the manifest itself**. `plugin_validate` checks a manifest and/or files for free, with no approval card. |
| A broken manifest still showed you an approval card, then failed. | **Invalid content never reaches you**: the call is answered with "this call was not run" plus the exact problems and is never shown as an approval card. |
| Validation said `unknown key: timeout`. | It says `unknown key: timeout (did you mean "timeout_sec"?)`, and tool schemas are checked for the shape a tool call can actually use. |
| The AI had to guess the script protocol (stdin/stdout JSON, environment, limits). | The prompt now documents it, with a full manifest example: one JSON object in `{"tool","args","workspace","settings"}`, one JSON object out `{"ok","output"}` or `{"ok":false,"error"}`, `AURORA_PLUGIN_DIR`/`AURORA_WORKSPACE`/`AURORA_SETTINGS`, 64 KB output cap, `timeout_sec` limit. |

`plugin_create` is still there for multi-tool, multi-file and prompt-only plugins; `plugin_scaffold` covers the common single-tool case.

### The Plugins tab shows the code

- Tap **plugin.json** in a plugin's detail to read the manifest (read-only, formatted).
- Tap any file to read it; **scripts can be edited and saved right there** — monospace, copy button, and a confirmation if you leave with unsaved changes.
- Saves go into the plugin's own folder, are audited, and take no history slot (history stays the AI's versions; manifest edits stay AI-only because those paths validate and snapshot).
- Files over 200 KB open read-only on the phone.

### A plugin can no longer take the app down

- **The boot window.** On a cold start, nothing plugin-related is active for the first 10 seconds: no plugin tools, no plugin prompt notes. A banner over every screen shows "Plugins start in Ns" with a one-tap **Keep them off** (safe mode); the sidebar shows the same countdown. If you do nothing, plugins start normally after it. Skipped when no plugins are installed.
- **Crash recovery.** If the app ever crashes while plugins were active, the next launch starts in **safe mode by itself** and the Plugins screen says why ("Turned on automatically: the app crashed while plugins were active"). Turn it off when you trust them again. This only triggers on real crashes, not on swiping the app away.

## Not verified

- **The Compose UI has never been compiled**: the file viewer/editor in `ui/PluginsScreen.kt`, the boot banner in `ui/AppRoot.kt` and the sidebar countdown get their first compile from GitHub's build. If it reports an error in those files, send `Downloads/aurora-build-errors.txt`.
- Nothing ran on a phone: the boot window's look, the editor's keyboard behaviour and the crash marker on a real crash were not observed.
- No live model calls: the new tools, the script protocol text in the prompt and the "still starting" note are tested at their boundaries, not in a conversation.
- Node scripts remain unexercised on the computer (no Node there); the phone has it.

## Validation

All of these run in the GitHub build before the APK is compiled (a failing test stops the build and prints which one). Counts are the `ok` lines in `validation/all-kotlin-tests.log`.

- `backend-tests/run-kotlin.sh`: **1,511 checks in 27 groups** (62 new). The plugins group now runs five suites: validation (now also schema shape and fix hints), the store (now also the phone-side save and the crash marker), the admin tools (scaffold, the dry run, and invalid content answered with `Gate.INVALID` instead of an approval card), the script protocol, and the new boot suite (window gating, countdown, safe mode during the window, crash recovery, no marker unless plugins were active).
- `backend-tests/run.sh`, `search_setup_test.py`, `bridge_memory_test.py`, `pysession_test.py`, `search_launcher_test.py` as before.

The known watch-mode timestamp flake from 1.15.0 appeared again in this session's first full runs. Cause: the one watch-mode check that mutated immediately after creating the marker, unlike its sibling checks, so a coarse host-filesystem clock could collapse both into one timestamp tick. The test now waits 50 ms like the others (product code untouched — real commands run for seconds); five consecutive checkpoint runs and the full suite are green.

## Suggested checks on the phone

1. Install and open Aurora. If you have plugins installed, the **"Plugins start in Ns"** banner appears for the first 10 seconds; tap **Keep them off** and the Plugins screen should show safe mode on.
2. Open a plugin's detail page: tap **plugin.json** (read-only) and a script (editable). Change a line, Save, and re-open it — the change should persist.
3. Ask Aurora: "make me a plugin tool that counts the words in a file I give it". It should use `plugin_scaffold` (no manifest visible to you), show one approval card, then work after you approve its first run.
4. Ask for a broken change ("add a timeout field of 5") and check that **no approval card** appears — just a chat error telling it what to fix.
5. Flip **Safe mode** on and off again to confirm plugins still behave.
6. If Aurora ever crashes while plugins are on, reopen it: the Plugins screen should say safe mode was turned on automatically.
