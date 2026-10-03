# Validation logs for 1.15.0

Produced in a Linux environment (WSL 2) as an ordinary non-root user with an empty environment (no `TMPDIR`, no `PYTHONUNBUFFERED`), the way GitHub's build machine runs them, in GitHub's own order: `backend-tests/run.sh`, `search_setup_test.py`, `backend-tests/run-kotlin.sh`, `bridge_memory_test.py`, `pysession_test.py`, `search_launcher_test.py`. Each log ends with its exit status. `run-kotlin.sh` was re-run once (a watch-mode check flaked on timestamp granularity and passed on the immediate re-run); `all-kotlin-tests.log` is the green run.

| File | What |
|---|---|
| all-kotlin-tests.log | Every Kotlin group: guards, checkpoints, slow-search hint, search, governor, jobs, direct file layer and file tools, Termux bridge, bridge update/rollback, setup command, screen/phone/toolbox tools, copy-text conversions, reasoning level, plugin core and plugin tools (manifest validation, store, history/rollback, safe mode, gate contract, script protocol with real bash/Python) |
| JavaTests.log | `backend-tests/run.sh` (system process backend) |
| SearchSetup.log, SearchLauncher.log | Search setup, restore and launcher tests |
| BridgeMemory.log | Bounded command output of bridge v4 |
| PySession.log | `aurora-py` tests |

Lines marked `(info, emulated)` use simulated storage costs, not measurements on a phone.

There is **no Gradle/Android build log** in this release: no Android SDK is available in the development environment. The release build runs in GitHub Actions through `build-in-termux.sh`.
