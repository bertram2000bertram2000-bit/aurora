# Aurora 1.10.1

SearXNG runs directly in Termux. This avoids PRoot, which can hang while Python starts a child process on some Android 16 custom kernels. Existing Debian files are kept. All Aurora 1.10.0 Android access, recovery and connector changes are included.

## Install

Install the updated APK, then Settings → Web search → Copy setup command. Paste into Termux outside Debian. Each long setup step has a deadline; errors stop before launching an incomplete install. The setup uses the official SearXNG source at commit `a9d99003344ac3879ec45c56c661283482a92a39`, current on 2026-10-01, and uses Termux’s native lxml and Android HTTP wheels. C extensions may need compilation. Native dependencies are installed with `pkg`; these package changes are not removed by the search restore command.

The standalone `aurora-search-native-1.10.1.sh` contains the same setup command. Download it and run:

```bash
bash ~/storage/downloads/aurora-search-native-1.10.1.sh
```

When it prints “SearXNG is running”, return to Aurora and tap Check. If it fails, send Downloads/aurora-search-errors.txt (or the setup log it prints). The automatic restart launcher is included in 1.10.1; install the updated APK so an earlier APK does not replace it with its older launcher.

## Restore previous search setup

```bash
bash "$(cat ~/.aurora/searxng-last-backup)/restore.sh"
```

This stops the new search and restores the saved launcher and active installation pointer. It removes an autostart line only when this setup added it; it keeps installation folders and installed native packages. Search setup is locked so two installers cannot change these files at the same time.

## Build from Termux with GitHub Actions

Download aurora-v1.10.1.zip, then paste:

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.10.1*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```

The build script saves your previous source tree in Downloads, keeps .git, pushes your changes, watches the exact dispatched build, and downloads the APK.

## Validation

Release APK built successfully with Android SDK 36 and Java 17. Host checks passed for dependency failure preserving old files, installation activation and restore preserving later shell edits, concurrent setup rejection, and avoiding unrelated processes when a PID file is stale. The native installer still needs confirmation on your Android device; host checks do not simulate Termux packages or Android C extensions.
