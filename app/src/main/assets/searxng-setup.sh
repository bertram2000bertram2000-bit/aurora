# Aurora 1.10.2: SearXNG directly in Termux, without PRoot or Debian.
bash <<'AURORA_NATIVE_SETUP'
set -Eeuo pipefail
export PATH="${PREFIX:-/data/data/com.termux/files/usr}/bin:$PATH:/system/bin"
export GIT_TERMINAL_PROMPT=0 PIP_DISABLE_PIP_VERSION_CHECK=1
DIR="$HOME/.aurora"
mkdir -p "$DIR"
STAMP="$(date +%Y%m%d-%H%M%S)-$$"
LOG="$DIR/searxng-setup-$STAMP.log"
STEP="preflight"
exec > >(tee "$LOG") 2>&1
failed() {
    local code=$?
    trap - ERR
    echo "Setup stopped during: $STEP (exit $code)."
    echo "Setup log: $LOG"
    echo "Existing installation files have been kept."
    if [ -d "$HOME/storage/downloads" ]; then
        cp "$LOG" "$HOME/storage/downloads/aurora-search-errors.txt" 2>/dev/null || true
        echo "Send Downloads/aurora-search-errors.txt if this step fails."
    fi
    exit "$code"
}
trap failed ERR
bounded() {
    STEP="$1"; local limit="$2"; shift 2
    echo "[$STEP] Limit: $limit seconds."
    timeout --kill-after=10s "${limit}s" "$@"
}
command -v timeout >/dev/null
command -v pkg >/dev/null || { echo "Run this in Termux, outside Debian."; exit 1; }
if ! command -v flock >/dev/null; then bounded "Install setup lock" 300 pkg install -y util-linux; fi
exec 9>"$DIR/searxng-setup.lock"
flock -n 9 || { echo "A SearXNG setup is already running. Stop that setup before retrying."; exit 1; }
bounded "Refresh Termux packages" 180 pkg update -y
bounded "Install native dependencies" 600 pkg install -y python python-pip python-ensurepip-wheels python-lxml git curl clang make pkg-config libffi libyaml libxml2 libxslt util-linux
bounded "Test native Python processes" 20 python -u -c 'import subprocess; subprocess.run(["/system/bin/sh", "-c", "exit 0"], check=True); print("Native Python process test passed")'
BASE="$DIR/searxng-native"
COMMIT="a9d99003344ac3879ec45c56c661283482a92a39"
INSTALL=""
shopt -s nullglob
candidates=("$BASE"/*)
for ((i=${#candidates[@]}-1; i>=0; i--)); do
    candidate="${candidates[i]}"
    if [ -f "$candidate/settings.yml" ] || [ ! -f "$candidate/src/searx/webapp.py" ] || [ ! -x "$candidate/venv/bin/python" ]; then continue; fi
    saved_commit="$(timeout --kill-after=2s 5s git -C "$candidate/src" rev-parse HEAD 2>/dev/null || true)"
    if [ "$saved_commit" = "$COMMIT" ]; then INSTALL="$candidate"; break; fi
done
if [ -n "$INSTALL" ]; then
    echo "Resuming downloaded search setup: $INSTALL"
else
    INSTALL="$BASE/$STAMP"
    mkdir -p "$INSTALL"
    git init -q "$INSTALL/src"
    git -C "$INSTALL/src" remote add origin https://github.com/searxng/searxng.git
    bounded "Download SearXNG" 180 git -C "$INSTALL/src" -c http.lowSpeedLimit=1024 -c http.lowSpeedTime=30 fetch -q --depth 1 origin "$COMMIT"
    git -C "$INSTALL/src" checkout -q --detach FETCH_HEAD
    bounded "Create native environment" 90 python -m venv --system-site-packages "$INSTALL/venv"
fi
PY="$INSTALL/venv/bin/python"
"$PY" -c 'import sys; assert sys.prefix != sys.base_prefix, "Expected a virtual environment"'
export PIP_REQUIRE_VIRTUALENV=1
bounded "Install Python build tools" 420 "$PY" -m pip install --timeout 20 --retries 1 "setuptools>=80" "setuptools-scm>=8" wheel pyyaml typing_extensions
"$PY" -c 'import lxml.etree; print("Native lxml:", lxml.etree.LXML_VERSION)'
bounded "Check native HTTP wheel" 90 "$PY" -m pip download --timeout 20 --retries 1 --only-binary=:all: --no-deps curl_cffi==0.16.3 -d "$INSTALL/wheels"
# Use lxml's pre-generated C from the release archive with Termux XML libraries.
# Keep the pinned lxml version; an older system package cannot satisfy it.
export WITHOUT_CYTHON=true
export CFLAGS="${CFLAGS:-} -O1 -g0"
bounded "Build required msgspec 0.21.1" 420 "$PY" -m pip install --timeout 20 --retries 1 --no-build-isolation msgspec==0.21.1
bounded "Install SearXNG" 600 "$PY" -m pip install --timeout 20 --retries 1 --use-pep517 --no-build-isolation -e "$INSTALL/src"
bounded "Verify installed dependencies" 30 "$PY" -m pip check
bounded "Verify imports" 30 "$PY" -c 'import flask, yaml, msgspec, lxml.etree, curl_cffi; print("SearXNG dependencies loaded")'
"$PY" - "$INSTALL/settings.yml" <<'AURORA_CONFIG'
import pathlib, secrets, sys
pathlib.Path(sys.argv[1]).write_text('''use_default_settings: true
general:
  instance_name: "Aurora search"
server:
  bind_address: "127.0.0.1"
  port: 8888
  secret_key: "''' + secrets.token_hex(24) + '''"
  limiter: false
  image_proxy: false
search:
  safe_search: 0
  formats:
    - html
    - json
''')
AURORA_CONFIG
STEP="Save previous search setup"
BACKUP="$DIR/searxng-backups/$STAMP"
mkdir -p "$BACKUP"
for name in searxng.sh searxng-native.current; do
    [ ! -f "$DIR/$name" ] || cp -p "$DIR/$name" "$BACKUP/$name"
done
cat > "$DIR/searxng.sh.new" <<'AURORA_LAUNCHER'
#AURORA_LAUNCHER#
AURORA_LAUNCHER
chmod +x "$DIR/searxng.sh.new"
cat > "$BACKUP/restore.sh" <<'AURORA_RESTORE'
#!/data/data/com.termux/files/usr/bin/bash
set -e
saved="$(cd -- "$(dirname -- "$0")" && pwd)"
dir="$HOME/.aurora"
exec 9>"$dir/searxng-setup.lock"
flock -n 9 || { echo "Stop the running setup before restoring."; exit 1; }
timeout --kill-after=3s 10s "$dir/searxng.sh" stop >/dev/null 2>&1 || true
for name in searxng.sh searxng-native.current; do
    if [ -f "$saved/$name" ]; then cp -p "$saved/$name" "$dir/$name.restore"; mv "$dir/$name.restore" "$dir/$name"; else rm -f "$dir/$name"; fi
done
if [ -f "$saved/autostart-added" ] && [ -f "$HOME/.bashrc" ]; then
    awk 'BEGIN {removed=0} !removed && $0=="(~/.aurora/searxng.sh >/dev/null 2>&1 &)" {removed=1; next} {print}' "$HOME/.bashrc" > "$HOME/.bashrc.aurora-restore"
    chmod --reference="$HOME/.bashrc" "$HOME/.bashrc.aurora-restore"
    mv "$HOME/.bashrc.aurora-restore" "$HOME/.bashrc"
fi
echo "Previous search setup restored. Installed packages and saved installation folders were kept."
AURORA_RESTORE
chmod +x "$BACKUP/restore.sh"
printf '%s\n' "$BACKUP" > "$DIR/searxng-last-backup"
if [ -x "$DIR/searxng.sh" ]; then timeout --kill-after=3s 10s "$DIR/searxng.sh" stop >/dev/null 2>&1 || true; fi
printf '%s\n' "$INSTALL" > "$DIR/searxng-native.current.new"
mv "$DIR/searxng-native.current.new" "$DIR/searxng-native.current"
mv "$DIR/searxng.sh.new" "$DIR/searxng.sh"
if ! grep -q 'aurora/searxng.sh' "$HOME/.bashrc" 2>/dev/null; then
    touch "$BACKUP/autostart-added"
    printf '\n(~/.aurora/searxng.sh >/dev/null 2>&1 &)\n' >> "$HOME/.bashrc"
fi
bounded "Start search" 15 "$DIR/searxng.sh" start
STEP="Wait for search"
ready=0
for attempt in $(seq 1 40); do
    if curl -fsS --max-time 2 http://127.0.0.1:8888/healthz >/dev/null 2>&1; then ready=1; break; fi
    [ "$("$DIR/searxng.sh" status)" != stopped ] || break
    sleep 1
done
if [ "$ready" != 1 ]; then
    echo "Search did not become ready. Last startup messages:"
    tail -n 35 "$DIR/searxng.log" 2>/dev/null || true
    echo "Restore previous setup: bash $BACKUP/restore.sh"
    exit 1
fi
echo "SearXNG is running at http://127.0.0.1:8888. Go back to Aurora and tap Check."
echo "Undo search setup: bash $BACKUP/restore.sh"
echo "Setup log: $LOG"
AURORA_NATIVE_SETUP
