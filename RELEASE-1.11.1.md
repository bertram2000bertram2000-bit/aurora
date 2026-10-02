# Aurora 1.11.1

In **Auto-edit** mode, ordinary commands no longer wait for your approval.

## What changes

- **Terminal (`run_command`)**: if Aurora's guard finds nothing risky in a command (and in the script it runs), it runs straight away. Before it runs, the places it may change are checkpointed as before, so Undo, "Revert to here" and "revert" still work.
- **Android shell (`run_system_command`)**: commands that only read (`dumpsys`, `pm list`, `getprop` and similar) run without asking. Anything that changes the phone still asks, because Shizuku commands have no file checkpoint.
- Still asks in Auto-edit: anything with an AUR-A code (sending data out, `curl | sh`, `git push`, killing processes, settings, app removal, deleting whole folder trees, and so on), and every checkpoint restore.
- Still never runs: anything with an AUR-B code.
- Unchanged: Ask mode asks for every command; Read-only blocks them; Full auto runs ordinary commands and still asks for acknowledged risky ones.
- The Auto-edit description in the mode picker now says so.

## Limits

- "Ordinary" means the guard's static reading of the command found no risk. A program that does something harmful the command line and its script do not show can still run in this mode; the checkpoint restores file changes only.
- Not compiled on a device here (no Android SDK). The new code compiles against stubs on the host; the GitHub Actions build is the real compile.

## Build from Termux with GitHub Actions

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.11.1*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```
