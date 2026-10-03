# Aurora 1.17.0 — everything is a plugin (and the source half)

Goal of this release: make **the whole app changeable through plugins**, and give the AI a way to change what a plugin cannot reach. Part 1 lets a plugin draw app surfaces and react to app events: pages, quick actions, observing hooks, a 13-slot theme and model presets — all declarative JSON, all validated inside the plugin container, all silenced at once by safe mode and the 10-second start-up window. Part 2 gives the AI the source half: tools that read, edit, diff, test and ship the `~/aurora` checkout through the same GitHub build the phone already uses. Part 3 makes everything about a plugin editable on the phone, with every save validated so nothing can break half-way.

**What is and is not proven.** The plugin model, pages, hooks, theme resolution, presets, the shared call path, the source tools and the editor paths were developed and tested on a computer (see Validation). **The new Compose UI is compiled for the first time by GitHub's build** (this environment has no Android SDK): the page renderer, the quick-action chips, the theme application, the preset chips, the call sheet and the new editor controls are Compose code that has never been compiled. Nothing was run on a phone.

## Install

Download `aurora-v1.17.0.zip` to Downloads, then paste this into Termux:

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.17.0*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```

It installs Node.js if Termux has none, saves your previous source in Downloads, pushes this one, watches the GitHub build and downloads the APK to `Downloads/aurora-apk/app-release.apk`. Install it over your current Aurora (same application ID, version code 39).

## New in 1.17.0

### Part 1 — plugins draw and change the app

| Surface | What it does |
|---|---|
| **Pages** (`contributes.ui.page`) | Names a JSON file one renderer draws: card, text, list, switch, text_field, dropdown, button, table, image, row, divider. Switches, fields and dropdowns bind to the plugin's own typed settings (writes still go through the schema check); buttons call the plugin's tools through the same first-run approval as the chat. A page that fails any rule shows the problem list — never a crash. |
| **Quick actions** (`contributes.ui.quick_actions`) | Chips above the chat composer, each `{name, tool, args?}`. Tapping runs the tool: an unapproved plugin shows the same preview the chat's approval card shows, then runs; results appear in a sheet with Copy. Write-capable plugins still get a real checkpoint. |
| **Observing hooks** (`contributes.hooks`) | `{event, tool}` on onMessageSent, onAnswerRendered, onToolResult, onChatCreated. When the event fires and the plugin is enabled, outside safe mode/boot, and its code has been approved once (or is always-allow), the tool runs in the background with the event as its arguments — per-plugin serial, output discarded to the Debug log and the audit log, never blocking the chat. |
| **Theme** (`contributes.theme.colors`) | The 13 named slots the app draws with (bg, ink, ink_dim, ink_faint, magenta, violet, cyan, peach, mint, amber, danger, panel, code_bg), hex only. Enabled plugins apply; a later plugin wins per slot; safe mode or the start-up window restores the stock palette instantly. |
| **Model presets** (`contributes.presets`) | `{name, model, reasoning}` chips at the top of the model picker; tapping picks the model and the reasoning level. A preset whose model is not in the fetched lists shows disabled. |

The safety model is unchanged and now covers every surface: manifests are validated (unknown keys, bad bindings, unknown events/slots/levels are all refused), a page must parse and every reference (`run.entry`, `ui.page`, page images) must point at a file in the same plugin, quick actions and hooks may only name the plugin's own tools, and **safe mode and the 10-second boot window silence all of it** exactly like tools.

### Part 2 — the source half (`~/aurora` in Termux)

- `source_status`, `source_read`, `source_search`, `source_diff` — free reads, path-confined, `.git` never touched or searched.
- `source_write`, `source_edit` — change files in the checkout (base64 over the existing bridge, 256 KB cap).
- `source_revert` — discard working-tree changes (destructive, follows the permission matrix).
- `source_test` — run the local suite (or one group) in the checkout.
- `source_build` — **always asks**, and its approval card **is the diff**: it commits the working tree to a new `aurora-ai-<time>` branch, pushes, dispatches the APK build on GitHub, watches it and downloads the APK to `Downloads/aurora-apk`. On failure the log lands in `Downloads/aurora-build-errors.txt` and its tail comes back.

The prompt (and the tool descriptions) teach the pipeline: diff before build, test before push, never touch `.git`, small changes one build at a time.

### Part 3 — edit everything about a plugin on the phone

- **plugin.json is editable** in the Plugins tab; Save runs the full validator **and the file-reference checks** (with the real built-in tool names, captured from the first chat tool build). A bad manifest is refused with its problem list and nothing changes; a good one keeps the enabled state and takes a history slot.
- **Files can be added, renamed and deleted** — audited, path-safe, and refused whenever the manifest or page still references the file (so a plugin can never half-break).
- Files up to the store's 1 MB limit open in the editor (above 200 KB it says saving may be slow).

## Not verified

- **The Compose UI has never been compiled**: `ui/plugins/PluginPageRenderer.kt`, `ui/plugins/PluginCallUi.kt`, the new `ui/PluginsScreen.kt` controls, the quick-action strip in `ui/chat/InputBar.kt`, the preset chips in `ui/chat/ModelPicker.kt` and the theme application in `ui/AppRoot.kt` get their first compile from GitHub's build. If it reports an error in those files, send `Downloads/aurora-build-errors.txt`.
- Nothing ran on a phone: the page look, the chips, the theme switch, hook timing and the editor's keyboard behaviour were not observed.
- No live model calls: the new prompt text and tool descriptions were reviewed, not run.
- The `gh` half of `source_build` (dispatch, watch, download) is script-shape tested only — a live GitHub run is a phone step. The git half (branch, commit, push failure, clean-tree guard) runs for real in the tests.
- Node scripts remain unexercised on the computer (no Node there); the phone has it.

## Validation

All of these run in the GitHub build before the APK is compiled (a failing test stops the build and prints which one). Counts are the `ok` lines in `validation/all-kotlin-tests.log`.

- `backend-tests/run-kotlin.sh`: **1,692 checks in 35 groups** (181 new). The plugins group now runs eleven suites — the five from 1.16.0 plus **pages** (every node rule, depth/size bombs, bindings to missing settings/tools, images), **theme** (slot rules, hex parsing, enabled-only+later-wins resolution, safe mode/boot restore), **presets** (manifest rules, enabled-only resolution, model matching by id/vendor/name), **hooks** (approved-only, event filtering, per-plugin serial runs, payload bounds, safe mode/boot/window silencing, failure audit), **call path** (blocked reasons, first-run floor per author, always-allow, the chat matrix, a real run) and **editor** (validated manifest saves that keep enabled state and take history, file add/rename/delete guards, built-in name capture). New **source** group: real git repo through the shell bridge — confinement, read/write/edit round trips, diff, revert, `aurora-ai-` branch naming, push-failure and clean-tree paths, plus the build script's GitHub shape.
- `backend-tests/run.sh`, `search_setup_test.py`, `bridge_memory_test.py`, `pysession_test.py`, `search_launcher_test.py` as before.

## Suggested checks on the phone

1. Install and open Aurora. The **"Plugins start in Ns"** banner still appears when you have plugins; tap **Keep them off** to confirm safe mode kills every new surface (chips disappear, theme returns to stock, hooks stop).
2. Ask Aurora: *"make me a plugin with a small page that shows my name and a switch I can flip"* — approve it, open its detail, tap **Page**, flip the switch, reopen the page and check it stuck.
3. Ask for a quick action (*"add a quick action that counts the words I paste"*), then use its chip above the composer and Copy the result.
4. Ask for a theme (*"give the app a green theme through a plugin"*) and enable it; the whole app should re-tint. Safe mode should snap it back.
5. Ask for a hook (*"log every answer to a file with a hook"*) and check the plugin's audit log in the Debug log/Plugins tab shows firings after messages.
6. Edit **plugin.json** in the Plugins tab: change a description, Save, check it stuck; then break it on purpose and check Save refuses with the problem list.
7. Add a file, rename it, try to delete a script the manifest uses (refused), then delete an unused one.
8. If the checkout is set up: ask Aurora to *"change one sentence in the README through the source tools and show me the diff"*, then decide whether to run `source_build`.
