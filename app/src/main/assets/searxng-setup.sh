# Aurora: SearXNG web search on this phone (one-time setup, takes a few minutes).
# SearXNG runs inside a small Debian (proot-distro), where all its packages install as ready-made wheels.
pkg install -y proot-distro curl && (proot-distro install debian 2>/dev/null || true) && mkdir -p ~/.aurora && cat > ~/.aurora/searxng-install.sh <<'AURORA_EOF'
set -e
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y python3 python3-venv python3-pip git ca-certificates
[ -d /opt/searxng/.git ] || git clone --depth 1 https://github.com/searxng/searxng /opt/searxng
[ -x /opt/searxng-venv/bin/python ] || python3 -m venv /opt/searxng-venv
/opt/searxng-venv/bin/pip install -U pip setuptools wheel pyyaml msgspec typing_extensions
cd /opt/searxng && /opt/searxng-venv/bin/pip install --use-pep517 --no-build-isolation -e .
KEY=$(head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n')
cat > /opt/searxng/aurora.yml <<YML
use_default_settings: true
general:
  instance_name: "Aurora search"
server:
  bind_address: "127.0.0.1"
  port: 8888
  secret_key: "$KEY"
  limiter: false
  image_proxy: false
search:
  safe_search: 0
  formats:
    - html
    - json
YML
echo "SearXNG installed."
AURORA_EOF
proot-distro login debian -- bash -s < ~/.aurora/searxng-install.sh && cat > ~/.aurora/searxng.sh <<'AURORA_EOF'
#!/data/data/com.termux/files/usr/bin/bash
# Starts SearXNG for Aurora unless it's already running.
curl -fs -m 2 http://127.0.0.1:8888/healthz >/dev/null 2>&1 && exit 0
exec proot-distro login debian -- env SEARXNG_SETTINGS_PATH=/opt/searxng/aurora.yml /opt/searxng-venv/bin/python -m searx.webapp
AURORA_EOF
chmod +x ~/.aurora/searxng.sh && (grep -q 'aurora/searxng.sh' ~/.bashrc 2>/dev/null || echo '(nohup bash ~/.aurora/searxng.sh >/dev/null 2>&1 &)' >> ~/.bashrc) && (nohup bash ~/.aurora/searxng.sh >/dev/null 2>&1 &) && echo 'Starting SearXNG…' && for i in $(seq 1 45); do curl -fs -m 3 'http://127.0.0.1:8888/search?q=aurora&format=json' >/dev/null 2>&1 && echo 'SearXNG is running. Aurora now searches with it.' && break; sleep 2; done
