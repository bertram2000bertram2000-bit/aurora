# Aurora 1.11.3

Fixes one display bug in tool cards. Everything from 1.11.2 (usage percentages, Cline balance, ClinePass API value) is included.

## What was wrong

When a command started as a background job, the card's "Reported to the model" box showed "Started in the background as job job4. It keeps …" cut off at the right edge. Tool output boxes scroll sideways, which suits code and command output but not a sentence, so the rest of the line was hidden until you swiped sideways.

## What it does now

That box wraps its text onto further lines. Code, command output, arguments and diffs still scroll sideways, as before.

## Limits

- Not compiled on a device here (no Android SDK); the GitHub Actions build is the real compile.
- The "ClinePass" line under replies shows the API value only on this version or 1.11.2, not on 1.11.1 or older.

## Build from Termux with GitHub Actions

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.11.3*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```
