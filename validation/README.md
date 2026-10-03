# Validation logs for 1.16.0

Produced in a Linux environment (WSL 2) as an ordinary non-root user with an empty environment (no `TMPDIR`, no `PYTHONUNBUFFERED`), the way GitHub's build machine runs them, in GitHub's own order: `backend-tests/run.sh`, `search_setup_test.py`, `backend-tests/run-kotlin.sh`, `bridge_memory_test.py`, `pysession_test.py`, `search_launcher_test.py`. Each log ends with its exit status. `all-kotlin-tests.log` is the green run (1,511 checks in 27 groups).

| File | What |
|---|---|
| all-kotlin-tests.log | Every Kotlin group: guards, checkpoints, slow-search hint, search, governor, jobs, direct file layer and file tools, Termux bridge, bridge update/rollback, setup command, screen/phone/toolbox tools, copy-text conversions, reasoning level, and the five plugin suites (manifest validation with the schema shape and fix hints; store with history, phone-side save, crash marker and safe mode; admin tools with scaffold, dry run and the invalid-content gate; the script protocol with real bash/Python; the boot window and crash recovery) |
| JavaTests.log | `backend-tests/run.sh` (system process backend) |
| SearchSetup.log, SearchLauncher.log | Search setup, restore and launcher tests |
| BridgeMemory.log | Bounded command output of bridge v4 |
| PySession.log | `aurora-py` tests |

Lines marked `(info, emulated)` use simulated storage costs, not measurements on a phone.

One test fix in this release: the watch-mode check "a real change inside `.git` is a finding" was the only watch case that mutated immediately after creating the marker; on a coarse host-filesystem clock the two could share a timestamp tick and the change became invisible (the flake recorded in the 1.15.0 handover). It now waits 50 ms like its sibling checks. Product code is untouched (real commands run for seconds); the checkpoint suite passed five consecutive standalone runs and the full suite is green.

There is **no Gradle/Android build log** in this release: no Android SDK is available in the development environment. The release build runs in GitHub Actions through `build-in-termux.sh`.
