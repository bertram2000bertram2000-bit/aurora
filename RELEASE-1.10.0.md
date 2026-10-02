# Aurora 1.10.0

This archive contains the complete Android project, including the original signing key and GitHub Actions workflow.

## Device access

- `device_apps` uses Android's full package visibility and reports total/matched/returned counts for Aurora's Android profile. A filtered Termux package list is no longer used as the phone's inventory.
- `device_capabilities` reports actual storage permission and Shizuku running/permission/UID state.
- `run_command` remains the Termux coding terminal, with Python, git and installed packages.
- `run_system_command` adds an Android terminal through a Shizuku UserService. It runs as ADB shell (UID 2000) or root (UID 0), depending on how Shizuku was started. Android commands include pm, cmd, dumpsys, am, input and logcat.
- `system_screenshot` sends a bounded screenshot to a vision model after approval. Protected screens can be blank.
- `system_setting` captures and restores system/secure/global settings, including the original Android user and whether a value existed. It refuses to undo over a later change.

Setup: install Shizuku from https://shizuku.rikka.app/download/, pair/start it with Wireless debugging (or root), then open Aurora → Settings → Device access → Authorize → Test access. On an unrooted phone, Shizuku must generally be restarted after reboot. All files access is still configured under Tools & terminal. Shizuku shell is not root and cannot access other apps' private data; SELinux and Android permissions remain in force.

## Recovery

File backups and metadata now save durably **before** writes, moves and deletes. Backups are no longer silently removed after 300 operations. Phone writes use a same-folder temporary file and rename to avoid truncating the original on interruption. Trash entries have unique names. Undo checks file contents to avoid overwriting a subsequent edit. Missing backup bytes never cause an existing file to be treated as a newly created file and removed.

Settings → Device access lists saved file and system records even after an app restart or if the original chat is gone. Reattach the original workspace when restoring a workspace file. If a later edit conflicts with a saved hash, the backup is retained and restore stops for inspection.

Raw system commands are journaled before execution. A supplied `undo_command` is persisted and offered on the Undo card, including after a failed command. This is a compensating command, **not a universal snapshot**. Without a rollback, commands explicitly show that automatic undo is unavailable and require approval even in Full auto. Use file tools for backed-up file changes; raw Termux/system commands, sent messages, purchases, erased app data and uninstalls do not have guaranteed recovery. Timeouts/Stop kill ordinary process groups, not deliberately detached processes.

## Connector fixes

- Cancel and Reset connection remain available while connecting. Cancel releases the busy UI immediately; reset clears local tokens, dynamic OAuth registration and tool cache while preserving connector settings.
- Discovery: 30 second limit; registration: 15 seconds; token exchange: 20 seconds; browser completion: 2 minutes; connection test: 30 seconds; setup overall: 3 minutes.
- A second browser sign-in fails promptly with an explanation instead of queuing behind the shared callback port.
- Discovery reads the unauthenticated challenge headers without waiting for a streaming response body. Metadata redirects are followed over HTTPS and cancellation is not swallowed.
- Setup shows its current stage and provides Open sign-in page while the browser callback is pending.
- The Rube catalog entry now uses Composio's currently documented endpoint, https://connect.composio.dev/mcp. Existing entries without a custom URL use the new endpoint. If a custom URL is still set to https://rube.app/mcp, change it to the new URL. Reset connection once before signing in to clear an older registration.

## Build through Termux + GitHub Actions

Save this ZIP to Downloads. The script below backs up the existing source, replaces it while keeping `.git`, pushes, dispatches Build APK for the current branch, and waits for the **exact commit's** workflow run. It downloads the release APK and saves full error logs on failure.

```bash
Z=$(ls -t ~/storage/downloads/aurora-v1.10.0*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z"; [ -z "${T:-}" ] || rm -rf "$T"
```

Your repository's existing CI secrets still populate provider seed keys. A locally built APK has no injected seed keys but preserves existing saved credentials when installed over Aurora with the same signature.

The real-shell host tests run in GitHub Actions before the release build. Run them on a Linux host with Java 17 using `bash backend-tests/run.sh`. On-device acceptance checks: compare device_apps with launcher/package inventory; authorize Shizuku and test UID; read/put/undo a disposable setting; create/edit/delete/undo a disposable file; stop a long command; reset a pending connector sign-in; complete Composio/Zapier authentication in the browser.

Reference: https://docs.composio.dev/docs/composio-connect
