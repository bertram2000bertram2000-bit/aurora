# Aurora 1.14.0 — plugin core (groundwork, no user-visible change yet)

Goal of this release: the foundation the plugin system stands on. Plugins are how you will make Aurora do anything you ask it for without waiting for a rebuild of the app: you describe a capability, the AI writes it as a plugin, and it appears with its own tools, prompts and settings. This release installs the ground floor — the plugin model, the manifest validation, the store with history and rollback, and the safe-mode stop — and nothing user-visible with it. The AI tools and the sidebar come next.

**What is and is not proven.** This was developed on a computer with no phone and no Android SDK. Everything here is plain Kotlin that the backend tests compile and run for real (see Validation). What is not proven: anything on the phone, and any Android-facing code (there is none new in this release).

## Install

Download `aurora-v1.14.0.zip` to Downloads, then paste this into Termux:

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.14.0*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```

It installs Node.js if Termux has none, saves your previous source in Downloads, pushes this one, watches the GitHub build and downloads the APK to `Downloads/aurora-apk/app-release.apk`. Install it over your current Aurora (same application ID, version code 36). You will see no difference from 1.13.3 — that is expected for this release.

## New in 1.14.0

### What a plugin is

A plugin is a folder the app keeps for you: a `plugin.json` that describes it (name, what it contributes, what it is allowed to do) and its files (scripts, JSON pages). Nothing about a plugin can touch the app itself: a plugin contributes data — tools, a prompt snippet, settings, a UI page — and the app decides what that data is allowed to do.

### What this release contains

| Part | What it does |
|---|---|
| Plugin model | The manifest: id, name, version, description, category, author, permissions, and the contributed tools / prompt / settings / UI page. Parses and writes `plugin.json` exactly. |
| Manifest validation | The rules that make plugin text safe to accept: size caps (64 KB manifest, bounded descriptions and prompt text), `id` pattern, **unknown keys rejected**, permissions only from the fixed list (read/write workspace, run in Termux, network), tool kinds only from the app's own kinds, tool names that can never shadow a built-in tool (`run_command` and friends), script entries that are always safe relative paths (`..`, absolute paths, backslashes and NUL bytes refused), run timeouts 1–600 s, and settings with unique, non-reserved keys and typed defaults. |
| Plugin store | `<app storage>/plugins/<id>/` with `plugin.json`, `files/`, your `settings.json`, and `history/` snapshots. Every change keeps a snapshot first (the newest 3 are kept, like checkpoints). Rollback restores a snapshot and preserves the present too, so a rollback can itself be undone. Symlinks are never followed and no path can leave a plugin's folder. |
| Audit log | One append-only line per create, update, enable/disable, rollback, settings change, delete and safe-mode change: `plugins/audit.jsonl`. |
| Safe mode | The emergency stop for when a plugin misbehaves: while it is on, every plugin counts as disabled whatever its manifest says, it survives restarts, and it can be turned on without the plugin's cooperation. The switch in the UI comes with the sidebar (next release); until then it is a setting the next release exposes. |
| Registry | The list the rest of the app will read: installed plugins, their versions and revisions, and which count as enabled right now. |

### The rules, in one place

- A plugin can only ask for permissions from this list, shown to you on first use and on import: `read_workspace`, `write_workspace`, `exec_termux`, `network`. Nothing else, and no secrets — a plugin never sees your keys.
- A plugin can never take the name of a built-in tool, so nothing can quietly replace `run_command` or `edit_file`.
- A plugin can never write outside its own folder, name `..`, or get a symlink followed on its behalf.
- A plugin's settings live with the plugin and can never name app-level switches (`permission_mode`, `safe_mode`, anything `aurora_*`).
- Every change is snapshotted and audited, so a bad update is one rollback away.

## Not verified

- Nothing here ran on a phone. This release is plain Kotlin with tests; the Android build itself runs in GitHub Actions (the build script above).
- The plugin UI (sidebar, screens, the safe-mode switch) does not exist yet; the first place its state is visible will be the next release.
- The script runner (how a plugin's Python/Node/bash tool actually runs in Termux) is designed but not in this release; the manifest's `run` block is only validated so far.
- How plugins interact with the chat (the tools they add, the prompt they contribute) is the next release; none of it is wired into a conversation yet.

## Validation

All of these run in the GitHub build before the APK is compiled (a failing test stops the build and prints which one). Counts are the `ok` lines in `validation/all-kotlin-tests.log`.

- `backend-tests/run-kotlin.sh`: 1,406 checks in 25 groups (115 of them new for the plugin core), now including manifest validation (every rule above, plus the hostile inputs the rules exist for: path traversal in ids and script entries, absolute paths, size bombs, built-in shadowing, reserved settings keys, oversized prompts and schemas) and the store (install, update, history, rollback, pruning, enable/disable persistence, settings round trip, symlink containment, audit trail, safe mode).
- `backend-tests/run.sh`, `search_setup_test.py`, `bridge_memory_test.py`, `pysession_test.py`, `search_launcher_test.py` as in 1.13.3.

Logs of this run are in `validation/`, produced as an ordinary (non-root) user with an empty environment, like GitHub's build machine.

## Suggested checks on the phone

None required: this release changes nothing you can see. Installing it and opening the chat is enough. The plugin checks come with the next release.
