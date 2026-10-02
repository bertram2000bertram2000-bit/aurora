#!/usr/bin/env python3
"""Host checks for the SearXNG launcher: idle stop, lean settings, no wake lock, harmless bare call."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time

root = Path(__file__).resolve().parents[1]
launcher_src = (root / 'app/src/main/assets/searxng-start.sh').read_text().replace(
    '#!/data/data/com.termux/files/usr/bin/bash', '#!/usr/bin/env bash')

FAKE_SERVER = '''
import http.server, sys
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200); self.end_headers(); self.wfile.write(b"ok")
    def log_message(self, *a): pass
http.server.HTTPServer(("127.0.0.1", 8888), H).serve_forever()
'''

def put(path, text, mode=0o755):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    path.chmod(mode)

def healthy():
    import urllib.request
    try:
        return urllib.request.urlopen('http://127.0.0.1:8888/healthz', timeout=1).status == 200
    except Exception:
        return False

def wait_for(cond, seconds):
    end = time.time() + seconds
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.2)
    return cond()

assert not healthy(), 'port 8888 is already in use on this machine'

with tempfile.TemporaryDirectory(prefix='aurora-launcher-test-') as tmp:
    home = Path(tmp)
    bindir = home / 'bin'
    calls = home / 'calls.log'
    install = home / '.aurora/searxng-native/inst'
    env = dict(os.environ, HOME=str(home), PREFIX=str(home), PATH=str(bindir) + ':' + os.environ['PATH'],
               AURORA_SEARCH_IDLE_SEC='4', AURORA_SEARCH_POLL='1')
    launcher = home / '.aurora/searxng.sh'
    put(launcher, launcher_src)
    put(home / 'fake_server.py', FAKE_SERVER)
    # the "venv python": a script that keeps "-m searx.webapp" in the process's command line
    put(install / 'venv/bin/python', '#!/usr/bin/env bash\nexec python3 %s "$@"\n' % (home / 'fake_server.py'))
    (install / 'src').mkdir(parents=True)
    (install / 'settings.yml').write_text(
        'use_default_settings: true\ngeneral:\n  instance_name: "Aurora search"\nserver:\n  port: 8888\n')
    (home / '.aurora/searxng-native.current').write_text(str(install) + '\n')
    for name in ('termux-wake-lock', 'termux-wake-unlock'):
        put(bindir / name, '#!/usr/bin/env bash\necho %s >> %s\n' % (name, calls))

    def run(*args, **kw):
        return subprocess.run(['bash', str(launcher), *args], env=env, capture_output=True, text=True, timeout=30, **kw)

    try:
        # a bare call (the old ~/.bashrc line) must not start anything
        r = run()
        assert r.returncode == 0 and r.stdout == '' and not healthy() and not (home / '.aurora/searxng.pid').exists(), r.stdout + r.stderr
        print('PASS: bare call does nothing')

        r = run('bogus')
        assert r.returncode == 2
        print('PASS: unknown argument is rejected')

        # first start: lean settings, server up, watcher up, no wake lock
        r = run('start')
        assert r.returncode == 0 and r.stdout.strip() == 'launched', r.stdout + r.stderr
        assert wait_for(healthy, 15), 'fake search did not come up'
        cfg = (install / 'settings.yml').read_text()
        assert 'aurora-lean' in cfg and 'keep_only' in cfg and 'enable_metrics: false' in cfg, cfg
        assert (install / 'settings.yml.before-lean').read_text().startswith('use_default_settings: true')
        try:
            import yaml
            data = yaml.safe_load(cfg)
            assert data['use_default_settings']['engines']['keep_only'][0] == 'duckduckgo'
            assert data['general']['enable_metrics'] is False and data['general']['instance_name'] == 'Aurora search'
            assert data['server']['port'] == 8888
            print('PASS: lean settings are valid YAML and keep the user values')
        except ImportError:
            print('SKIP: pyyaml missing, YAML structure not parsed')
        assert wait_for(lambda: (home / '.aurora/searxng-watch.pid').exists(), 5)
        log = calls.read_text() if calls.exists() else ''
        assert 'termux-wake-lock' not in log, log
        print('PASS: start holds no wake lock, starts the idle watcher')

        before = (install / 'settings.yml').read_text()
        run('stop'); assert wait_for(lambda: not healthy(), 10)
        run('start'); assert wait_for(healthy, 15)
        assert (install / 'settings.yml').read_text() == before
        print('PASS: lean settings are applied once')

        # staying in use keeps it alive past the idle limit
        for _ in range(6):
            time.sleep(1)
            run('touch')
        assert healthy(), 'stopped while in use'
        print('PASS: use keeps search running')

        # idle: it stops by itself, and so does the watcher
        assert wait_for(lambda: not healthy(), 15), 'did not stop when idle'
        assert wait_for(lambda: not (home / '.aurora/searxng-watch.pid').exists(), 5)
        assert run('status').stdout.strip() == 'stopped'
        print('PASS: idle search stops by itself')

        # restart on demand
        run('start'); assert wait_for(healthy, 15)
        print('PASS: starts again on demand')

        # an instance started by an older launcher (no watcher) is adopted
        run('stop'); assert wait_for(lambda: not healthy(), 10)
        old = subprocess.Popen(['bash', '-c', 'exec -a x python3 %s -m searx.webapp' % (home / 'fake_server.py')], env=env)
        assert wait_for(healthy, 10)
        r = run('start')
        assert r.stdout.strip() == 'running' and wait_for(lambda: (home / '.aurora/searxng-watch.pid').exists(), 5), r.stdout
        assert wait_for(lambda: not healthy(), 15), 'adopted instance was not stopped when idle'
        old.wait(timeout=5)
        print('PASS: an already running search is adopted and gets the idle timer')

        # other settings stay; a file that already chooses its own engines is left alone
        run('stop'); assert wait_for(lambda: not healthy(), 10)
        (install / 'settings.yml.before-lean').unlink()
        (install / 'settings.yml').write_text('use_default_settings: true\nsearch:\n  safe_search: 2\n')
        run('start'); assert wait_for(healthy, 15)
        mixed = (install / 'settings.yml').read_text()
        assert 'aurora-lean' in mixed and 'safe_search: 2' in mixed, mixed
        run('stop'); assert wait_for(lambda: not healthy(), 10)
        custom = 'use_default_settings:\n  engines:\n    keep_only:\n      - wikipedia\n'
        (install / 'settings.yml').write_text(custom)
        run('start'); assert wait_for(healthy, 15)
        assert (install / 'settings.yml').read_text() == custom
        print('PASS: other settings are kept; a custom engine list is untouched')
    finally:
        subprocess.run(['bash', str(launcher), 'stop'], env=env, capture_output=True, timeout=15)
        subprocess.run(['pkill', '-f', 'fake_server.py'], capture_output=True)
print('ALL OK')
