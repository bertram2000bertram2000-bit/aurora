package com.aurora.agent.service

/**
 * Helper scripts that the Termux setup command and the bridge's self-update put in ~/.aurora. They are plain text so
 * the tests can run exactly what ships.
 */
internal object TermuxScripts {
    /**
     * `aurora-py`: a Python interpreter that stays alive between calls (one per session name), so imports and loaded data
     * are paid for once. The agent reaches it with run_command, so it passes through the same safety checks and checkpoints.
     */
    val PYSESSION = """
# Aurora Python session: one long-lived interpreter per session name, so imports and data stay loaded between calls.
#   aurora-py [--session NAME] [--timeout SECONDS] [--cwd DIR] [-c CODE]     code from stdin when -c is not given
#   aurora-py --status | --reset | --stop [--session NAME]
# The last expression's value is shown like in a notebook. Only the Termux user can reach a session: its socket is in a
# private folder and mode 600. A session ends by itself after AURORA_PY_IDLE seconds (default 1800) without a call.
import argparse, ast, fcntl, gc, io, json, os, signal, socket, subprocess, sys, tempfile, time, traceback

VERSION = 1
LIMIT = 200000
RESULT_LIMIT = 20000
IDLE = float(os.environ.get("AURORA_PY_IDLE", "1800"))


def root_dir():
    return os.path.join(os.environ.get("TMPDIR") or tempfile.gettempdir(), "aurora-py-%d" % os.getuid())


def valid_name(name):
    return 0 < len(name) <= 32 and all(c.isalnum() or c in "_-" for c in name)


def sock_path(name):
    return os.path.join(root_dir(), name + ".sock")


def pid_path(name):
    return os.path.join(root_dir(), name + ".pid")


def lock_path(name):
    return os.path.join(root_dir(), name + ".lock")


# ---------------------------------------------------------------- server

class Timeout(BaseException):
    # BaseException, so a bare "except Exception" in the user's code can't swallow the time limit.
    pass


def on_alarm(signum, frame):
    raise Timeout()


def fresh_namespace():
    return {"__name__": "__aurora__", "__builtins__": __builtins__}


def read_line(conn, limit=50000000):
    buf = bytearray()
    while True:
        chunk = conn.recv(65536)
        if not chunk:
            break
        buf += chunk
        if b"\n" in chunk:
            break
        if len(buf) > limit:
            raise ValueError("request too large")
    return bytes(buf)


def text_of(f):
    size = f.seek(0, 2)
    f.seek(0)
    text = f.read(LIMIT).decode("utf-8", "replace")
    if size > LIMIT:
        text += "\n... (output truncated, %d bytes in all)" % size
    return text, size > LIMIT


def format_error(e):
    if isinstance(e, SyntaxError):
        return "".join(traceback.format_exception_only(type(e), e)).rstrip()
    tb = e.__traceback__
    if tb is not None and tb.tb_next is not None:
        tb = tb.tb_next  # leave out this file's own frame
    return "".join(traceback.format_exception(type(e), e, tb)).rstrip()


def run_code(ns, code, cwd, timeout, env):
    out_f = tempfile.TemporaryFile()
    err_f = tempfile.TemporaryFile()
    result = error = None
    timed_out = False
    started = time.monotonic()
    sys.stdout.flush()
    sys.stderr.flush()
    saved = (os.dup(1), os.dup(2))
    os.dup2(out_f.fileno(), 1)  # captured at the file-descriptor level, so os.system() and child processes show up too
    os.dup2(err_f.fileno(), 2)
    # Write-through streams for the length of the call. Python's own stdout buffer (it is a block buffer whenever stdout is not
    # a terminal) would hold print() output until the end, while a child process (os.system, subprocess) writes straight to the
    # file: the child's lines would come out first. Written through, everything arrives in the order it happened.
    real_streams = (sys.stdout, sys.stderr)
    sys.stdout = io.TextIOWrapper(io.FileIO(1, "w", closefd=False), encoding="utf-8", errors="backslashreplace", write_through=True)
    sys.stderr = io.TextIOWrapper(io.FileIO(2, "w", closefd=False), encoding="utf-8", errors="backslashreplace", write_through=True)
    old_handler = signal.signal(signal.SIGALRM, on_alarm)
    try:
        try:
            if cwd and os.path.isdir(cwd):
                os.chdir(cwd)
            for k, v in (env or {}).items():
                if str(k).startswith("AURORA_"):
                    os.environ[str(k)] = str(v)
            signal.setitimer(signal.ITIMER_REAL, max(0.05, float(timeout)))
            tree = ast.parse(code, "<aurora>", "exec")
            last = None
            if tree.body and isinstance(tree.body[-1], ast.Expr):
                last = ast.Expression(tree.body.pop().value)
            exec(compile(tree, "<aurora>", "exec"), ns)
            if last is not None:
                value = eval(compile(last, "<aurora>", "eval"), ns)
                if value is not None:
                    ns["_"] = value
                    result = repr(value)
                    if len(result) > RESULT_LIMIT:
                        result = result[:RESULT_LIMIT] + "... (%d characters in all)" % len(result)
        finally:
            signal.setitimer(signal.ITIMER_REAL, 0)
    except Timeout:
        timed_out = True
    except SystemExit as e:
        error = "SystemExit(%s): the session keeps running. Use aurora-py --stop to end it." % (e.code,)
    except BaseException as e:
        error = format_error(e)
    finally:
        signal.signal(signal.SIGALRM, old_handler)
        try:
            sys.stdout.flush()
            sys.stderr.flush()
            real_streams[0].flush()  # a stream the code kept from an earlier call
            real_streams[1].flush()
        except Exception:
            pass
        sys.stdout, sys.stderr = real_streams
        os.dup2(saved[0], 1)
        os.dup2(saved[1], 2)
        os.close(saved[0])
        os.close(saved[1])
    out, cut_out = text_of(out_f)
    err, cut_err = text_of(err_f)
    out_f.close()
    err_f.close()
    return {"stdout": out, "stderr": err, "result": result, "error": error, "timedOut": timed_out,
            "truncated": cut_out or cut_err, "ms": int((time.monotonic() - started) * 1000)}


def rss_kb():
    try:
        with open("/proc/self/statm") as f:
            return int(f.read().split()[1]) * (os.sysconf("SC_PAGE_SIZE") // 1024)
    except Exception:
        return None


def serve(name):
    d = root_dir()
    os.makedirs(d, mode=0o700, exist_ok=True)
    try:
        os.chmod(d, 0o700)
    except OSError:
        pass
    path = sock_path(name)
    if os.path.exists(path):
        probe = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        try:
            probe.settimeout(1)
            probe.connect(path)
            probe.close()
            return  # another server already answers for this name
        except OSError:
            try:
                os.unlink(path)  # left behind by a crash
            except OSError:
                pass
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind(path)
    os.chmod(path, 0o600)
    srv.listen(8)
    with open(pid_path(name), "w") as f:
        f.write(str(os.getpid()))
    signal.signal(signal.SIGTERM, lambda *a: sys.exit(0))
    if "" not in sys.path:
        sys.path.insert(0, "")
    ns = fresh_namespace()
    born = time.time()
    last_call = time.time()
    calls = 0
    srv.settimeout(IDLE)
    try:
        stop = False
        while not stop:
            try:
                conn, _ = srv.accept()
            except socket.timeout:
                break
            try:
                conn.settimeout(30)
                req = json.loads(read_line(conn) or b"{}")
                action = req.get("action", "exec")
                if action == "exec":
                    calls += 1
                    reply = run_code(ns, req.get("code", ""), req.get("cwd"), req.get("timeout", 120), req.get("env"))
                    last_call = time.time()
                elif action == "reset":
                    ns.clear()
                    ns.update(fresh_namespace())
                    gc.collect()
                    reply = {"ok": True}
                elif action == "status":
                    names = sorted(k for k in ns if not k.startswith("_"))
                    reply = {"ok": True, "pid": os.getpid(), "version": VERSION, "python": sys.version.split()[0],
                             "uptimeSec": int(time.time() - born), "idleSec": int(time.time() - last_call), "calls": calls,
                             "names": names[:200], "rssKb": rss_kb(), "cwd": os.getcwd(), "idleLimitSec": IDLE}
                elif action == "stop":
                    reply = {"ok": True}
                    stop = True
                else:
                    reply = {"error": "unknown action"}
                reply["v"] = VERSION
                conn.sendall((json.dumps(reply) + "\n").encode())
            except (OSError, ValueError):
                pass
            finally:
                try:
                    conn.close()
                except OSError:
                    pass
    finally:
        for p in (path, pid_path(name)):
            try:
                os.unlink(p)
            except OSError:
                pass


# ---------------------------------------------------------------- client

def connect(name, start):
    path = sock_path(name)

    def attempt():
        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        try:
            s.connect(path)
            return s
        except OSError:
            s.close()
            return None

    s = attempt()
    if s or not start:
        return s
    subprocess.Popen([sys.executable, os.path.abspath(__file__), "--serve", name], cwd=os.path.expanduser("~"),
                     stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                     start_new_session=True, close_fds=True)
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        time.sleep(0.05)
        s = attempt()
        if s:
            return s
    return None


def kill_server(name):
    try:
        with open(pid_path(name)) as f:
            os.kill(int(f.read().strip()), signal.SIGKILL)
    except (OSError, ValueError):
        pass
    for p in (sock_path(name), pid_path(name)):
        try:
            os.unlink(p)
        except OSError:
            pass


def call(name, req, wait, start=True):
    s = connect(name, start)
    if s is None:
        return None
    s.settimeout(wait)
    try:
        s.sendall((json.dumps(req) + "\n").encode())
        buf = bytearray()
        while True:
            chunk = s.recv(65536)
            if not chunk:
                break
            buf += chunk
            if b"\n" in chunk:
                break
        return json.loads(buf.decode("utf-8", "replace") or "{}")
    except socket.timeout:
        return {"stuck": True}
    finally:
        s.close()


def main():
    ap = argparse.ArgumentParser(prog="aurora-py", description="Python session that keeps its variables between calls.")
    ap.add_argument("--session", default="main", help="session name (letters, digits, - and _); default main")
    ap.add_argument("--timeout", type=float, default=120, help="seconds the code may run; default 120")
    ap.add_argument("--cwd", default=None, help="folder to run in; default the current folder")
    ap.add_argument("-c", dest="code", default=None, help="code to run (otherwise read from standard input)")
    ap.add_argument("--status", action="store_true", help="show the session's state")
    ap.add_argument("--reset", action="store_true", help="forget all variables, keep the process")
    ap.add_argument("--stop", action="store_true", help="end the session")
    ap.add_argument("--serve", metavar="NAME", help=argparse.SUPPRESS)
    a = ap.parse_args()
    if a.serve:
        if not valid_name(a.serve):
            return 2
        serve(a.serve)
        return 0
    if not valid_name(a.session):
        sys.stderr.write("aurora-py: session names are 1-32 letters, digits, - or _\n")
        return 2
    os.makedirs(root_dir(), mode=0o700, exist_ok=True)
    name = a.session
    if a.status or a.reset or a.stop:
        action = "status" if a.status else ("reset" if a.reset else "stop")
        r = call(name, {"action": action}, 15, start=False)
        if r is None:
            print("session %s is not running" % name)
            return 0
        if r.get("stuck"):
            kill_server(name)
            print("session %s did not answer and was stopped" % name)
            return 0
        if action == "status":
            print(json.dumps(r, indent=1))
        else:
            print("session %s: %s" % (name, "variables cleared" if action == "reset" else "stopped"))
        return 0
    code = a.code if a.code is not None else sys.stdin.read()
    if not code.strip():
        sys.stderr.write("aurora-py: no code (pass -c CODE or pipe it in)\n")
        return 2
    lock = open(lock_path(name), "w")
    fcntl.flock(lock, fcntl.LOCK_EX)  # one call at a time per session; later callers wait their turn
    env = {k: v for k, v in os.environ.items() if k.startswith("AURORA_")}
    r = call(name, {"action": "exec", "code": code, "cwd": a.cwd or os.getcwd(), "timeout": a.timeout, "env": env}, a.timeout + 10)
    if r is None:
        sys.stderr.write("aurora-py: couldn't start the session (is python working?)\n")
        return 3
    if r.get("stuck"):
        kill_server(name)
        sys.stderr.write("aurora-py: the session did not answer within %ds (stuck in native code?) and was stopped; its variables are gone.\n" % (a.timeout + 10))
        return 124
    sys.stdout.write(r.get("stdout", ""))
    if r.get("result") is not None:
        if r.get("stdout") and not r["stdout"].endswith("\n"):
            sys.stdout.write("\n")
        sys.stdout.write("Out: " + r["result"] + "\n")
    sys.stdout.flush()
    sys.stderr.write(r.get("stderr", ""))
    if r.get("error"):
        sys.stderr.write(r["error"] + "\n")
    if r.get("timedOut"):
        sys.stderr.write("aurora-py: stopped after %gs (time limit); the session and its variables are still there.\n" % a.timeout)
        return 124
    return 1 if r.get("error") else 0


if __name__ == "__main__":
    sys.exit(main())
""".trimIndent()

    /**
     * The watchdog an update starts (detached) once the new files are in place: it starts the new bridge and, if that does not
     * answer as the expected version, puts the previous bridge file back and starts it. It is its own file, so a new bridge that
     * is broken cannot take the rollback down with it.
     */
    val SWAP = """
# Aurora bridge swap: started by a bridge update. usage: python swap.py EXPECTED_VERSION
import json, os, shutil, subprocess, sys, time, urllib.request

HOME = os.path.expanduser("~")
PORT = int(os.environ.get("AURORA_BRIDGE_PORT", "8732"))
BRIDGE = os.path.join(HOME, ".aurora", "bridge.py")
TOKEN_FILE = os.path.join(HOME, ".aurora", "token")


def token():
    try:
        with open(TOKEN_FILE) as f:
            return f.read().strip()
    except OSError:
        return ""


def health():
    try:
        r = urllib.request.Request("http://127.0.0.1:" + str(PORT) + "/health", headers={"X-Aurora-Token": token()})
        return json.loads(urllib.request.urlopen(r, timeout=2).read())
    except Exception:
        return None


def start():
    return subprocess.Popen([sys.executable, BRIDGE], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                            stderr=subprocess.DEVNULL, start_new_session=True, close_fds=True)


def main():
    want = int(sys.argv[1])
    time.sleep(1.0)  # the update command's own reply goes out first
    new = start()
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        time.sleep(0.4)
        h = health()
        if h and h.get("version") == want and h.get("pid") == new.pid:
            return 0
        if new.poll() is not None:
            break
    try:
        new.kill()
    except Exception:
        pass
    prev = BRIDGE + ".prev"
    if os.path.exists(prev):
        shutil.copyfile(prev, BRIDGE + ".restore")
        os.replace(BRIDGE + ".restore", BRIDGE)
    if health() is None:  # the previous bridge may still be answering; only start it when nothing does
        start()
    return 1


if __name__ == "__main__":
    sys.exit(main())
""".trimIndent()
}
