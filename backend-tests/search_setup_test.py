#!/usr/bin/env python3
"""Host checks for installer failure, activation, restore and stale PIDs."""
import os
from pathlib import Path
import shlex
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parents[1]
assets = root / 'app/src/main/assets'
launcher = (assets / 'searxng-start.sh').read_text().replace('#!/data/data/com.termux/files/usr/bin/bash', '#!/usr/bin/env bash')
setup = (assets / 'searxng-setup.sh').read_text().replace('#AURORA_LAUNCHER#', launcher).replace('#!/data/data/com.termux/files/usr/bin/bash', '#!/usr/bin/env bash')

def put(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    path.chmod(0o755)

with tempfile.TemporaryDirectory(prefix='aurora-search-test-') as tmp:
    home = Path(tmp)
    bindir = home / 'bin'
    env = dict(os.environ, HOME=str(home), PREFIX=str(home), PATH=str(bindir) + ':' + os.environ['PATH'])
    old = '#!/usr/bin/env bash\necho stopped\n'
    put(home / '.aurora/searxng.sh', old)
    (home / '.bashrc').write_text('# original\n')
    (home / '.aurora/searxng-native.current').write_text('previous-install\n')
    put(bindir / 'pkg', '#!/usr/bin/env bash\n[ "${FAIL_PACKAGES:-0}" != 1 ] || exit 42\n')
    put(bindir / 'git', '#!/usr/bin/env bash\nif [ "$1" = init ]; then mkdir -p "${@: -1}"; fi\ncase "$*" in *rev-parse*) echo a9d99003344ac3879ec45c56c661283482a92a39 ;; esac\n')
    put(bindir / 'curl', '#!/usr/bin/env bash\nexit 0\n')
    python_stub = '''#!/usr/bin/env python3
import os, pathlib, subprocess, sys
args = sys.argv[1:]
if args[:2] == ['-m', 'venv']:
    target = pathlib.Path(args[-1]) / 'bin/python'
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(pathlib.Path(__file__).read_bytes())
    target.chmod(0o755)
elif args[:2] == ['-m', 'pip']:
    if os.environ.get('FAIL_PIP') == '1':
        raise SystemExit(42)
elif '-c' in args:
    pass
elif args and args[0] == '-':
    raise SystemExit(subprocess.call([%s] + args))
else:
    raise SystemExit('Unexpected Python call: ' + repr(args))
''' % repr(sys.executable)
    put(bindir / 'python', python_stub)
    failed = subprocess.run(['bash'], input=setup, text=True, env=dict(env, FAIL_PACKAGES='1'), capture_output=True, timeout=15)
    assert failed.returncode == 42, failed.stdout + failed.stderr
    assert (home / '.aurora/searxng.sh').read_text() == old
    assert (home / '.aurora/searxng-native.current').read_text() == 'previous-install\n'
    assert not (home / '.aurora/searxng-backups').exists()
    print('PASS: failed dependencies stop setup and retain old files')

    partial = home / '.aurora/searxng-native/saved-partial'
    put(partial / 'venv/bin/python', python_stub)
    put(partial / 'src/searx/webapp.py', '# downloaded source fixture\n')
    pip_failed = subprocess.run(['bash'], input=setup, text=True, env=dict(env, FAIL_PIP='1'), capture_output=True, timeout=20)
    assert pip_failed.returncode == 42, pip_failed.stdout + pip_failed.stderr
    assert 'Resuming downloaded search setup:' in pip_failed.stdout
    assert (home / '.aurora/searxng.sh').read_text() == old
    assert (home / '.aurora/searxng-native.current').read_text() == 'previous-install\n'
    assert not (partial / 'settings.yml').exists()
    assert len(list((home / '.aurora/searxng-native').iterdir())) == 1
    print('PASS: dependency build failure leaves active files intact; retry reuses partial download')

    good = subprocess.run(['bash'], input=setup, text=True, env=env, capture_output=True, timeout=20)
    assert good.returncode == 0, good.stdout + good.stderr
    assert (partial / 'settings.yml').exists()
    assert len(list((home / '.aurora/searxng-native').iterdir())) == 1
    assert (home / '.aurora/searxng.sh').read_text().strip() == launcher.strip()
    saved = Path((home / '.aurora/searxng-last-backup').read_text().strip())
    assert (saved / 'searxng.sh').read_text() == old
    assert not (saved / 'autostart-added').exists()
    assert (home / '.bashrc').read_text() == '# original\n', 'setup must not add a .bashrc autostart line'
    with (home / '.bashrc').open('a') as f:
        f.write('# later edit\n')
    restored = subprocess.run(['bash', str(saved / 'restore.sh')], env=env, capture_output=True, text=True, timeout=15)
    assert restored.returncode == 0, restored.stdout + restored.stderr
    assert (home / '.aurora/searxng.sh').read_text() == old
    assert (home / '.aurora/searxng-native.current').read_text() == 'previous-install\n'
    assert (home / '.bashrc').read_text() == '# original\n# later edit\n'
    print('PASS: activation saves a restore point; restore preserves later shell edits')

    lock = (home / '.aurora/searxng-setup.lock').open('w')
    import fcntl
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    blocked = subprocess.run(['bash'], input=setup, text=True, env=env, capture_output=True, timeout=10)
    assert blocked.returncode != 0 and 'already running' in blocked.stdout
    assert (home / '.aurora/searxng.sh').read_text() == old
    lock.close()
    print('PASS: concurrent setup is rejected before package changes')

    put(bindir / 'pkill', '#!/usr/bin/env bash\nexit 1\n')
    put(home / '.aurora/searxng.sh', launcher)
    unrelated = subprocess.Popen(['sleep', '30'])
    try:
        (home / '.aurora/searxng.pid').write_text(str(unrelated.pid))
        stopped = subprocess.run(['bash', str(home / '.aurora/searxng.sh'), 'stop'], env=env, capture_output=True, timeout=10)
        assert stopped.returncode == 0
        assert unrelated.poll() is None
        print('PASS: stale PID does not terminate an unrelated process')
    finally:
        unrelated.terminate()
        unrelated.wait(timeout=3)
