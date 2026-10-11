#!/usr/bin/env bash
set -euo pipefail
# Node.js and npm for the agent's scripts. A check of this phone found them missing; install once, never block the build on it.
if command -v pkg >/dev/null 2>&1 && ! command -v node >/dev/null 2>&1; then
    echo "Installing Node.js (nodejs-lts) in Termux..."
    pkg install -y nodejs-lts || echo "Node.js could not be installed now. Ask Aurora to run ensure_tools later, or run: pkg install -y nodejs-lts"
fi
archive=${1:-$(ls -t "$HOME"/storage/downloads/aurora-v1.19.2*.zip 2>/dev/null | head -1)}
test -n "$archive" && test -f "$archive" || { echo "Download aurora-v1.19.2.zip to Downloads first."; exit 1; }
repo_dir="$HOME/aurora"
test -d "$repo_dir/.git" || { echo "Your Git checkout must be at ~/aurora."; exit 1; }
stage_dir=$(mktemp -d "$HOME/aurora-import.XXXXXX")
trap 'rm -rf "$stage_dir"' EXIT
unzip -q "$archive" -d "$stage_dir"
test -f "$stage_dir/aurora/app/build.gradle.kts"
backup_file="$HOME/storage/downloads/aurora-before-1.19.2-$(date +%Y%m%d-%H%M%S).tgz"
tar --exclude=.git -czf "$backup_file" -C "$repo_dir" .
find "$repo_dir" -mindepth 1 -maxdepth 1 ! -name .git -exec rm -rf {} +
cp -a "$stage_dir/aurora/." "$repo_dir/"
cd "$repo_dir"
git add -A
if ! git diff --cached --quiet; then git commit -qm "Aurora 1.19.2: stable attachments for the prompt cache, native-size background screens with a coordinate grid and real touches, bridges start reliably"; fi
git push -q
commit_sha=$(git rev-parse HEAD)
branch_name=$(git branch --show-current)
# A push to main already starts the build: use that run instead of starting a second, identical one.
run_id=""
for attempt in $(seq 1 6); do
    run_id=$(gh run list --workflow build-apk.yml --commit "$commit_sha" -L 5 --json databaseId,status -q '[.[] | select(.status != "completed")][0].databaseId // empty')
    test -z "$run_id" || break
    sleep 3
done
if test -z "$run_id"; then
    gh workflow run build-apk.yml --ref "$branch_name"
    for attempt in $(seq 1 80); do
        run_id=$(gh run list --workflow build-apk.yml --commit "$commit_sha" --event workflow_dispatch -L 1 --json databaseId -q '.[0].databaseId // empty')
        test -z "$run_id" || break
        sleep 3
    done
fi
test -n "$run_id" || { echo "Build did not appear. Open your repo's Actions tab. Backup: $backup_file"; exit 1; }
if ! gh run watch "$run_id" --exit-status; then
    error_file="$HOME/storage/downloads/aurora-build-errors.txt"
    gh run view "$run_id" --log-failed > "$error_file" 2>&1 || true
    tail -80 "$error_file"
    echo "Build failed: send me Downloads/aurora-build-errors.txt"
    echo "Source backup: $backup_file"
    exit 1
fi
apk_dir="$HOME/storage/downloads/aurora-apk"
if test -d "$apk_dir"; then mv "$apk_dir" "$apk_dir-before-$(date +%Y%m%d-%H%M%S)"; fi
gh run download "$run_id" -n aurora-apk -D "$apk_dir"
echo "Install: Downloads/aurora-apk/app-release.apk"
echo "Previous source saved: $backup_file"
