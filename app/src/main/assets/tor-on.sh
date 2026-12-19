#!/data/data/com.termux/files/usr/bin/bash
# Starts Tor for Aurora's web_search (SOCKS 127.0.0.1:9050) if it isn't already up.
# Aurora writes this file to ~/.aurora/tor-on.sh and runs it (from Tor.kt, like the SearXNG launcher).
# Detached, so the Termux command returns at once and the 30-minute command limit can't stop it.
DIR="$HOME/.aurora"
mkdir -p "$DIR/tor-data"
if (exec 3<>/dev/tcp/127.0.0.1/9050) 2>/dev/null; then echo "tor already running"; exit 0; fi
if ! command -v tor >/dev/null 2>&1; then echo "tor is not installed: pkg install tor"; exit 1; fi
setsid nohup tor --SocksPort 127.0.0.1:9050 --DataDirectory "$DIR/tor-data" >> "$DIR/tor.log" 2>&1 </dev/null &
echo $! > "$DIR/tor.pid"
echo "tor started (pid $(cat "$DIR/tor.pid"))"
