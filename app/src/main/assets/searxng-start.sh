#!/data/data/com.termux/files/usr/bin/bash
# Aurora's native Termux launcher, with support for an existing Debian install.
# Light on the phone: it loads few search engines, holds no wake lock, and stops itself after
# AURORA_SEARCH_IDLE_MIN minutes (default 10) without a search. Aurora starts it again when needed.
PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
export PATH="$PREFIX/bin:$PATH:/system/bin"
DIR="$HOME/.aurora"
LOG="$DIR/searxng.log"
PIDF="$DIR/searxng.pid"
WATCHF="$DIR/searxng-watch.pid"
USED="$DIR/searxng.used"
IDLE_SEC="${AURORA_SEARCH_IDLE_SEC:-$(( ${AURORA_SEARCH_IDLE_MIN:-10} * 60 ))}"
POLL_SEC="${AURORA_SEARCH_POLL:-60}"
MODULE="searx.""webapp"
PATTERN="searx[.]webapp"
mkdir -p "$DIR"
healthy() { curl -fs --max-time 2 http://127.0.0.1:8888/healthz >/dev/null 2>&1; }
search_pid() {
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
    kill -0 "$1" 2>/dev/null && tr '\0' ' ' < "/proc/$1/cmdline" 2>/dev/null | grep -q "$PATTERN"
}
alive() {
    if [ -f "$PIDF" ]; then
        local pid="$(cat "$PIDF" 2>/dev/null)"
        search_pid "$pid" && return 0
    fi
    pgrep -f "$PATTERN" >/dev/null 2>&1
}
age() { echo $(( $(date +%s) - $(stat -c %Y "$PIDF" 2>/dev/null || date +%s) )); }
stop_search() {
    if [ -f "$PIDF" ]; then
        local pid="$(cat "$PIDF" 2>/dev/null)"
        search_pid "$pid" && kill "$pid" 2>/dev/null || true
    fi
    pkill -f "$PATTERN" 2>/dev/null || true
    rm -f "$PIDF"
}
watcher_pid() {
    local pid="$(cat "$WATCHF" 2>/dev/null)"
    case "$pid" in ''|*[!0-9]*) return 1 ;; esac
    kill -0 "$pid" 2>/dev/null && tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null | grep -q "searxng.sh"
}
stop_watcher() {
    watcher_pid && kill "$(cat "$WATCHF")" 2>/dev/null
    rm -f "$WATCHF"
}
# Makes a settings.yml that still loads every search engine lean (once). The old file is kept next to it.
# Only the plain "use_default_settings: true" line is replaced; other settings stay. A file that already
# lists its own engines (use_default_settings as a table) is left alone.
lean_settings() {
    local f="$1"
    [ -f "$f" ] || return 0
    grep -q 'aurora-lean' "$f" 2>/dev/null && return 0
    grep -q '^use_default_settings: true$' "$f" || return 0
    cp -p "$f" "$f.before-lean" 2>/dev/null || return 0
    sed -i \
        -e 's/^use_default_settings: true$/# aurora-lean: only these engines are loaded (less memory). Undo: mv settings.yml.before-lean settings.yml\nuse_default_settings:\n  engines:\n    keep_only:\n      - duckduckgo\n      - brave\n      - startpage\n      - google\n      - bing\n      - mojeek\n      - wikipedia\n      - wikidata/' \
        -e 's/^  instance_name: "Aurora search"$/&\n  enable_metrics: false/' "$f"
}
# Runs in the background after SearXNG starts: ends SearXNG when nobody has searched for a while.
watch_search() {
    echo $$ > "$WATCHF"
    while sleep "$POLL_SEC"; do
        alive || break
        local last="$(stat -c %Y "$USED" 2>/dev/null || echo 0)"
        if [ $(( $(date +%s) - last )) -ge "$IDLE_SEC" ]; then stop_search; break; fi
    done
    rm -f "$WATCHF"
}
start_watcher() {
    watcher_pid && return 0
    local SS=()
    command -v setsid >/dev/null 2>&1 && SS=(setsid)
    "${SS[@]}" nohup bash "$0" watch >/dev/null 2>&1 </dev/null 9>&- &
}
case "${1:-}" in
    '') exit 0 ;; # an old ~/.bashrc line starts this with no argument; it must not start anything
    status)
        if healthy; then echo running; elif alive; then echo "starting $(age)"; else echo stopped; fi
        exit 0 ;;
    stop) stop_watcher; stop_search; echo stopped; exit 0 ;;
    watch) watch_search; exit 0 ;;
    touch) touch "$USED"; exit 0 ;;
    start) ;;
    *) echo "usage: searxng.sh start|stop|status|touch" >&2; exit 2 ;;
esac
touch "$USED"
if healthy; then start_watcher; echo running; exit 0; fi
CMD=()
WORK="$HOME"
if [ -f "$DIR/searxng-native.current" ]; then
    IFS= read -r INSTALL < "$DIR/searxng-native.current"
    case "$INSTALL" in "$DIR/searxng-native/"*) ;; *) echo "Invalid native search path" >&2; exit 1 ;; esac
    if [ ! -x "$INSTALL/venv/bin/python" ] || [ ! -f "$INSTALL/settings.yml" ]; then echo not-installed; exit 0; fi
    lean_settings "$INSTALL/settings.yml"
    CMD=(env SEARXNG_SETTINGS_PATH="$INSTALL/settings.yml" "$INSTALL/venv/bin/python" -m "$MODULE")
    WORK="$INSTALL/src"
else
    ROOTFS="$PREFIX/var/lib/proot-distro/installed-rootfs/debian"
    NEWROOT="$PREFIX/var/lib/proot-distro/containers/debian/rootfs"
    [ ! -d "$NEWROOT" ] || ROOTFS="$NEWROOT"
    if [ ! -x "$ROOTFS/opt/searxng-venv/bin/python" ] || [ ! -f "$ROOTFS/opt/searxng/aurora.yml" ]; then echo not-installed; exit 0; fi
    CMD=(proot-distro login debian -- env SEARXNG_SETTINGS_PATH=/opt/searxng/aurora.yml /opt/searxng-venv/bin/python -m "$MODULE")
fi
if alive; then
    if [ "$(age)" -lt 90 ]; then echo "starting $(age)"; exit 0; fi
    stop_search
    sleep 1
fi
# No wake lock: Aurora keeps the CPU awake while it searches. Free one an older version took.
command -v termux-wake-unlock >/dev/null 2>&1 && termux-wake-unlock >/dev/null 2>&1
cd "$WORK" || exit 1
SETSID=()
command -v setsid >/dev/null 2>&1 && SETSID=(setsid)
printf '=== SearXNG start %s ===\n' "$(date)" > "$LOG"
"${SETSID[@]}" nohup "${CMD[@]}" >> "$LOG" 2>&1 </dev/null 9>&- &
echo $! > "$PIDF"
start_watcher
echo launched
