# Aurora 1.10.3

Fixes the connector sign-in for apps that need their own developer registration (Google Drive, Gmail, Calendar, Sheets, Docs, Outlook, OneDrive and similar) when you choose Rube or Zapier.

## What was wrong

On such a connector's page, "Rube (one tap)" and "Zapier (one tap)" only installed the Rube or Zapier connector and jumped to its page. Nothing signed you in to Rube or Zapier, and nothing ever asked them to connect Google Drive, so Drive stayed unconnected. If Rube or Zapier was already installed, even the automatic sign-in was skipped, because it only starts for a connector added in the last 6 seconds.

## What it does now

On the app's own page, "Connect via Rube" and "Connect via Zapier" run the whole path and show each step in the page's status:

1. Sign in to Rube or Zapier in the browser, only if you are not signed in yet. A sign-in that expired is repeated once automatically.
2. Rube: Aurora asks Rube (`COMPOSIO_MANAGE_CONNECTIONS`) to connect the app and opens the app's approval page in the browser. "Open approval page" stays on the page in case the browser did not open. An app that is already connected says so.
   Zapier: if the app's actions are already in your Zapier MCP server, it says so; otherwise it opens the Zapier page where you add them, then you tap Reload tools on the Zapier connector.
3. The app's page and list row then read "Through Rube" (or Zapier). The AI is told that app has no direct connection and to use the Rube/Zapier tools for it.

Failures are shown in the app's status in red instead of the generic "Needs setup".

A page that is not on composio.dev is never opened automatically; the status names the host and you tap "Open approval page" if you trust it.

## Limits

- Not compiled or run on a device in this environment: the Android SDK is not available here. The build in GitHub Actions compiles it.
- The Composio tool arguments (`toolkits`: list of toolkit slugs) follow Composio's documentation. Slugs I am sure of are mapped (googledrive, googlecalendar, googlesheets, googledocs, outlook, one_drive, microsoft_teams, twitter). Others fall back to the app name without spaces; if Composio rejects one, its message is shown in the status.
- The whole path allows 6 minutes; each browser step waits up to 2 minutes.

## Build from Termux with GitHub Actions

Download aurora-v1.10.3.zip, then paste:

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.10.3*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```

The build script saves your previous source tree in Downloads, keeps .git, pushes your changes, watches the exact dispatched build, and downloads the APK to Downloads/aurora-apk.
