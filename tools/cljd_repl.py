#!/usr/bin/env python3
"""DEPRECATED: use tools/cljd_repl.bb (Babashka) instead. Kept as a fallback.

Bridge to ClojureDart's socket REPL (NOT nREPL).

Important: ClojureDart's host-side REPL gets wedged if a client connects,
sends one form and immediately disconnects (broken pipe in the JVM watcher
threads). This tool therefore keeps ONE persistent TCP connection alive in a
small local daemon and exposes it over a Unix socket. Every CLI call reuses
that connection.

    python3 tools/cljd_repl.py '(todo.agent/summary)'
    python3 tools/cljd_repl.py '(todo.agent/add! "写周报")'
    python3 tools/cljd_repl.py --raw '(pick!)'
    python3 tools/cljd_repl.py --stop        # stop the bridge daemon
"""

import argparse
import json
import os
import re
import select
import socket
import subprocess
import sys
import time
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOCK = ROOT / "REPL.lock"
UNIX_SOCK = ROOT / ".cljd-repl-bridge.sock"
PIDFILE = ROOT / ".cljd-repl-bridge.pid"
LOGFILE = ROOT / ".cljd-repl-bridge.log"
DEFAULT_TIMEOUT = 120


def read_port():
    try:
        return int(LOCK.read_text(encoding="utf-8").split()[0])
    except (OSError, ValueError, IndexError):
        return None


def drain(sock, seconds=0.4):
    deadline = time.time() + seconds
    while time.time() < deadline:
        r, _, _ = select.select([sock], [], [], 0.1)
        if r:
            try:
                sock.recv(65536)
            except OSError:
                return False
    return True


class REPL:
    def __init__(self):
        self.sock = None
        self.connect()

    def connect(self):
        port = read_port()
        if not port:
            raise RuntimeError(f"No {LOCK}. Start `clj -M:cljd flutter -d macos` first.")
        s = socket.create_connection(("127.0.0.1", port), timeout=10)
        s.settimeout(None)
        drain(s)
        self.sock = s
        print(f"[bridge] connected to REPL port {port}", file=LOGFILE.open("a"))

    def reconnect(self):
        try:
            if self.sock:
                self.sock.close()
        except OSError:
            pass
        self.connect()

    def eval(self, form, timeout=DEFAULT_TIMEOUT):
        token = uuid.uuid4().hex[:12]
        begin, end = f"::CLJD-BEGIN-{token}::", f"::CLJD-END-{token}::"
        wrapped = f'(do (println "{begin}") (prn {form}) (println "{end}"))'
        self.sock.sendall((wrapped + "\n").encode("utf-8"))
        print(f"[bridge] sent form: {wrapped[:160]}", file=LOGFILE.open("a"), flush=True)

        buf = ""
        deadline = time.time() + timeout
        while time.time() < deadline and end not in buf:
            r, _, _ = select.select([self.sock], [], [], 0.5)
            if not r:
                continue
            chunk = self.sock.recv(65536)
            if not chunk:
                raise RuntimeError("ClojureDart REPL closed the connection")
            buf += chunk.decode("utf-8", errors="replace")
        if end not in buf:
            print(f"[bridge] TIMEOUT raw={buf[:2000]!r}", file=LOGFILE.open("a"), flush=True)
            raise TimeoutError("REPL eval timed out. Raw output: " + buf[:2000])

        segment = buf.split(begin, 1)[1].split(end, 1)[0]
        lines = []
        for ln in segment.splitlines():
            ln = re.sub(r"\[[^\]\n]*?[ >][oe=]\)\s?", "", ln)
            ln = ln.rstrip(" _")
            if ln.strip() and not re.match(r"^\S+=>\s*$", ln.strip()):
                lines.append(ln)
        return "\n".join(lines)


def run_daemon():
    if UNIX_SOCK.exists():
        UNIX_SOCK.unlink()
    PIDFILE.write_text(str(os.getpid()), encoding="utf-8")
    repl = REPL()
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind(str(UNIX_SOCK))
    srv.listen(8)

    while True:
        conn, _ = srv.accept()
        try:
            req = b""
            while b"\n" not in req:
                chunk = conn.recv(65536)
                if not chunk:
                    break
                req += chunk
            if not req.strip():
                # Liveness probe from ensure_daemon(): no request, no reconnect.
                continue
            payload = json.loads(req.decode("utf-8"))
            form = payload["form"]
            timeout = int(payload.get("timeout", DEFAULT_TIMEOUT))
            raw = payload.get("raw", False)
            if raw:
                repl.sock.sendall((form + "\n").encode("utf-8"))
                out, ok = "", True
            else:
                out, ok = repl.eval(form, timeout), True
            conn.sendall(json.dumps({"ok": ok, "out": out}).encode("utf-8") + b"\n")
        except Exception as e:  # noqa: BLE001 - relay any error to the caller
            try:
                conn.sendall(json.dumps({"ok": False, "error": str(e)}).encode("utf-8") + b"\n")
            except OSError:
                pass
            try:
                repl.reconnect()
            except Exception:  # noqa: BLE001
                pass
        finally:
            conn.close()


def ensure_daemon():
    if UNIX_SOCK.exists():
        try:
            pid = int(PIDFILE.read_text(encoding="utf-8"))
            os.kill(pid, 0)  # raises if the daemon is gone
            c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            c.settimeout(1)
            c.connect(str(UNIX_SOCK))
            c.close()
            return True
        except (OSError, ValueError):
            UNIX_SOCK.unlink(missing_ok=True)
            PIDFILE.unlink(missing_ok=True)

    log = LOGFILE.open("ab")
    subprocess.Popen(
        [sys.executable, str(Path(__file__).resolve()), "--daemon"],
        stdout=log, stderr=log, start_new_session=True,
    )
    for _ in range(60):
        if UNIX_SOCK.exists():
            try:
                c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                c.settimeout(1)
                c.connect(str(UNIX_SOCK))
                c.close()
                return True
            except OSError:
                pass
        time.sleep(0.1)
    raise RuntimeError(f"Bridge daemon failed to start; see {LOGFILE}")


def call(form, timeout, raw=False):
    ensure_daemon()
    c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    c.settimeout(timeout + 5)
    c.connect(str(UNIX_SOCK))
    c.sendall((json.dumps({"form": form, "timeout": timeout, "raw": raw}) + "\n").encode("utf-8"))
    buf = b""
    while b"\n" not in buf:
        chunk = c.recv(65536)
        if not chunk:
            break
        buf += chunk
    c.close()
    resp = json.loads(buf.decode("utf-8"))
    if not resp["ok"]:
        raise RuntimeError(resp.get("error", "unknown error"))
    return resp.get("out", "")


def stop_daemon():
    try:
        pid = int(PIDFILE.read_text(encoding="utf-8"))
        os.kill(pid, 15)
        print(f"Bridge daemon {pid} stopped")
    except (OSError, ValueError) as e:
        print("No running bridge daemon:", e)
    UNIX_SOCK.unlink(missing_ok=True)
    PIDFILE.unlink(missing_ok=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("expr", nargs="?", help="ClojureDart form to evaluate")
    ap.add_argument("--timeout", type=int, default=DEFAULT_TIMEOUT)
    ap.add_argument("--raw", action="store_true", help="send form verbatim")
    ap.add_argument("--daemon", action="store_true", help=argparse.SUPPRESS)
    ap.add_argument("--stop", action="store_true", help="stop the bridge daemon")
    args = ap.parse_args()

    if args.daemon:
        run_daemon()
        return 0
    if args.stop:
        stop_daemon()
        return 0
    if not args.expr:
        print("Usage: cljd_repl.py '(<clojuredart form>)'", file=sys.stderr)
        return 2

    try:
        try:
            out = call(args.expr, args.timeout, args.raw)
        except OSError:
            # Daemon may have died between tool calls; clear stale files once.
            UNIX_SOCK.unlink(missing_ok=True)
            PIDFILE.unlink(missing_ok=True)
            out = call(args.expr, args.timeout, args.raw)
        print(out, end="")
        return 0
    except Exception as e:  # noqa: BLE001
        print(str(e), file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
