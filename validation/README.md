# Validation logs for 1.17.0

Produced in a Linux environment (WSL 2) as an ordinary non-root user with an empty environment (no `TMPDIR`, no `PYTHONUNBUFFERED`), the way GitHub's build machine runs them, in GitHub's own order: `backend-tests/run.sh`, `search_setup_test.py`, `backend-tests/run-kotlin.sh`, `bridge_memory_test.py`, `pysession_test.py`, `search_launcher_test.py`. Each log ends with its exit status. `all-kotlin-tests.log` is the green run (1,692 checks in 35 groups).

| File | What |
|---|---|
| all-kotlin-tests.log | Every Kotlin group: guards, checkpoints, slow-search hint, search, governor, jobs, direct file layer and file tools, Termux bridge, bridge update/rollback, setup command, screen/phone/toolbox tools, copy-text conversions, reasoning level, the eleven plugin suites (validation with the schema shape and fix hints; store with history, phone-side save, crash marker and safe mode; admin tools with scaffold, dry run and the invalid-content gate; the script protocol with real bash/Python; the boot window and crash recovery; pages with every node rule and binding; theme slots, hex parsing and resolution; presets and model matching; hooks with approval, serial runs and payload bounds; the shared call path and its floor; the phone editor's manifest saves and file guards) and the source group (real git through the shell bridge: confinement, read/write/edit, diff, revert, branch naming, push-failure and clean-tree paths, build-script shape) |
| JavaTests.log | `backend-tests/run.sh` (system process backend) |
| SearchSetup.log, SearchLauncher.log | Search setup, restore and launcher tests |
| BridgeMemory.log | Bounded command output of bridge v4 |
| PySession.log | `aurora-py` tests |

Lines marked `(info, emulated)` use simulated storage costs, not measurements on a phone.

Two conventions this release: `run-kotlin.sh` now takes an optional group name (`plugins`, `source`, …) so `source_test` can run one area — CI and these logs call it with no argument, which runs everything. The plugins group's new suites run against real temporary folders; the source suite runs real `git` on a temporary checkout.

There is **no Gradle/Android build log** in this release: no Android SDK is available in the development environment. The release build runs in GitHub Actions through `build-in-termux.sh`, and the new Compose UI is compiled there for the first time.

## 1.18.0

`attachments-1.18.0.log` is the new `attachments` group: `read_attachment`'s readers (FileReaders), the tool end to end on file-backed attachments (AttachmentTools, with the Android classes stood in by `backend-tests/attachments/StubsAndroid*.kt`), and what each model is sent per attached file (Turns). 106 checks. The full host suite also passed (1,800 checks, no failures) with the group included; that run used Kotlin 2.0.21 from the local Gradle install, because the Maven repository was not reachable. `all-kotlin-tests.log` is still the 1.17.0 run.

`context-1.18.0.log` is the new `context` group: the numbers behind the context ring (fill from the last request's reported size, thresholds, rewinds, unknown windows, cost totals, cache saving, recent list), 57 checks on the real `ContextStats.kt`. Run with Kotlin 2.0.21 from the local Gradle install, as above. The ring's drawing and sheet are Compose code and are compiled by the GitHub build.

## 1.19.0

`all-kotlin-tests-1.19.0.log` is the whole host suite, with Kotlin 2.2.0 from the compiler distribution, because the Maven repository wasn't reachable here; CI fetches it from Maven as usual. Three groups are new:

- `cache`: breakpoints, the miss explanation, trailers and compaction.
- `chatsearch`: the search_chats engine.
- `GuardPrecisionTest`, in `safety`: evidence, variables, loops, local targets, service imports, narrow kills.

`phone` gained the background-screen playtest checks. The other CI scripts (`run.sh`, `search_setup_test.py`, `bridge_memory_test.py`, `pysession_test.py`, `search_launcher_test.py`) passed unchanged. The bridge's Java (`VirtualDisplayHost`, `SystemBridgeService`) was compiled against stand-ins for the Android classes. There's still no Android SDK here, so the APK build in GitHub Actions is the first full compile (now with R8).

