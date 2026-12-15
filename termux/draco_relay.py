#!/usr/bin/env python3
"""Token-protected localhost ACP relay and phone MCP server for Termux (stdlib only)."""

from __future__ import annotations

import argparse
import hmac
import http.server
import json
import os
import select
import shlex
import shutil
import signal
import socket
import socketserver
import subprocess
import sys
import threading
import time
from typing import Any

_UNSET = object()
MAX_HANDSHAKE_BYTES = 4096
MAX_NDJSON_LINE_BYTES = 8 * 1024 * 1024
MAX_MCP_BODY_BYTES = 1 * 1024 * 1024
MCP_SOCKET_TIMEOUT = 10
MAX_PENDING_HANDSHAKES = 16
DEFAULT_WAKE_IDLE_SECS = 10.0
DEFAULT_LOG_MAX_BYTES = 1024 * 1024
MAX_LOG_LINE_CHARS = 4096
CANCELLED_PERMISSION = {"outcome": {"outcome": "cancelled"}}

MCP_TOOLS = [
    {
        "name": "find_files",
        "description": "Search files and directories by case-insensitive substring on phone storage.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "Filename or path substring to match"},
                "path": {"type": "string", "description": "Root directory (defaults to shared storage)"},
            },
            "required": ["query"],
        },
    },
    {
        "name": "read_file_text",
        "description": "Read a text file or extract text from a PDF file on the phone.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "path": {"type": "string", "description": "Absolute or relative file path"},
                "max_lines": {"type": "integer", "description": "Max lines to return (default 120)"},
            },
            "required": ["path"],
        },
    },
    {
        "name": "phone_shell",
        "description": "Run a Termux shell command (ls, rg, fd, termux-*, rish Shizuku commands, etc.).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "command": {"type": "string", "description": "Shell command line to run via bash -lc"},
            },
            "required": ["command"],
        },
    },
]


def _resolve_path(raw: str, cwd: str) -> str:
    expanded = os.path.expanduser(raw.strip() or ".")
    return expanded if os.path.isabs(expanded) else os.path.join(cwd, expanded)


def _run_mcp_tool(name: str, args: dict[str, Any], cwd: str) -> str:
    if name == "find_files":
        query = str(args.get("query", "")).strip().lower()
        root = _resolve_path(str(args.get("path") or cwd), cwd)
        if not os.path.exists(root):
            return f"Path not found: {root}"
        hits: list[str] = []
        for dirpath, dirnames, filenames in os.walk(root):
            dirnames[:] = [d for d in dirnames if not d.startswith(".") and d != "Android"]
            for entry in dirnames + filenames:
                full = os.path.join(dirpath, entry)
                if not query or query in entry.lower() or query in full.lower():
                    hits.append(full)
                    if len(hits) >= 50:
                        return "\n".join(hits)
        return "\n".join(hits) if hits else f"No files matching '{query}' under {root}"

    if name == "read_file_text":
        path = _resolve_path(str(args.get("path", "")), cwd)
        max_lines = int(args.get("max_lines") or 120)
        if not os.path.isfile(path):
            return f"Not a file: {path}"
        if path.lower().endswith(".pdf"):
            res = subprocess.run(["pdftotext", path, "-"], capture_output=True, text=True, timeout=20)
            text = res.stdout if res.returncode == 0 else res.stderr
        else:
            with open(path, "r", encoding="utf-8", errors="replace") as f:
                text = f.read(65536)
        lines = text.splitlines()
        return "\n".join(lines[:max_lines]) if lines else "(empty file)"

    if name == "phone_shell":
        cmd = str(args.get("command", "")).strip()
        if not cmd:
            return "Empty command"
        bash = "/data/data/com.termux/files/usr/bin/bash"
        shell_bin = bash if os.path.exists(bash) else "bash"
        res = subprocess.run([shell_bin, "-lc", cmd], cwd=cwd, capture_output=True, text=True, timeout=30)
        out = (res.stdout or "") + (("\n" + res.stderr) if res.stderr else "")
        out = out.strip() or f"(exit {res.returncode})"
        return out[:12000]

    return f"Unknown tool: {name}"


def default_cwd() -> str:
    """Shared storage only: Termux home holds agent credentials and must never be the agents' cwd."""
    for candidate in (
        os.path.expanduser("~/storage/shared"),
        "/sdcard",
        "/storage/emulated/0",
    ):
        if os.path.isdir(candidate):
            return candidate
    raise SystemExit(
        "draco_relay: shared storage not found (~/storage/shared, /sdcard, /storage/emulated/0). "
        "Run termux-setup-storage, or pass --cwd."
    )


def resolve_cwd(cwd: str | None) -> str:
    return cwd if cwd else default_cwd()


def default_agy_cmd(agy_bin: str, cwd: str, add_dirs: list[str]) -> list[str]:
    cmd = [agy_bin, "acp", "--disable-telemetry"]
    seen = {os.path.realpath(cwd)}
    for d in add_dirs:
        if os.path.isdir(d) and os.path.realpath(d) not in seen:
            cmd.extend(["--add-dir", d])
            seen.add(os.path.realpath(d))
    return cmd


def agent_signed_in(agent: str) -> bool | None:
    """Best-effort login state, without running the agent.

    agy keeps its OAuth token in ``~/.gemini/antigravity-cli/antigravity-oauth-token-unified``
    (seen on device). A non-empty ``antigravity-oauth-token*`` file there means signed in; the
    directory without one means signed out; no directory (or another agent) means unknown.
    """
    if agent != "agy":
        return None
    cli_dir = os.path.expanduser("~/.gemini/antigravity-cli")
    try:
        names = os.listdir(cli_dir)
    except OSError:
        return None
    for name in names:
        if name.startswith("antigravity-oauth-token"):
            try:
                if os.path.getsize(os.path.join(cli_dir, name)) > 0:
                    return True
            except OSError:
                continue
    return False


def _run_wake_tool(acquire: bool) -> None:
    tool = "termux-wake-lock" if acquire else "termux-wake-unlock"
    path = shutil.which(tool)
    if not path:
        return
    try:
        subprocess.run(
            [path],
            check=False,
            timeout=5,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
    except Exception:
        pass


class WakeLock:
    """Holds ``termux-wake-lock`` only while some session is busy (a prompt in flight or a
    permission request outstanding). Released ``idle_secs`` after the last session goes idle.
    The termux commands run on a worker thread so ACP traffic never waits on them."""

    def __init__(self, idle_secs: float, runner: Any = _run_wake_tool) -> None:
        self.idle_secs = idle_secs
        self._runner = runner
        self._cv = threading.Condition()
        self._busy: set[str] = set()
        self._held = False
        self._idle_since = time.monotonic()
        self._stopped = False
        self._thread = threading.Thread(target=self._loop, daemon=True, name="draco-wake")
        self._thread.start()

    def set_busy(self, key: str, busy: bool) -> None:
        with self._cv:
            was_busy = bool(self._busy)
            if busy:
                self._busy.add(key)
            else:
                self._busy.discard(key)
            if was_busy and not self._busy:
                self._idle_since = time.monotonic()
            self._cv.notify_all()

    def _loop(self) -> None:
        while True:
            with self._cv:
                action: bool | None = None
                while action is None:
                    if self._stopped:
                        return
                    if self._busy and not self._held:
                        self._held = True
                        action = True
                    elif not self._busy and self._held:
                        remaining = self._idle_since + self.idle_secs - time.monotonic()
                        if remaining <= 0:
                            self._held = False
                            action = False
                        else:
                            self._cv.wait(remaining)
                    else:
                        self._cv.wait()
            self._runner(action)

    def close(self) -> None:
        """Stops the worker and releases the lock if held (never unlocks a lock it doesn't hold)."""
        with self._cv:
            self._stopped = True
            self._cv.notify_all()
        self._thread.join(timeout=12)
        with self._cv:
            held = self._held
            self._held = False
        if held:
            self._runner(False)


class RotatingLog:
    """A text sink capped at ``max_bytes`` per file, keeping one rotated ``.1`` copy."""

    def __init__(self, path: str, max_bytes: int) -> None:
        self.path = path
        self.max_bytes = max(1024, max_bytes)
        self._lock = threading.Lock()
        self._file = open(path, "ab")
        self._size = self._file.tell()

    def write(self, text: str) -> int:
        data = text.encode("utf-8", errors="replace")
        with self._lock:
            if self._size > 0 and self._size + len(data) > self.max_bytes:
                self._rotate_locked()
            try:
                self._file.write(data)
                self._file.flush()
            except (OSError, ValueError):
                return len(text)
            self._size += len(data)
        return len(text)

    def _rotate_locked(self) -> None:
        try:
            self._file.close()
            os.replace(self.path, self.path + ".1")
        except OSError:
            pass
        self._file = open(self.path, "ab")
        self._size = self._file.tell()

    def flush(self) -> None:
        pass

    def isatty(self) -> bool:
        return False


def _pump_stderr(name: str, stream: Any) -> None:
    """Copies an agent's stderr into our (log) stderr, one bounded line at a time."""
    try:
        for raw in iter(stream.readline, b""):
            line = raw.decode("utf-8", errors="replace").rstrip("\n")
            if len(line) > MAX_LOG_LINE_CHARS:
                line = line[:MAX_LOG_LINE_CHARS] + "…"
            sys.stderr.write(f"[{name}] {line}\n")
    except (OSError, ValueError):
        pass


def _id_key(req_id: Any) -> str:
    return json.dumps(req_id, sort_keys=True)


class ClientConn:
    """Thread-safe wrapper around one connected relay client socket."""

    def __init__(self, sock: socket.socket) -> None:
        self.sock = sock
        self.wake_r, self.wake_w = os.pipe()
        self.done = threading.Event()
        self._send_lock = threading.Lock()
        self._close_lock = threading.Lock()
        self._signaled = False
        self._closed = False

    def send(self, data: bytes) -> None:
        with self._send_lock:
            if not self._closed:
                self.sock.sendall(data)

    def close_signal(self) -> None:
        with self._close_lock:
            if self._signaled:
                return
            self._signaled = True
            try:
                os.write(self.wake_w, b"x")
            except OSError:
                pass
            try:
                self.sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    def close_and_wait(self) -> None:
        self.close_signal()
        self.done.wait(timeout=2.0)

    def cleanup(self) -> None:
        self.close_signal()
        with self._send_lock:
            self._closed = True
            try:
                self.sock.close()
            except OSError:
                pass
        for fd in (self.wake_r, self.wake_w):
            try:
                os.close(fd)
            except OSError:
                pass
        self.done.set()


class AgentSession:
    """Manages one persistent ACP stdio subprocess and its active client."""

    def __init__(self, name: str, cmd: list[str], cwd: str, wake: WakeLock | None = None) -> None:
        self.name = name
        self.cmd = cmd
        self.cwd = cwd
        self._wake = wake
        # Request ids of session/prompt calls awaiting their response, and of the agent's
        # session/request_permission calls awaiting the client's answer: "busy" while non-empty.
        self._prompts: set[str] = set()
        self._permissions: dict[str, Any] = {}
        self._busy = False
        self._attach_lock = threading.Lock()
        self._lock = threading.Lock()
        self._write_lock = threading.Lock()
        self._proc: subprocess.Popen[bytes] | None = None
        self._cached_init_result: Any = _UNSET
        self._init_in_flight: bool = False
        self._init_internal_id: str | None = None
        self._init_seq: int = 0
        self._init_waiters: list[tuple[ClientConn, Any]] = []
        self._active_client: ClientConn | None = None

    def attach_client(self, client: ClientConn, hello: Any = None) -> bool:
        """Attach a verified client, replacing any previous one. Returns warm state.

        ``hello(warm)`` builds the handshake reply; it is sent before the client is published as
        active, so agent output can never reach the client ahead of it."""
        with self._attach_lock:
            with self._lock:
                old_client = self._active_client
                self._active_client = None
                # The old client's unanswered permission requests can't be answered by the new one.
                orphaned = list(self._permissions.values())
                self._permissions.clear()
                self._update_busy_locked()
            for req_id in orphaned:
                self._write_to_agent(_cancel_permission_line(req_id))
            if old_client is not None:
                old_client.close_and_wait()

            with self._lock:
                warm = self._proc is not None and self._proc.poll() is None
                if not warm:
                    self._start_proc_locked()
                if hello is not None:
                    client.send((json.dumps(hello(warm)) + "\n").encode("utf-8"))
                self._active_client = client
                return warm

    def is_warm(self) -> bool:
        with self._lock:
            return self._proc is not None and self._proc.poll() is None

    def ensure_started(self) -> bool:
        """Starts the agent process if it isn't running, without touching the attached client.
        Returns whether it was already running."""
        with self._attach_lock:
            with self._lock:
                if self._proc is not None and self._proc.poll() is None:
                    return True
                self._start_proc_locked()
                return False

    def detach_client(self, client: ClientConn) -> None:
        with self._lock:
            if self._active_client is not client:
                return
            self._active_client = None
            # Nobody is left to answer these: cancel them so the agent doesn't wait forever.
            orphaned = list(self._permissions.values())
            self._permissions.clear()
            self._update_busy_locked()
        for req_id in orphaned:
            self._write_to_agent(_cancel_permission_line(req_id))

    def _update_busy_locked(self) -> None:
        busy = bool(self._prompts or self._permissions)
        if busy != self._busy:
            self._busy = busy
            if self._wake is not None:
                self._wake.set_busy(self.name, busy)

    def _write_to_agent(self, raw_line: bytes) -> bool:
        with self._lock:
            proc = self._proc
        if proc is None or proc.stdin is None:
            return False
        with self._write_lock:
            try:
                proc.stdin.write(raw_line)
                proc.stdin.flush()
                return True
            except OSError:
                return False

    def _clear_pending_init(self, internal_id: str | None) -> None:
        if internal_id is None:
            return
        with self._lock:
            if self._init_internal_id == internal_id:
                self._init_in_flight = False
                self._init_internal_id = None
                self._init_waiters.clear()

    def _reset_init_state_locked(self) -> None:
        self._cached_init_result = _UNSET
        self._init_in_flight = False
        self._init_internal_id = None
        self._init_waiters.clear()
        self._prompts.clear()
        self._permissions.clear()
        self._update_busy_locked()

    def _start_proc_locked(self) -> None:
        self._kill_proc_locked()
        self._reset_init_state_locked()
        proc = subprocess.Popen(
            self.cmd,
            cwd=self.cwd,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            bufsize=0,
        )
        self._proc = proc
        threading.Thread(
            target=_pump_stderr,
            args=(self.name, proc.stderr),
            daemon=True,
            name=f"acp-stderr-{self.name}",
        ).start()
        threading.Thread(
            target=self._stdout_loop,
            args=(proc,),
            daemon=True,
            name=f"acp-stdout-{self.name}",
        ).start()

    def _kill_proc_locked(self) -> None:
        proc = self._proc
        self._proc = None
        if proc is not None and proc.poll() is None:
            try:
                proc.terminate()
                proc.wait(timeout=1.5)
            except Exception:
                try:
                    proc.kill()
                    proc.wait(timeout=1.5)
                except Exception:
                    pass

    def handle_client_line(self, client: ClientConn, raw_line: bytes) -> None:
        try:
            msg = json.loads(raw_line)
        except Exception:
            msg = None

        if isinstance(msg, dict) and "id" in msg:
            method = msg.get("method")
            with self._lock:
                if method == "session/prompt":
                    self._prompts.add(_id_key(msg["id"]))
                    self._update_busy_locked()
                elif method is None and self._permissions.pop(_id_key(msg["id"]), _UNSET) is not _UNSET:
                    self._update_busy_locked()

        internal_init_id: str | None = None
        if isinstance(msg, dict) and msg.get("method") == "initialize":
            req_id = msg.get("id")
            with self._lock:
                if self._cached_init_result is not _UNSET:
                    resp = {
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "result": self._cached_init_result,
                    }
                    try:
                        client.send((json.dumps(resp) + "\n").encode("utf-8"))
                    except OSError:
                        client.close_signal()
                    return
                if self._init_in_flight:
                    self._init_waiters.append((client, req_id))
                    return
                self._init_seq += 1
                internal_init_id = f"__draco_init_{self._init_seq}__"
                self._init_in_flight = True
                self._init_internal_id = internal_init_id
                self._init_waiters.append((client, req_id))
                forwarded = dict(msg)
                forwarded["id"] = internal_init_id
                raw_line = (json.dumps(forwarded) + "\n").encode("utf-8")

        with self._lock:
            proc = self._proc
        if proc is None or proc.stdin is None:
            self._clear_pending_init(internal_init_id)
            client.close_signal()
            return
        with self._write_lock:
            try:
                proc.stdin.write(raw_line)
                proc.stdin.flush()
            except OSError:
                self._clear_pending_init(internal_init_id)
                client.close_signal()

    def _stdout_loop(self, proc: subprocess.Popen[bytes]) -> None:
        assert proc.stdout is not None
        try:
            while True:
                line = proc.stdout.readline()
                if not line:
                    break
                if not line.endswith(b"\n"):
                    line += b"\n"
                with self._lock:
                    init_id = self._init_internal_id
                if init_id is not None:
                    try:
                        msg = json.loads(line)
                    except Exception:
                        msg = None
                    if isinstance(msg, dict) and msg.get("id") == init_id and ("result" in msg or "error" in msg):
                        with self._lock:
                            if self._init_internal_id == init_id:
                                self._init_in_flight = False
                                self._init_internal_id = None
                                waiters = list(self._init_waiters)
                                self._init_waiters.clear()
                                is_ok = "result" in msg and "error" not in msg
                                if is_ok:
                                    self._cached_init_result = msg["result"]
                                active = self._active_client
                            else:
                                waiters = []
                                active = None
                                is_ok = False
                        for w_client, w_req_id in waiters:
                            if w_client is active:
                                reply = (
                                    {"jsonrpc": "2.0", "id": w_req_id, "result": msg["result"]}
                                    if is_ok
                                    else {"jsonrpc": "2.0", "id": w_req_id, "error": msg["error"]}
                                )
                                try:
                                    w_client.send((json.dumps(reply) + "\n").encode("utf-8"))
                                except OSError:
                                    w_client.close_signal()
                        continue
                cancel_id: Any = _UNSET
                with self._lock:
                    tracked = self._prompts
                if b'"session/request_permission"' in line or (
                    tracked and (b'"result"' in line or b'"error"' in line)
                ):
                    try:
                        msg = json.loads(line)
                    except Exception:
                        msg = None
                    if isinstance(msg, dict) and "id" in msg:
                        key = _id_key(msg["id"])
                        with self._lock:
                            if msg.get("method") == "session/request_permission":
                                if self._active_client is None:
                                    cancel_id = msg["id"]
                                else:
                                    self._permissions[key] = msg["id"]
                            elif "method" not in msg:
                                self._prompts.discard(key)
                            self._update_busy_locked()
                if cancel_id is not _UNSET:
                    # No client to ask: answer "cancelled" now so the agent never hangs.
                    self._write_to_agent(_cancel_permission_line(cancel_id))
                    continue
                with self._lock:
                    client = self._active_client
                if client is not None:
                    try:
                        client.send(line)
                    except OSError:
                        client.close_signal()
        finally:
            try:
                proc.wait(timeout=2.0)
            except Exception:
                pass
            with self._lock:
                if self._proc is proc:
                    self._proc = None
                    self._reset_init_state_locked()
                client = self._active_client
            if client is not None:
                client.close_signal()

    def close(self) -> None:
        with self._lock:
            client = self._active_client
            self._active_client = None
        if client is not None:
            client.close_and_wait()
        with self._lock:
            self._kill_proc_locked()


def _cancel_permission_line(req_id: Any) -> bytes:
    return (json.dumps({"jsonrpc": "2.0", "id": req_id, "result": CANCELLED_PERMISSION}) + "\n").encode("utf-8")


def _send_json_line(sock: socket.socket, payload: dict[str, Any]) -> None:
    sock.sendall((json.dumps(payload) + "\n").encode("utf-8"))


def _read_handshake_line(sock: socket.socket, buf: bytearray, timeout: float = 5.0) -> bytes | None:
    deadline = time.monotonic() + timeout
    while True:
        nl = buf.find(b"\n")
        if nl >= 0:
            if nl > MAX_HANDSHAKE_BYTES:
                return None
            line = bytes(buf[:nl])
            del buf[: nl + 1]
            return line
        if len(buf) > MAX_HANDSHAKE_BYTES:
            return None
        rem = deadline - time.monotonic()
        if rem <= 0:
            return None
        ready, _, _ = select.select([sock], [], [], rem)
        if not ready:
            return None
        chunk = sock.recv(65536)
        if not chunk:
            return None
        buf.extend(chunk)


class RelayTCPServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(
        self,
        port: int,
        token: str,
        sessions: dict[str, AgentSession],
    ) -> None:
        self.token = token
        self.sessions = sessions
        # Caps connections that haven't proven the token yet (each may wait 5 s for its hello).
        self.handshake_slots = threading.BoundedSemaphore(MAX_PENDING_HANDSHAKES)
        super().__init__(("127.0.0.1", port), RelayRequestHandler)


class RelayRequestHandler(socketserver.BaseRequestHandler):
    def handle(self) -> None:
        server: RelayTCPServer = self.server  # type: ignore[assignment]
        sock: socket.socket = self.request
        buf = bytearray()
        session: AgentSession | None = None
        client: ClientConn | None = None

        if not server.handshake_slots.acquire(blocking=False):
            try:
                sock.close()
            except OSError:
                pass
            return
        slot_held = True

        def release_slot() -> None:
            nonlocal slot_held
            if slot_held:
                slot_held = False
                server.handshake_slots.release()

        try:
            raw_line = _read_handshake_line(sock, buf)
            if raw_line is None:
                return
            try:
                hello = json.loads(raw_line.decode("utf-8"))
            except Exception:
                _send_json_line(sock, {"ok": False, "error": "bad token"})
                return

            if not isinstance(hello, dict):
                _send_json_line(sock, {"ok": False, "error": "bad token"})
                return

            client_token = str(hello.get("token", ""))
            if not hmac.compare_digest(client_token, server.token):
                _send_json_line(sock, {"ok": False, "error": "bad token"})
                return
            release_slot()

            if hello.get("control") == "shutdown":
                # Draco is rotating the token: stop agents and exit so a new relay can bind the ports.
                _send_json_line(sock, {"ok": True, "shutdown": True})
                for s in server.sessions.values():
                    s.close()
                threading.Thread(target=server.shutdown, daemon=True, name="draco-shutdown").start()
                return

            agent_name = str(hello.get("agent", ""))
            session = server.sessions.get(agent_name)
            if session is None:
                _send_json_line(sock, {"ok": False, "error": "unknown agent"})
                return

            if hello.get("control") == "ping":
                # Health check: never attaches, so it can't evict a client mid-turn. With "start" it
                # also pre-starts the agent process (Draco's warm-up); "warm" is the state before that.
                warm = session.ensure_started() if hello.get("start") is True else session.is_warm()
                _send_json_line(sock, {"ok": True, "warm": warm, "signedIn": agent_signed_in(agent_name)})
                return

            sock.settimeout(None)
            client = ClientConn(sock)
            signed_in = agent_signed_in(agent_name)
            session.attach_client(
                client,
                lambda warm: {"ok": True, "agent": agent_name, "warm": warm, "signedIn": signed_in},
            )

            while True:
                too_big = False
                while True:
                    nl = buf.find(b"\n")
                    if nl < 0:
                        if len(buf) > MAX_NDJSON_LINE_BYTES:
                            too_big = True
                        break
                    if nl > MAX_NDJSON_LINE_BYTES:
                        too_big = True
                        break
                    line = bytes(buf[: nl + 1])
                    del buf[: nl + 1]
                    if line.strip():
                        session.handle_client_line(client, line)

                if too_big:
                    try:
                        client.send((json.dumps({"ok": False, "error": "line too large"}) + "\n").encode("utf-8"))
                    except OSError:
                        pass
                    break

                ready, _, _ = select.select([sock, client.wake_r], [], [])
                if client.wake_r in ready:
                    break
                if sock in ready:
                    chunk = sock.recv(65536)
                    if not chunk:
                        break
                    buf.extend(chunk)
        except OSError:
            pass
        finally:
            release_slot()
            if session is not None and client is not None:
                session.detach_client(client)
            if client is not None:
                client.cleanup()
            else:
                try:
                    sock.close()
                except OSError:
                    pass


class McpHTTPServer(http.server.ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True


def make_mcp_handler(token: str, cwd: str) -> type[http.server.BaseHTTPRequestHandler]:
    expected_auth = f"Bearer {token}".encode("utf-8")

    class McpHandler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        timeout = MCP_SOCKET_TIMEOUT

        def log_message(self, format: str, *args: Any) -> None:
            sys.stderr.write(f"[draco-mcp] {format % args}\n")

        def _write_json(self, status: int, body: dict[str, Any]) -> None:
            raw = json.dumps(body).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(raw)
            self.wfile.flush()
            self.close_connection = True

        def _authorized(self) -> bool:
            auth = self.headers.get("Authorization", "")
            return hmac.compare_digest(auth.encode("utf-8", errors="replace"), expected_auth)

        def do_POST(self) -> None:
            if not self._authorized():
                self._write_json(401, {"error": "unauthorized"})
                return
            if self.path != "/mcp":
                self._write_json(404, {"error": "not found"})
                return
            raw_len = self.headers.get("Content-Length")
            if raw_len is None:
                length = 0
            else:
                try:
                    length = int(raw_len.strip())
                except ValueError:
                    self._write_json(400, {"error": "invalid Content-Length"})
                    return
            if length < 0:
                self._write_json(400, {"error": "invalid Content-Length"})
                return
            if length > MAX_MCP_BODY_BYTES:
                self._write_json(413, {"error": "payload too large"})
                return
            try:
                raw_body = self.rfile.read(length)
                if len(raw_body) < length:
                    self._write_json(400, {"error": "incomplete body"})
                    return
                try:
                    msg = json.loads(raw_body.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError):
                    self._write_json(
                        400,
                        {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Parse error"}},
                    )
                    return
                if not isinstance(msg, dict):
                    self._write_json(
                        200,
                        {"jsonrpc": "2.0", "id": None, "error": {"code": -32600, "message": "Invalid Request"}},
                    )
                    return
                method = msg.get("method", "")
                req_id = msg.get("id")
                if method == "server/discover":
                    self._write_json(
                        200,
                        {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": "Method not found"}},
                    )
                    return
                if method == "initialize":
                    self._write_json(
                        200,
                        {
                            "jsonrpc": "2.0",
                            "id": req_id,
                            "result": {
                                "protocolVersion": "2025-11-25",
                                "capabilities": {"tools": {}},
                                "serverInfo": {"name": "draco-phone-mcp", "version": "0.1.0"},
                            },
                        },
                    )
                    return
                if method == "tools/list":
                    self._write_json(200, {"jsonrpc": "2.0", "id": req_id, "result": {"tools": MCP_TOOLS}})
                    return
                if method == "tools/call":
                    params = msg.get("params")
                    if not isinstance(params, dict):
                        params = {}
                    tool_args = params.get("arguments")
                    if not isinstance(tool_args, dict):
                        tool_args = {}
                    text = _run_mcp_tool(str(params.get("name", "")), tool_args, cwd)
                    self._write_json(
                        200,
                        {"jsonrpc": "2.0", "id": req_id, "result": {"content": [{"type": "text", "text": text}]}},
                    )
                    return
                if req_id is None:
                    self.send_response(202)
                    self.send_header("Content-Length", "0")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.close_connection = True
                    return
                self._write_json(
                    200,
                    {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": f"Unknown: {method}"}},
                )
            except OSError:
                self.close_connection = True
            except Exception as exc:
                self._write_json(500, {"error": str(exc)})

    return McpHandler


def _parse_agent_cmds(raw_items: list[str], agy_bin: str, cwd: str, add_dirs: list[str]) -> dict[str, list[str]]:
    cmds: dict[str, list[str]] = {"agy": default_agy_cmd(agy_bin, cwd, add_dirs)}
    for item in raw_items:
        if "=" not in item:
            raise ValueError(f"--agent-cmd must be NAME=CMD, got: {item}")
        name, cmd_str = item.split("=", 1)
        name = name.strip()
        parsed = shlex.split(cmd_str)
        if not name or not parsed:
            raise ValueError(f"Invalid --agent-cmd: {item}")
        cmds[name] = parsed
    return cmds


def main() -> None:
    parser = argparse.ArgumentParser(description="Token-protected ACP relay and phone MCP server for Draco.")
    parser.add_argument("--token", required=True, help="Hex authentication token")
    parser.add_argument("--port", type=int, default=8766, help="Loopback TCP port (MCP runs on port+1)")
    parser.add_argument(
        "--agent-cmd",
        action="append",
        default=[],
        help="Agent command override as NAME=CMD (repeatable, e.g. agy='agy acp ...')",
    )
    parser.add_argument("--cwd", default=None, help="Working directory for agents and phone MCP (default: shared storage)")
    parser.add_argument("--add-dir", action="append", default=["/sdcard"], help="Extra dirs passed to default agy")
    parser.add_argument("--agy", default=os.path.expanduser("~/.local/bin/agy"), help="Path to agy binary")
    parser.add_argument(
        "--log-file",
        default=os.path.expanduser("~/.draco-relay.log"),
        help="Where relay and agent output goes ('-' keeps stdout/stderr)",
    )
    parser.add_argument("--log-max-bytes", type=int, default=DEFAULT_LOG_MAX_BYTES, help=argparse.SUPPRESS)
    parser.add_argument(
        "--wake-idle-secs",
        type=float,
        default=DEFAULT_WAKE_IDLE_SECS,
        help="Release termux-wake-lock this long after the last reply finishes",
    )
    args = parser.parse_args()
    args.cwd = resolve_cwd(args.cwd)

    if args.log_file != "-":
        # Termux keeps RUN_COMMAND output in memory for its result callback: log to a capped file instead.
        log = RotatingLog(args.log_file, args.log_max_bytes)
        sys.stdout = log  # type: ignore[assignment]
        sys.stderr = log  # type: ignore[assignment]

    agy_bin = args.agy if os.path.exists(args.agy) else "agy"
    agent_cmds = _parse_agent_cmds(args.agent_cmd, agy_bin, args.cwd, args.add_dir)
    wake = WakeLock(args.wake_idle_secs)
    sessions = {name: AgentSession(name, cmd, args.cwd, wake) for name, cmd in agent_cmds.items()}

    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))

    tcp_server = RelayTCPServer(args.port, args.token, sessions)
    actual_port = tcp_server.server_address[1]
    mcp_server = McpHTTPServer(("127.0.0.1", actual_port + 1), make_mcp_handler(args.token, args.cwd))

    mcp_thread = threading.Thread(target=mcp_server.serve_forever, daemon=True, name="draco-mcp")
    mcp_thread.start()

    print(
        f"Draco ACP relay listening on 127.0.0.1:{actual_port} (MCP on 127.0.0.1:{actual_port + 1}/mcp, cwd={args.cwd})",
        flush=True,
    )
    try:
        tcp_server.serve_forever()
    except (KeyboardInterrupt, SystemExit):
        pass
    finally:
        try:
            mcp_server.shutdown()
        except Exception:
            pass
        for session in sessions.values():
            session.close()
        # Unlock (only if held) BEFORE the ports close: Draco starts a new relay once the port is
        # free, and a late unlock from this process would drop the new relay's lock.
        wake.close()
        try:
            mcp_server.server_close()
        except Exception:
            pass
        try:
            tcp_server.server_close()
        except Exception:
            pass


if __name__ == "__main__":
    main()
