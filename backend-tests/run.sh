#!/usr/bin/env bash
set -euo pipefail
project_dir=$(cd "$(dirname "$0")/.." && pwd)
test_classes=$(mktemp -d)
trap 'rm -rf "$test_classes"' EXIT
javac -d "$test_classes" "$project_dir/app/src/main/java/com/aurora/agent/service/ShellTaskRunner.java" "$project_dir/backend-tests/ShellTaskRunnerTest.java"
java -cp "$test_classes" com.aurora.agent.service.ShellTaskRunnerTest
