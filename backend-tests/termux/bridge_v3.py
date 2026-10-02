# Aurora bridge: lets the Aurora app run shell commands in Termux over localhost.
# Only answers requests carrying the token from ~/.aurora/token. Listens on 127.0.0.1 only.
import json, os, selectors, signal, subprocess, sys, threading, time, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(os.environ.get("AURORA_BRIDGE_PORT", "8732"))
HOME = os.path.expanduser("~")
TOKEN_FILE = os.path.join(HOME, ".aurora", "token")
VERSION = 3
LIMIT = 400_000
PROCS = {}
LOCK = threading.Lock()


def token():
    try:
        with open(TOKEN_FILE) as f:
            return f.read().strip()
    except OSError:
        return ""


def capture(p, limit):
    # Drain both pipes continuously but retain only a bounded prefix. communicate() used to keep
    # every output byte in RAM before clipping it, enough to kill a 5.5 GB phone on verbose jobs.
    buffers = [bytearray(), bytearray()]
    truncated = [False, False]
    deadline = time.monotonic() + limit
    timed_out = False
    with selectors.DefaultSelector() as sel:
        for i, stream in enumerate((p.stdout, p.stderr)):
            os.set_blocking(stream.fileno(), False)
            sel.register(stream, selectors.EVENT_READ, i)
        while sel.get_map():
            now = time.monotonic()
            if not timed_out and now >= deadline:
                timed_out = True
                stop(p)
            if timed_out and now >= deadline + 4:
                break
            for key, _ in sel.select(0.1):
                try:
                    chunk = os.read(key.fileobj.fileno(), 65536)
                except BlockingIOError:
                    continue
                if not chunk:
                    sel.unregister(key.fileobj)
                    continue
                i = key.data
                room = max(0, LIMIT - len(buffers[i]))
                buffers[i].extend(chunk[:room])
                truncated[i] = truncated[i] or len(chunk) > room
    for stream in (p.stdout, p.stderr):
        stream.close()
    try:
        p.wait(timeout=max(0.1, deadline - time.monotonic()) if not timed_out else 1)
    except subprocess.TimeoutExpired:
        timed_out = True
        stop(p)
        p.wait(timeout=5)
    output = [bytes(b).decode("utf-8", "replace") + ("\n... (output truncated)" if t else "")
              for b, t in zip(buffers, truncated)]
    return output[0], output[1], any(truncated), timed_out


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def reply(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def authorized(self):
        t = token()
        return bool(t) and self.headers.get("X-Aurora-Token", "") == t

    def body(self):
        n = int(self.headers.get("Content-Length", "0") or 0)
        return json.loads(self.rfile.read(n) or b"{}") if n else {}

    def do_GET(self):
        if not self.authorized():
            return self.reply(401, {"error": "bad token"})
        if self.path == "/health":
            return self.reply(200, {"ok": True, "version": VERSION, "home": HOME,
                                    "storage": os.path.isdir("/storage/emulated/0") and os.access("/storage/emulated/0", os.R_OK)})
        self.reply(404, {"error": "not found"})

    def do_POST(self):
        if not self.authorized():
            return self.reply(401, {"error": "bad token"})
        try:
            req = self.body()
        except Exception as e:
            return self.reply(400, {"error": "bad json: " + str(e)})
        if self.path == "/run":
            return self.run(req)
        if self.path == "/kill":
            return self.kill(req.get("id", ""))
        if self.path == "/shutdown":
            self.reply(200, {"ok": True})
            threading.Thread(target=lambda: (time.sleep(0.2), os._exit(0)), daemon=True).start()
            return
        self.reply(404, {"error": "not found"})

    def run(self, req):
        cmd = req.get("command", "")
        rid = str(req.get("id", ""))
        cwd = req.get("cwd") or HOME
        limit = max(1, int(req.get("timeout", 300)))
        if not os.path.isdir(cwd):
            return self.reply(200, {"exit": None, "stdout": "", "stderr": "",
                                    "error": "Folder " + cwd + " isn't reachable from Termux. Run termux-setup-storage in Termux and allow storage access."})
        try:
            p = subprocess.Popen(["bash", "-lc", cmd], cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                 stdin=subprocess.DEVNULL, start_new_session=True)
        except Exception as e:
            return self.reply(200, {"exit": None, "stdout": "", "stderr": "", "error": "Couldn't start bash: " + str(e)})
        with LOCK:
            PROCS[rid] = p
        try:
            so, se, truncated, timed_out = capture(p, limit)
        finally:
            with LOCK:
                PROCS.pop(rid, None)
        code = 124 if timed_out else p.returncode
        self.reply(200, {"exit": code, "stdout": so, "stderr": se, "truncated": truncated, "timedOut": timed_out})

    def kill(self, rid):
        with LOCK:
            p = PROCS.get(str(rid))
        if p is None:
            return self.reply(200, {"ok": False})
        stop(p)
        self.reply(200, {"ok": True})


def stop(p):
    try:
        os.killpg(p.pid, signal.SIGTERM)
    except Exception:
        pass
    def hard():
        time.sleep(3)
        try:
            os.killpg(p.pid, signal.SIGKILL)
        except Exception:
            pass
    threading.Thread(target=hard, daemon=True).start()


def main():
    try:
        server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    except OSError:
        # An older bridge holds the port: ask it to quit, then take over.
        try:
            r = urllib.request.Request("http://127.0.0.1:" + str(PORT) + "/shutdown", data=b"{}", method="POST",
                                       headers={"X-Aurora-Token": token(), "Content-Type": "application/json"})
            urllib.request.urlopen(r, timeout=3).read()
        except Exception:
            pass
        for _ in range(20):
            time.sleep(0.25)
            try:
                server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
                break
            except OSError:
                continue
        else:
            sys.exit(0)
    server.daemon_threads = True
    server.serve_forever()


if __name__ == "__main__":
    main()
