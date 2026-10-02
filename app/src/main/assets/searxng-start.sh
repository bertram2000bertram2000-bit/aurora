#!/data/data/com.termux/files/usr/bin/bash
# Aurora's native Termux launcher, with support for an existing Debian install.
PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
export PATH="$PREFIX/bin:$PATH:/system/bin"
DIR="$HOME/.aurora"
LOG="$DIR/searxng.log"
PIDF="$DIR/searxng.pid"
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
case "${1:-start}" in
    status)
        if healthy; then echo running; elif alive; then echo "starting $(age)"; else echo stopped; fi
        exit 0 ;;
    stop) stop_search; echo stopped; exit 0 ;;
esac
if healthy; then echo running; exit 0; fi
CMD=()
WORK="$HOME"
if [ -f "$DIR/searxng-native.current" ]; then
    IFS= read -r INSTALL < "$DIR/searxng-native.current"
    case "$INSTALL" in "$DIR/searxng-native/"*) ;; *) echo "Invalid native search path" >&2; exit 1 ;; esac
    if [ ! -x "$INSTALL/venv/bin/python" ] || [ ! -f "$INSTALL/settings.yml" ]; then echo not-installed; exit 0; fi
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
command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock >/dev/null 2>&1
cd "$WORK" || exit 1
SETSID=()
command -v setsid >/dev/null 2>&1 && SETSID=(setsid)
printf '=== SearXNG start %s ===\n' "$(date)" > "$LOG"
"${SETSID[@]}" nohup "${CMD[@]}" >> "$LOG" 2>&1 </dev/null 9>&- &
echo $! > "$PIDF"
echo launched
