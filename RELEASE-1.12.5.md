# Aurora 1.12.5 — less overhead, bounded background work

This update targets the supplied Android 16/FUSE audit. It removes checkpoint work from read-only commands and reduces memory, CPU and UI pressure. It does not claim a measured speedup or a no-stutter guarantee on the user's phone; that device was not connected during development.

## Install

Install the supplied `aurora-v1.12.5.apk`. It uses the development signing key included in the supplied project and the same application ID, with version code 31. If your existing installation was signed with your own CI key, rebuild with that key to update it; do not uninstall and lose your settings.

For the bridge memory fix and missing search tools, open **Settings → Tools & terminal**, copy the updated setup command and run it in Termux once, then tap Test. Existing installations get the app-side fixes immediately, but their already-installed Python bridge remains the old version until setup is rerun. Bridge v3 remains compatible with the existing command protocol.

The source archive also contains the updated `build-in-termux.sh` for the existing GitHub build workflow.

## What changed

| Area | Change | Effect |
|---|---|---|
| Read-only commands | `read_only=true` skips checkpoint sizing, copying and post-command workspace scans. Known read commands skip these even without the flag. | No full-tree preparation or sealing for inspection/analysis. Script-head and risk checks remain. |
| Chat-wide penalty | Removed `ReadOnlyTrust` and the permanent distrust state. | An earlier write cannot force later analysis through a backup. |
| Actual writes | Explicit writes in the command or inspected script override a mistaken read-only flag. Unknown programs without the flag retain backups. | Undo is preserved for detected changes; read-only is a declaration, not an OS sandbox. |
| Wrong folder | Preserve quoted paths, including spaces and parentheses. | `/storage/emulated/0/EMHQ (1)` no longer invents an additional `/storage/emulated/0/EMHQ` backup root. This is a demonstrated bug consistent with the differing paths in the report; its exact share of the reported 8× discrepancy is unmeasured. |
| Size estimate | Use apparent size instead of allocated FUSE blocks; deduplicate overlapping roots and exclude `.trash`/`.aurora-trash` from enclosing backups. | Small files' allocation overhead no longer drives the payload limit. Explicitly named excluded folders can still be saved. |
| Smaller backups | For commands with fully identified destinations, back up those paths instead of the whole working tree. Unknown destinations/programs retain the broader backup. | Simple file writes, copies and deletions avoid copying thousands of unrelated files. |
| Bounded preparation | Size measurement has a 20-second timeout per root; only one checkpoint snapshot/seal runs at once, with lower CPU priority and best-effort idle I/O priority. | Avoid concurrent backup storms; measurement failures report a useful reason. Archive copying still takes time for genuine large writes. |
| Backup correctness | Tar must complete successfully. An explicitly backed-up symlink requires coverage of its resolved target. New fingerprints include fractional modification times and file modes, and pax archives retain those times. | Avoid claiming incomplete backups are complete; detect rapid same-size edits. Existing checkpoints retain their original fingerprint format. |
| Search scheduling | Up to four background-priority workers, leaving two reported processors free when possible, with at most two queued/running tasks per worker per search. | No future/task allocation for every file; limited speculative I/O. |
| Search correctness | Collect matches in input order, without a global hit counter that lets later fast files suppress earlier slow files. Stop cancels pending work. | Stable first matches and responsive cancellation. |
| Search memory | Cache reduced from 16 million to 4 million characters, plus a 2,048-entry limit. Clear on memory-trim callbacks and when leaving the activity. Reads remain byte-bounded even if files grow. Failed reads are not cached as binary. | Lower retained memory and no unbounded metadata-only cache; transient errors can recover. |
| Workspace traversal | Do not follow symlink directories or files during direct recursive searches. | Prevent cycles and searches outside the workspace. Symlink contents are intentionally omitted from recursive search. |
| Shell scheduling | Two foreground Termux request slots; lower process CPU priority; two-thread defaults for common builds/BLAS and ImageMagick. Explicit existing environment settings are respected. | More scheduling headroom for Android. Detached jobs inherit defaults; their number is not forcibly capped. |
| Job controls | Internal status, collection and Stop requests bypass foreground command slots. | Long-running foreground commands cannot queue Stop behind them. |
| Streaming UI | Text/thinking updates at 80 ms rather than 40 ms; tool-writing progress throttled to the same interval. | Fewer allocations and recompositions during fast model streams, with a small display batching delay. |
| Chat saving | One ordered, conflated save queue per chat, drained when closing. | Avoid concurrent full-history serializations and an older queued save replacing a newer one. |
| Termux bridge | Continuously drain stdout and stderr while retaining at most 400,000 bytes of each. | Verbose commands no longer accumulate their entire output in RAM before truncation. |
| Setup/guidance | Install Python/rg/fd/jq only when missing; prefer bounded search/build parallelism and `$TMPDIR`/`$PREFIX/tmp`; remove claims that tools are instant or unrestricted. | Better tool choices without installing a large media/ML ecosystem unnecessarily. |

## Audit points handled deliberately

- Read-only commands do not need a checkpoint. There is no replacement full-tree “verification” scan.
- No regular-expression blacklist can prove an arbitrary program is read-only. Aurora still checks visible writes and existing risk rules; callers must not label mutating scripts read-only. Filesystem effects from a false opaque claim cannot be undone automatically.
- The old size estimate used allocation blocks, but the report also shows a different path from the selected workspace. Both verified code issues are fixed; no invented 8× numerical explanation is asserted.
- Unreadable data is not silently dropped from a write checkpoint. Restoring an incomplete whole-folder archive could lose files. A write instead reports the problem and can be narrowed or use the existing explicit no-checkpoint approval. Read-only operations bypass this issue entirely.
- List/search truncation was already reported in v1.12.4. That behavior is retained. The built-in content search still caps traversal at 4,000 files and matches at 200; use targeted paths or bounded `rg` for larger trees.
- Nothing was installed on the user's phone from this development environment. Root, Android permissions and companion-app requirements have not changed.
- Termux:API requires its companion app and compatible signing, in addition to CLI helpers. See the [official Termux:API documentation](https://github.com/termux/termux-api). Additional media/data packages should be installed for actual tasks, not all at once.

## Validation

- Android release build: Java 17, Gradle 8.14.3, API 36. `:app:assembleRelease` includes the Android compile, packaging and release vital-lint gate.
- `backend-tests/run-kotlin.sh`: compiles the actual guard, checkpoint, execution, search and Termux code against small Android stand-ins and runs real shell/process regression tests. CI now runs this suite.
- Read-only integration tests assert zero checkpoint/scan calls, same-chat reuse after a write, visible/script writes still backed up, quoted-path accuracy, one-at-a-time checkpoint work and restore behavior.
- Checkpoint tests cover apparent-byte limits with 1,000 tiny files, overlapping roots, excluded trash preserved on restore, sub-second same-size edits, symlink coverage, and legacy checkpoints/watch jobs.
- Search tests cover a 72,000-file walk, cancellation, stable first matches with a deliberately slow first file, bounded lookahead over 20,000 candidates, symlink containment, growing files and transient read errors.
- `bridge_memory_test.py`: 64 MiB on each output stream (128 MiB total), UTF-8, timeouts, and a process that closes its pipes but keeps running. Kept output stays bounded; this is a host test, not an Android memory benchmark.
- Existing Java process tests and Python search setup/launcher tests are retained and run.

No Android device/emulator UI session or thermal/FPS benchmark was performed. Suggested phone check: in the same large workspace, write one small file, then run `rg` and a printing-only Python analysis with `read_only=true`; verify there is no “saving/measuring” pause or chat-wide penalty. Confirm Undo on a small write, and Stop while a search runs.
