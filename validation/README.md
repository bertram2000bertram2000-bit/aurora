# Validation logs for 1.13.2

Produced on a development computer (Linux, 2 cores) as an ordinary non-root user with an empty environment (no `TMPDIR`, no `PYTHONUNBUFFERED`), the way GitHub's build machine runs them, with `bash backend-tests/run-kotlin.sh`, `bash backend-tests/run.sh` and the Python tests named below. Each log ends with its exit status.

| File | What |
|---|---|
| all-kotlin-tests.log | Every Kotlin group: guards, checkpoints, slow-search hint, search, governor, jobs, direct file layer and file tools, Termux bridge, bridge update/rollback, setup command, screen/phone/toolbox tools, copy-text conversions |
| JavaTests.log | `backend-tests/run.sh` (system process backend) |
| SearchSetup.log, SearchLauncher.log | Search setup, restore and launcher tests |
| BridgeMemory.log | Bounded command output of bridge v4 |
| PySession.log | `aurora-py` tests |

Lines marked `(info, emulated)` use simulated storage costs, not measurements on a phone.

There is **no Gradle/Android build log** in this release: the Android SDK and the Maven/Google hosts were not reachable in the development environment. The release build runs in GitHub Actions through `build-in-termux.sh`.
