# Aurora v1.19.4 – Termux bridge and SearXNG startup fix

This is the original 1.19.4 source with a focused startup patch (not a prebuilt APK).

## Changes

- The Termux bridge is attempted on app launch even if it has never successfully connected before. Missing setup now appears in the debug log instead of silently blocking all future attempts.
- Aurora makes a one-time request for the Android **Run commands in Termux environment** permission, after resolving the notification permission prompt. If Android does not display it, use **Aurora → Settings → Tools & terminal → Request permission** or **Android Settings → Apps → Aurora → Permissions → Additional permissions**.
- When permission is granted, the bridge is retried without requiring the user to close and reopen Aurora.
- If the bridge is reachable when Aurora opens, SearXNG is warmed up in the background (when the configured search URL is local). SearXNG still stops after ten minutes without searches, and subsequent searches can restart it.
- The bridge start command now reports a missing bridge install or a failed launcher, rather than returning success unconditionally.

## Build / install

Build the APK from the included source, using your existing Aurora build workflow. Install the APK **over** the existing Aurora installation (same application ID and signing key); do not uninstall or clear storage, or you will lose local app data. This ZIP does not contain a built APK and was not verified on an Android phone.

## Quick recovery on the existing app

1. Check **Android Settings → Apps → Aurora → Permissions → Additional permissions → Run commands in Termux environment**. You can also tap **Request permission** on **Aurora → Settings → Tools & terminal**.
2. Open Termux; run `python ~/.aurora/bridge.py` temporarily in the foreground and check **Aurora → Settings → Tools & terminal → Test**. Use Ctrl+C to stop the foreground server, then reopen Termux to trigger the normal background startup. Alternatively run the provided repair diagnostic script.
3. Check **Aurora → Settings → Free web search → Check**. If search fails, inspect `~/.aurora/searxng.log` and the most recent `~/.aurora/searxng-setup-*.log`. Reinstalling repeatedly does not replace an actual crash diagnosis.

### Note on Android permissions

The custom RUN_COMMAND permission is declared by Termux, not Aurora. Android may refuse to show the permission dialog on some combinations of installed Termux build and Android version. App settings are the supported fallback. The Termux bridge's localhost HTTP route can function without this permission once Termux itself is opened; the permission enables Android-driven restarts.

## Applying only the four changed files (keeps unrelated edits)

If you already have a Git checkout at `~/aurora` in Termux, copy the four changed Kotlin files from the ZIP into that checkout, then build with your normal GitHub Actions workflow. This avoids replacing your other project files. The four modified paths are:

```
app/src/main/kotlin/com/aurora/agent/service/BridgeStarter.kt
app/src/main/kotlin/com/aurora/agent/service/Termux.kt
app/src/main/kotlin/com/aurora/agent/ui/AppRoot.kt
app/src/main/kotlin/com/aurora/agent/ui/settings/AgentSettings.kt
```

The included `aurora-startup-repair.sh` can be run in Termux *now* to start installed services and produce a diagnostics report. It never clears user data. It cannot grant the Android permission on your behalf.
