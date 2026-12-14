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
    for candidate in (
        os.path.expanduser("~/storage/shared"),
        "/sdcard",
        os.path.expanduser("~"),
    ):
        if os.path.isdir(candidate):
            return candidate
    return os.getcwd()


def default_agy_cmd(agy_bin: str, cwd: str, add_dirs: list[str]) -> list[str]:
    cmd = [agy_bin, "acp", "--disable-telemetry"]
    seen = {os.path.realpath(cwd)}
    for d in add_dirs:
        if os.path.isdir(d) and os.path.realpath(d) not in seen:
            cmd.extend(["--add-dir", d])
            seen.add(os.path.realpath(d))
    return cmd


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

    def __init__(self, name: str, cmd: list[str], cwd: str) -> None:
        self.name = name
        self.cmd = cmd
        self.cwd = cwd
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

    def attach_client(self, client: ClientConn) -> bool:
        """Attach a verified client, replacing any previous one. Returns warm state."""
        with self._attach_lock:
            with self._lock:
                old_client = self._active_client
                self._active_client = None
            if old_client is not None:
                old_client.close_and_wait()

            with self._lock:
                warm = self._proc is not None and self._proc.poll() is None
                if not warm:
                    self._start_proc_locked()
                self._active_client = client
                return warm

    def detach_client(self, client: ClientConn) -> None:
        with self._lock:
            if self._active_client is client:
                self._active_client = None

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

    def _start_proc_locked(self) -> None:
        self._kill_proc_locked()
        self._reset_init_state_locked()
        proc = subprocess.Popen(
            self.cmd,
            cwd=self.cwd,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=None,
            bufsize=0,
        )
        self._proc = proc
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
        super().__init__(("127.0.0.1", port), RelayRequestHandler)


class RelayRequestHandler(socketserver.BaseRequestHandler):
    def handle(self) -> None:
        server: RelayTCPServer = self.server  # type: ignore[assignment]
        sock: socket.socket = self.request
        buf = bytearray()
        session: AgentSession | None = None
        client: ClientConn | None = None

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

            sock.settimeout(None)
            client = ClientConn(sock)
            warm = session.attach_client(client)
            client.send((json.dumps({"ok": True, "agent": agent_name, "warm": warm}) + "\n").encode("utf-8"))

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


def _wake_lock(acquire: bool) -> None:
    tool = "termux-wake-lock" if acquire else "termux-wake-unlock"
    if shutil.which(tool):
        try:
            subprocess.run([tool], check=False, timeout=5)
        except Exception:
            pass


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
    parser.add_argument("--cwd", default=default_cwd(), help="Working directory for agents and phone MCP")
    parser.add_argument("--add-dir", action="append", default=["/sdcard"], help="Extra dirs passed to default agy")
    parser.add_argument("--agy", default=os.path.expanduser("~/.local/bin/agy"), help="Path to agy binary")
    args = parser.parse_args()

    agy_bin = args.agy if os.path.exists(args.agy) else "agy"
    agent_cmds = _parse_agent_cmds(args.agent_cmd, agy_bin, args.cwd, args.add_dir)
    sessions = {name: AgentSession(name, cmd, args.cwd) for name, cmd in agent_cmds.items()}

    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))

    tcp_server = RelayTCPServer(args.port, args.token, sessions)
    actual_port = tcp_server.server_address[1]
    mcp_server = McpHTTPServer(("127.0.0.1", actual_port + 1), make_mcp_handler(args.token, args.cwd))

    _wake_lock(True)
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
            mcp_server.server_close()
        except Exception:
            pass
        try:
            tcp_server.server_close()
        except Exception:
            pass
        for session in sessions.values():
            session.close()
        _wake_lock(False)


if __name__ == "__main__":
    main()
