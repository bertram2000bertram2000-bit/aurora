# Aurora 1.15.0 — plugins: ask for a capability, get a plugin

Goal of this release: make Aurora editable. You ask for a capability no tool covers — "a tool that summarises my PDFs", "something that watches my battery" — and Aurora writes it as a **plugin**: its own tool backed by a small script, its own prompt note, its own settings. It appears in the sidebar under **Plugins**, where you can enable it, edit it with AI, roll it back or delete it. Nothing about a plugin can touch the app itself, and nothing a plugin does runs without you seeing what it is.

**What is and is not proven.** The plugin model, validation, store and the script protocol were developed and tested on a computer (see Validation), including real bash and Python runs. **The Android UI is compiled for the first time by GitHub's build** (this environment has no Android SDK): the Plugins screen, its cards and the safe-mode switch are Compose code that has never been compiled. Nothing was run on a phone.

## Install

Download `aurora-v1.15.0.zip` to Downloads, then paste this into Termux:

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.15.0*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```

It installs Node.js if Termux has none, saves your previous source in Downloads, pushes this one, watches the GitHub build and downloads the APK to `Downloads/aurora-apk/app-release.apk`. Install it over your current Aurora (same application ID, version code 37).

## New in 1.15.0

### How you use it

1. You ask for something Aurora cannot do yet — "make me a tool that greps my WhatsApp exports for addresses".
2. Aurora writes the plugin (a `plugin.json` description plus a small script) and calls `plugin_create`. **An approval card shows you what it is**: its name, the permissions it asks for, its tool names, its script's first lines and its files. You approve or deny.
3. Aurora tests it with `plugin_test` — and **the first run of any plugin Aurora wrote always asks you again**, whatever the permission mode is.
4. From the next message its tools are ordinary tools ("from the next message" is a prompt-cache rule; the same turn can already use `plugin_call`).
5. **Plugins** in the sidebar shows everything installed: enable/disable switches, a detail page per plugin (settings, tools, files, history), **Edit with AI**, export, rollback, delete.

### What a plugin can be

| It can… | How |
|---|---|
| Add tools | A script (Python, Node or bash in Termux) that gets one JSON object on stdin and prints one JSON object on stdout. Runs through the same governed shell as commands. |
| Add a prompt note | A short text added to the conversation, clearly marked as plugin-provided data — it can suggest, never order. |
| Add settings | Typed settings (int / text / on-off) that live with the plugin and reach the script on every run. |
| Add a UI page | The manifest can describe one (a JSON page the app draws); the renderer ships later. |

### The safety rules, in one place

- **Permissions, shown on the approval card**: `read_workspace`, `write_workspace`, `exec_termux`, `network`. Nothing else. A plugin never sees your API keys or any other secret.
- **The first run of a plugin Aurora wrote always asks**, in every mode. After that, the tool's own kind (read / write / delete / network / run) follows the same permission matrix as Aurora's built-in tools. A plugin you write yourself follows the matrix from the start; read-only plugins can be marked "always allow" in their detail page.
- **A plugin can never shadow a built-in tool** — `run_command` and friends keep their names; a plugin trying to take one is refused at install.
- **A plugin can never leave its folder**: `..`, absolute paths, backslashes and symlinks are refused for every file it names.
- **A plugin that writes gets a real checkpoint**: every run that declares `write_workspace` is wrapped in the same save/undo machinery as commands, so its changes restore with Undo.
- **Safe mode** (at the top of the Plugins screen) disables every plugin at once and survives restarts — reachable even when a plugin misbehaves.
- **Every change is snapshotted and audited**: installs, edits, enable/disable, rollbacks, deletes and safe-mode flips land in an append-only log; the newest three versions of a plugin stay in its history for rollback.

### The script protocol (for plugin authors)

One JSON object in on stdin: `{"tool": "...", "args": {...}, "workspace": "...", "settings": {...}}`. One JSON object out on stdout: `{"ok": true, "output": "...", "files": [...]}` or `{"ok": false, "error": "..."}`. The script's environment carries `AURORA_PLUGIN_ID`, `AURORA_PLUGIN_DIR`, `AURORA_WORKSPACE` and `AURORA_SETTINGS` — and nothing else of yours. Output is capped (64 KB), each run has the manifest's time limit (1–600 s), a non-zero exit is an error, and stdout must be exactly the one JSON object.

### Talking to Aurora about plugins

Aurora knows `plugin_list`, `plugin_read`, `plugin_create`, `plugin_update`, `plugin_enable`, `plugin_disable`, `plugin_delete`, `plugin_test`, `plugin_call`, `plugin_rollback`, `plugin_export` and `plugin_import`. "Export the pdf-summary plugin" gives you a base64 zip; "import this plugin" (with the zip) asks you to review its permissions first. Plugin management in the chat always asks; reading does not.

## Not verified

- **The Compose UI has never been compiled**: the Plugins screen, its cards, the settings rows and the safe-mode switch get their first compile from GitHub's build. If it reports an error in `ui/PluginsScreen.kt`, `ui/Sidebar.kt` or `ui/AppRoot.kt`, send `Downloads/aurora-build-errors.txt`.
- **No plugin has run on a phone.** The script protocol ran against real bash and Python on the computer, through the same script shapes the Termux bridge runs. Node scripts were not exercised (no Node in the test environment); the phone has it.
- Nothing about prompts or tools was observed in a real conversation here (no model calls): the plugin tool list, the prompt notes and the same-turn `plugin_call` are tested at their boundaries, not in a live chat.
- The manifest's UI page (`contributes.ui`) is validated and stored but not drawn yet — that renderer is the next milestone.
- "Last used" and "error count" are not tracked yet; the plugin card does not show them.

## Validation

All of these run in the GitHub build before the APK is compiled (a failing test stops the build and prints which one). Counts are the `ok` lines in `validation/all-kotlin-tests.log`.

- `backend-tests/run-kotlin.sh`: 1,449 checks in 27 groups (43 new for the plugin tools and the script protocol). The plugin groups cover the gate contract (gate answers every call in every mode, the first-run floor, the exact kind-to-gate matrix, built-in shadowing refused, enable/disable and safe mode reach the next message, same-turn `plugin_call`) and the script protocol against real bash and Python (success, reported error, non-zero exit, garbage on stdout, empty output, oversize output, running past the limit, settings reaching the script, export/import round trip).
- `backend-tests/run.sh`, `search_setup_test.py`, `bridge_memory_test.py`, `pysession_test.py`, `search_launcher_test.py` as before.

One check flaked on the first pass of this validation and passed on the immediate re-run (the log in `validation/` is the green run): the watch-mode check "a real change inside `.git` is a finding". Watch mode finds changes by comparing file timestamps against a marker file, so a change made in the same timestamp tick can be missed on a filesystem with coarse timestamps — a fast machine can land the two in the same tick. The product code is unchanged from 1.13.x and the same check passed in every earlier run today; the race is real and noted as a follow-up (make the touched scan tick-independent).

Logs of this run are in `validation/`, produced as an ordinary (non-root) user with an empty environment, like GitHub's build machine.

## Suggested checks on the phone

1. Install and open Aurora. Open the sidebar: **Plugins** sits between Connectors and Settings and says "None yet".
2. Ask Aurora: "make me a plugin tool that counts the words in a file I give it". Approve the creation card, then approve its first run. It should appear under Plugins and work from the next message.
3. In Plugins, turn the plugin off: its tool should stop being offered. Turn it back on.
4. Tap **Edit with AI**: the chat should open with a message about that plugin ready to send.
5. Update the plugin (ask Aurora to change its description), then in its detail page **Restore** the older slot.
6. Flip **Safe mode** on: plugin tools should refuse with "Safe mode is on" until you flip it off.
7. If anything misbehaves: Settings → Debug log.
