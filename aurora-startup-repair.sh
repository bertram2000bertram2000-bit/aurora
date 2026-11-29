#!/data/data/com.termux/files/usr/bin/bash
# Non-destructive bridge/SearXNG startup + diagnostics for Aurora 1.19.4.
# Run INSIDE Termux, not in proot Debian. Does not reinstall or clear user data.
export PATH="${PREFIX:-/data/data/com.termux/files/usr}/bin:$PATH:/system/bin"
DIR="$HOME/.aurora"
mkdir -p "$DIR"
FILE="$DIR/startup-diagnostics-$(date +%Y%m%d-%H%M%S).txt"

# Avoid collecting passwords, tokens or Aurora app data in the diagnostic.
{
  echo '=== Aurora startup diagnostics ==='
  date
  echo "Termux prefix: ${PREFIX:-unknown}"
  echo "Android: $(getprop ro.build.version.release 2>/dev/null || true)"
  echo
  echo '=== Prerequisites ==='
  for cmd in python bash curl; do command -v "$cmd" || echo "MISSING: $cmd"; done
  echo "bridge.py present: $([ -f "$DIR/bridge.py" ] && echo yes || echo no)"
  echo "SearXNG launcher present: $([ -f "$DIR/searxng.sh" ] && echo yes || echo no)"
  echo "SearXNG native pointer present: $([ -f "$DIR/searxng-native.current" ] && echo yes || echo no)"
  echo "token file present: $([ -s "$DIR/token" ] && echo yes || echo no)"
  echo "Termux external-app setting: $(grep '^allow-external-apps' "$HOME/.termux/termux.properties" 2>/dev/null | tail -1 || echo not-set)"
  echo
  echo '=== Bridge ==='
  if [ -f "$DIR/bridge.py" ] && command -v python >/dev/null; then
    python -m py_compile "$DIR/bridge.py" && echo 'bridge Python syntax OK' || echo 'bridge Python syntax FAILED'
    python - <<'PY'
import os, subprocess, sys
path=os.path.expanduser('~/.aurora/bridge.py')
try:
    subprocess.Popen([sys.executable,path],stdin=subprocess.DEVNULL,stdout=open(os.path.expanduser('~/.aurora/bridge-process.log'),'ab'),stderr=subprocess.STDOUT,start_new_session=True,close_fds=True)
    print('Detached bridge startup requested')
except Exception as e:
    print('Bridge process launch error:', repr(e))
PY
    sleep 2
    code=$(curl -sS --max-time 3 -o /dev/null -w '%{http_code}' -H "X-Aurora-Token: $(cat "$DIR/token" 2>/dev/null)" http://127.0.0.1:8732/health 2>/dev/null)
    echo "Bridge HTTP health: ${code:-connection failed} (200 = OK, 401 = token mismatch)"
    if [ "$code" != 200 ]; then
      echo 'Last bridge process messages:'
      tail -n 10 "$DIR/bridge-process.log" 2>/dev/null || true
    fi
  else
    echo 'Missing bridge.py or Python. Copy the bridge setup command in Aurora and run it in Termux.'
  fi
  echo
  echo '=== SearXNG ==='
  if [ -f "$DIR/searxng.sh" ]; then
    bash "$DIR/searxng.sh" start 2>&1 || true
    echo "SearXNG state: $(bash "$DIR/searxng.sh" status 2>&1)"
    echo 'SearXNG startup log (last 30 lines):'
    tail -n 30 "$DIR/searxng.log" 2>/dev/null || true
    echo 'Recent setup log (last 15 lines):'
    latest=$(ls -t "$DIR"/searxng-setup-*.log 2>/dev/null | head -1)
    if [ -n "$latest" ]; then tail -n 15 "$latest"; else echo 'No setup log found'; fi
  else
    echo 'Missing SearXNG launcher. Copy the SearXNG setup command in Aurora and run it in Termux.'
  fi
  echo
  echo '=== Android permission required for auto restart ==='
  echo 'Android Settings > Apps > Aurora > Permissions > Additional permissions > Run commands in Termux environment'
} > "$FILE" 2>&1

if [ -d "$HOME/storage/downloads" ]; then
    cp "$FILE" "$HOME/storage/downloads/aurora-startup-diagnostics.txt" 2>/dev/null &&
      echo 'Diagnostics saved to Downloads/aurora-startup-diagnostics.txt'
fi
cat "$FILE"
echo 'NOTE: the log may contain local file paths or other diagnostic details; review it before sharing.'
