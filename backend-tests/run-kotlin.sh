#!/usr/bin/env bash
# Reproducible JVM checks of the shipped Kotlin code, using the Android stand-ins in backend-tests.
# With an argument, runs one group only; with none, runs everything in GitHub CI order.
set -euo pipefail
project_dir=$(cd "$(dirname "$0")/.." && pwd)
cd "$project_dir"
test_dir=${AURORA_TEST_CACHE:-${TMPDIR:-/tmp}/aurora-kotlin-tests}
mkdir -p "$test_dir"
only=${1:-}
groups="safety search termux jobs governor directstore workspace phone reply reasoning plugins source attachments context approval loopguard cache chatsearch"
if [ -n "$only" ] && ! printf '%s\n' $groups | grep -qx "$only"; then
  echo "unknown group: $only (groups: $groups)"
  exit 2
fi
want() { [ -z "$only" ] || [ "$only" = "$1" ]; }
maven=https://repo.maven.apache.org/maven2
fetch() {
  if [ ! -s "$test_dir/$1" ]; then curl -fsSL --retry 2 "$maven/$2" -o "$test_dir/$1.part" && mv "$test_dir/$1.part" "$test_dir/$1"; fi
}
fetch compiler.jar org/jetbrains/kotlin/kotlin-compiler-embeddable/2.2.0/kotlin-compiler-embeddable-2.2.0.jar
fetch stdlib.jar org/jetbrains/kotlin/kotlin-stdlib/2.2.0/kotlin-stdlib-2.2.0.jar
fetch script-runtime.jar org/jetbrains/kotlin/kotlin-script-runtime/2.2.0/kotlin-script-runtime-2.2.0.jar
fetch reflect.jar org/jetbrains/kotlin/kotlin-reflect/1.6.10/kotlin-reflect-1.6.10.jar
fetch daemon.jar org/jetbrains/kotlin/kotlin-daemon-embeddable/2.2.0/kotlin-daemon-embeddable-2.2.0.jar
fetch coroutines.jar org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.10.2/kotlinx-coroutines-core-jvm-1.10.2.jar
fetch annotations.jar org/jetbrains/annotations/13.0/annotations-13.0.jar
compile() { java -cp "$test_dir/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "$test_dir/stdlib.jar:$test_dir/coroutines.jar:$test_dir/annotations.jar" "$@"; }
src=app/src/main/kotlin/com/aurora/agent
if want safety; then
  compile "$src"/safety/*.kt backend-tests/common/*.kt backend-tests/stubs/*.kt backend-tests/safety/*.kt -d "$test_dir/safety.jar"
  for suite in CommandGuardTest GuardPrecisionTest FalseAlarmTest ReadOnlyGuardTest CheckpointTest ExecSafetyTest SearchHintTest CheckpointEfficiencyTest CheckpointWideTest CheckpointSpeedTest; do
    java -cp "$test_dir/safety.jar:$test_dir/*" "${suite}Kt"
  done
fi
if want search; then
  compile "$src/tools/FastSearch.kt" "$src/service/GovernorPolicy.kt" backend-tests/common/*.kt backend-tests/search/StubWorkspaceFs.kt backend-tests/termux/StubOs.kt backend-tests/search/FastSearchTest.kt backend-tests/search/SearchQualityTest.kt backend-tests/search/ParallelWalkTest.kt -d "$test_dir/search.jar"
  for suite in FastSearchTest SearchQualityTest ParallelWalkTest; do java -cp "$test_dir/search.jar:$test_dir/*" "${suite}Kt"; done
fi
if want termux; then
  compile "$src/service/Termux.kt" "$src/service/TermuxScripts.kt" "$src/service/PerformanceShell.kt" "$src/service/GovernorPolicy.kt" backend-tests/common/*.kt backend-tests/termux/*.kt -d "$test_dir/termux.jar"
  for suite in TermuxBridgeTest GovernorShellTest SetupCommandTest TermuxUpdateTest; do java -cp "$test_dir/termux.jar:$test_dir/*" "${suite}Kt"; done
fi
if want jobs; then
  compile "$src/service/TermuxJobs.kt" "$src/service/PerformanceShell.kt" "$src/service/GovernorPolicy.kt" backend-tests/common/*.kt backend-tests/jobs/TermuxJobsTest.kt -d "$test_dir/jobs.jar"
  java -cp "$test_dir/jobs.jar:$test_dir/*" TermuxJobsTestKt
fi
if want governor; then
  compile "$src/service/GovernorPolicy.kt" backend-tests/governor/GovernorPolicyTest.kt -d "$test_dir/governor.jar"
  java -cp "$test_dir/governor.jar:$test_dir/*" GovernorPolicyTestKt
fi
if want directstore; then
  # Direct file access (DirectStore) and what the file tools talk to (WorkspaceFs, both modes, undo log). UTF-8 locale:
  # Android file names are UTF-8, and the tests use umlaut and emoji names.
  compile "$src/tools/DirectStore.kt" "$src/service/GovernorPolicy.kt" backend-tests/workspace/StubToolError.kt backend-tests/common/*.kt backend-tests/workspace/DirectStoreTest.kt -d "$test_dir/directstore.jar"
  LC_ALL=C.UTF-8 java -cp "$test_dir/directstore.jar:$test_dir/*" DirectStoreTestKt
fi
if want workspace; then
  compile "$src/tools/WorkspaceFs.kt" "$src/tools/DirectStore.kt" "$src/tools/FastSearch.kt" "$src/service/GovernorPolicy.kt" "$src/data/UndoStore.kt" backend-tests/workspace/Stub*.kt backend-tests/common/*.kt backend-tests/workspace/WorkspaceFsTest.kt -d "$test_dir/workspace.jar"
  LC_ALL=C.UTF-8 java -cp "$test_dir/workspace.jar:$test_dir/*" WorkspaceFsTestKt
fi
if want phone; then
  # Screen reading, the step language, Termux:API actions, the toolbox (ScreenUiTest) and the three tools against a scripted phone
  # (PhoneToolsTest). The real model, tool framework and tool files are compiled; AndroidPhoneBackend only has to compile here.
  compile "$src/model/Model.kt" "$src/model/Providers.kt" "$src/model/ReasoningLevel.kt" "$src/provider/UsageMath.kt" "$src/tools/Tools.kt" "$src/tools/ScreenUi.kt" "$src/tools/BackgroundScreens.kt" "$src/tools/PhoneActions.kt" "$src/tools/DeviceControl.kt" "$src/tools/PhoneTools.kt" "$src/tools/AndroidPhoneBackend.kt" "$src/tools/ShotGrid.kt" backend-tests/phone/*.kt -d "$test_dir/phone.jar"
  for suite in ScreenUiTest PhoneToolsTest; do java -cp "$test_dir/phone.jar:$test_dir/*" "${suite}Kt"; done
fi
if want reply; then
  # What the copy buttons under an AI reply put on the clipboard (Markdown as written, plain text, whole reply), on the real message classes.
  compile "$src/model/ReplyText.kt" "$src/model/InlineMarkdown.kt" "$src/model/Model.kt" "$src/model/Providers.kt" "$src/model/ReasoningLevel.kt" "$src/provider/UsageMath.kt" backend-tests/reply/ReplyTextTest.kt -d "$test_dir/reply.jar"
  java -cp "$test_dir/reply.jar:$test_dir/*" ReplyTextTestKt
fi
if want reasoning; then
  # The reasoning level: what each provider is sent for each level (Auto unchanged), clamping to what a model accepts, and the retry one step
  # lower when a provider refuses a level. Real mapping and retry code on the real model classes.
  compile "$src/provider/Reasoning.kt" "$src/provider/ReasoningRetry.kt" "$src/model/ReasoningLevel.kt" "$src/model/Model.kt" "$src/model/Providers.kt" "$src/provider/UsageMath.kt" backend-tests/reasoning/ReasoningTest.kt -d "$test_dir/reasoning.jar"
  java -cp "$test_dir/reasoning.jar:$test_dir/*" ReasoningTestKt
fi
if want plugins; then
  # Plugins: what may be installed (every manifest rule, hostile input included), the store with
  # history, rollback, per-plugin settings, the audit log and safe mode, the plugin tools' gate
  # contract, the script protocol against real bash and Python, the boot window and crash recovery,
  # the page vocabulary, theme resolution, model presets, observing hooks, the shared call path and
  # the phone-side editor. The tools framework and model are the real files; org.json, Settings,
  # Context and the Termux stubs are the stand-ins the other groups use. deleteTree comes from common.
  compile "$src/plugins/PluginModel.kt" "$src/plugins/PluginValidation.kt" "$src/plugins/PluginPage.kt" "$src/plugins/PluginStore.kt" "$src/plugins/PluginRegistry.kt" \
    "$src/plugins/PluginRunner.kt" "$src/plugins/PluginTools.kt" "$src/plugins/PluginAdminTools.kt" "$src/plugins/PluginCall.kt" "$src/plugins/PluginHooks.kt" "$src/plugins/PluginPresets.kt" \
    "$src/ui/theme/PluginTheme.kt" "$src/provider/DebugLog.kt" \
    "$src/model/Model.kt" "$src/model/Providers.kt" "$src/model/ReasoningLevel.kt" "$src/provider/UsageMath.kt" "$src/tools/Tools.kt" \
    "$src/service/PerformanceShell.kt" "$src/service/GovernorPolicy.kt" \
    "$src"/safety/*.kt backend-tests/common/*.kt backend-tests/stubs/Stubs.kt backend-tests/stubs/StubsService.kt \
    backend-tests/phone/StubJson.kt backend-tests/phone/StubSettings.kt backend-tests/plugins/*.kt -d "$test_dir/plugins.jar"
  for suite in PluginValidationTest PluginStoreTest PluginToolsTest PluginScriptTest PluginBootTest PluginPageTest PluginThemeTest PluginPresetsTest PluginHooksTest PluginCallTest PluginEditorTest; do
    java -cp "$test_dir/plugins.jar:$test_dir/*" "${suite}Kt"
  done
fi
if want source; then
  # The source tools against a real git checkout through the same shell bridge (LocalRunner); the
  # gh tail of source_build is checked as script shape, a live run is a phone step.
  compile "$src/tools/SourceTools.kt" "$src/tools/Tools.kt" \
    "$src/plugins/PluginValidation.kt" "$src/plugins/PluginPage.kt" "$src/plugins/PluginModel.kt" \
    "$src/model/Model.kt" "$src/model/Providers.kt" "$src/model/ReasoningLevel.kt" "$src/provider/UsageMath.kt" \
    "$src/service/PerformanceShell.kt" "$src/service/GovernorPolicy.kt" \
    "$src"/safety/*.kt backend-tests/common/*.kt backend-tests/stubs/Stubs.kt backend-tests/stubs/StubsService.kt \
    backend-tests/phone/StubJson.kt backend-tests/phone/StubSettings.kt \
    backend-tests/plugins/LocalRunner.kt backend-tests/source/SourceToolsTest.kt -d "$test_dir/source.jar"
  java -cp "$test_dir/source.jar:$test_dir/*" SourceToolsTestKt
fi
if want attachments; then
  # read_attachment, host side. (1) FileReaders: what a file is from its first bytes, zip / tar / gzip listings and entries, Word,
  # Excel, PowerPoint and OpenDocument text, line numbers, page ranges, and checkAttachment's rule. (2) AttachmentTools end to end
  # against file-backed attachments, with the Android classes stood in by backend-tests/attachments/StubsAndroid*.kt (the flow and
  # the messages are checked, not Android's own drawing; PDF pages come from a fake renderer). (3) What each model is sent for
  # each attached file (toEntries). The real APK build compiles the same sources against the Android SDK.
  android_stubs="backend-tests/attachments/StubsAndroid*.kt"
  compile "$src/tools/FileReaders.kt" "$src/model/Model.kt" "$src/model/Providers.kt" "$src/model/ReasoningLevel.kt" "$src/provider/UsageMath.kt" \
    backend-tests/attachments/AttachmentReadersTest.kt -d "$test_dir/attachments.jar"
  java -cp "$test_dir/attachments.jar:$test_dir/*" AttachmentReadersTestKt
  compile "$src/tools/FileReaders.kt" "$src/tools/AttachmentTools.kt" "$src/tools/Tools.kt" "$src/model/Model.kt" "$src/model/Providers.kt" \
    "$src/model/ReasoningLevel.kt" "$src/provider/UsageMath.kt" backend-tests/phone/StubJson.kt backend-tests/phone/StubSettings.kt $android_stubs \
    backend-tests/attachments/AttachmentToolsTest.kt -d "$test_dir/attachmenttool.jar"
  java -cp "$test_dir/attachmenttool.jar:$test_dir/*" AttachmentToolsTestKt
  compile "$src/provider/Turns.kt" "$src/model/Model.kt" "$src/model/Providers.kt" "$src/model/ReasoningLevel.kt" "$src/provider/UsageMath.kt" \
    backend-tests/attachments/StubsAndroidNet.kt backend-tests/attachments/TurnsAttachmentTest.kt -d "$test_dir/turns-attachments.jar"
  java -cp "$test_dir/turns-attachments.jar:$test_dir/*" TurnsAttachmentTestKt
fi
if want context; then
  # The context ring: fill from the last request's reported size, colour thresholds, rewinds, unknown windows, cost and cache saving.
  compile "$src/model/ContextStats.kt" "$src/model/Model.kt" "$src/model/Providers.kt" "$src/model/ReasoningLevel.kt" "$src/provider/UsageMath.kt" \
    backend-tests/context/ContextStatsTest.kt -d "$test_dir/context.jar"
  java -cp "$test_dir/context.jar:$test_dir/*" ContextStatsTestKt
fi
if want approval; then
  # The approval notification: one id per waiting request, distinct Accept and Deny addresses, short text.
  compile "$src/service/ApprovalNotice.kt" backend-tests/approval/ApprovalNoticeTest.kt -d "$test_dir/approval.jar"
  java -cp "$test_dir/approval.jar:$test_dir/*" ApprovalNoticeTestKt
fi
if want loopguard; then
  # The loop guard that replaced the 60-step cap: the same tool call 50 times in a row stops the run.
  compile "$src/session/LoopGuard.kt" backend-tests/loopguard/LoopGuardTest.kt -d "$test_dir/loopguard.jar"
  java -cp "$test_dir/loopguard.jar:$test_dir/*" LoopGuardTestKt
fi
if want cache; then
  # Prompt cache: breakpoint placement for both request shapes, and the explanation of a miss (what changed between two requests).
  compile "$src/session/CachePrint.kt" "$src/provider/CacheBreakpoints.kt" "$src/provider/Turns.kt" "$src/model/Model.kt" "$src/model/Providers.kt" "$src/model/ContextStats.kt" \
    "$src/model/ReasoningLevel.kt" "$src/provider/UsageMath.kt" "$src/provider/Reasoning.kt" backend-tests/attachments/StubsAndroidNet.kt backend-tests/cache/CacheTest.kt -d "$test_dir/cache.jar"
  java -cp "$test_dir/cache.jar:$test_dir/*" CacheTestKt
fi
if want chatsearch; then
  # search_chats: documents from real chats, all/any/phrase/regex, accents, parts, tools, places, dates, chat scope, paging, output.
  compile "$src/tools/ChatSearch.kt" "$src/model/Model.kt" "$src/model/Providers.kt" "$src/model/ReasoningLevel.kt" "$src/provider/UsageMath.kt" \
    backend-tests/chatsearch/ChatSearchTest.kt -d "$test_dir/chatsearch.jar"
  java -cp "$test_dir/chatsearch.jar:$test_dir/*" ChatSearchTestKt
fi
