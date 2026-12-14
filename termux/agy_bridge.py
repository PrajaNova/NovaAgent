#!/usr/bin/env python3
"""Localhost HTTP-to-stdio bridge for `agy acp` inside Termux (stdlib only)."""

from __future__ import annotations

import argparse
import http.server
import json
import os
import re
import select
import shlex
import subprocess
import sys
import threading
import time
from typing import Any

DANGEROUS_CMD_RE = re.compile(
    r"(^|\s|;|&&|\|\|)(rm\s+-[^\n]*r|mkfs\b|dd\s+if=|reboot\b|shutdown\b|pm\s+(uninstall|clear)\b|>\s*/dev/)",
    re.IGNORECASE,
)

SAFE_TOOLS = {
    "read_file",
    "list_dir",
    "find_by_name",
    "grep_search",
    "search_web",
}


class AcpProcess:
    """Manages one persistent `agy acp` stdio subprocess."""

    def __init__(
        self,
        cmd: list[str],
        cwd: str,
        allow_all: bool = False,
        mcp_url: str | None = None,
        thought_level: str = "low",
    ) -> None:
        self.cmd = cmd
        self.cwd = cwd
        self.allow_all = allow_all
        self.mcp_url = mcp_url
        self.thought_level = thought_level
        self._lock = threading.Lock()
        self._proc: subprocess.Popen[bytes] | None = None
        self._buf = bytearray()
        self._next_id = 1
        self._agent_info: dict[str, Any] = {}
        self._session_id: str | None = None
        self._session_used = False

    def _start(self) -> None:
        self.close()
        self._proc = subprocess.Popen(
            self.cmd,
            cwd=self.cwd,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            bufsize=0,
        )
        self._buf.clear()
        self._next_id = 1
        self._session_id = None
        res = self._rpc(
            "initialize",
            {"protocolVersion": 1, "clientInfo": {"name": "draco-launcher", "version": "0.1.0"}},
            timeout=15.0,
        )
        self._agent_info = res.get("agentInfo", {})

    def _ensure_started(self) -> None:
        if self._proc is None or self._proc.poll() is not None:
            self._start()

    def close(self) -> None:
        if self._proc is not None:
            try:
                self._proc.kill()
                self._proc.wait(timeout=2)
            except Exception:
                pass
            self._proc = None
            self._session_id = None
            self._session_used = False

    def _send(self, payload: dict[str, Any]) -> None:
        assert self._proc is not None and self._proc.stdin is not None
        self._proc.stdin.write((json.dumps(payload) + "\n").encode("utf-8"))
        self._proc.stdin.flush()

    def _readline(self, timeout: float) -> str:
        assert self._proc is not None and self._proc.stdout is not None
        fd = self._proc.stdout.fileno()
        deadline = time.monotonic() + timeout
        while True:
            nl = self._buf.find(b"\n")
            if nl >= 0:
                line = bytes(self._buf[: nl + 1])
                del self._buf[: nl + 1]
                return line.decode("utf-8")
            rem = deadline - time.monotonic()
            if rem <= 0:
                raise TimeoutError("Timed out waiting for agy acp output")
            ready, _, _ = select.select([fd], [], [], rem)
            if not ready:
                raise TimeoutError("Timed out waiting for agy acp output")
            chunk = os.read(fd, 65536)
            if not chunk:
                err = ""
                if self._proc.stderr is not None:
                    try:
                        err = self._proc.stderr.read().decode("utf-8", errors="replace").strip()
                    except Exception:
                        pass
                raise RuntimeError(f"agy acp exited unexpectedly{': ' + err if err else ''}")
            self._buf.extend(chunk)

    def _handle_server_request(self, msg: dict[str, Any]) -> None:
        if msg.get("method") != "session/request_permission":
            return
        params = msg.get("params") or {}
        tool_call = params.get("toolCall") or {}
        name = tool_call.get("name", "")
        args = tool_call.get("args") or {}
        allow = self.allow_all or self._is_safe_call(name, args)
        option_id = "allow" if allow else "deny"
        self._send(
            {
                "jsonrpc": "2.0",
                "id": msg["id"],
                "result": {"outcome": {"outcome": "selected", "optionId": option_id}},
            }
        )

    @staticmethod
    def _is_safe_call(name: str, args: dict[str, Any]) -> bool:
        if name in SAFE_TOOLS:
            return True
        if name == "call_mcp_tool":
            tool_name = str(args.get("ToolName") or args.get("toolName") or "")
            tool_args = args.get("Arguments") or args.get("arguments") or {}
            if tool_name in {"find_files", "read_file_text"}:
                return True
            if tool_name == "phone_shell" and isinstance(tool_args, dict):
                cmd = str(tool_args.get("command") or "")
                return bool(cmd.strip()) and not DANGEROUS_CMD_RE.search(cmd)
            return False
        if name == "run_command":
            cmd = str(args.get("CommandLine") or args.get("command") or "")
            return bool(cmd.strip()) and not DANGEROUS_CMD_RE.search(cmd)
        return False

    def _rpc(self, method: str, params: dict[str, Any], timeout: float = 60.0) -> dict[str, Any]:
        req_id = self._next_id
        self._next_id += 1
        self._send({"jsonrpc": "2.0", "id": req_id, "method": method, "params": params})
        deadline = time.monotonic() + timeout
        while True:
            rem = max(0.1, deadline - time.monotonic())
            line = self._readline(rem)
            msg = json.loads(line)
            if "method" in msg and "id" in msg:
                self._handle_server_request(msg)
                continue
            if msg.get("id") == req_id:
                if "error" in msg:
                    raise RuntimeError(msg["error"].get("message", str(msg["error"])))
                return msg.get("result") or {}

    def _new_session(self) -> str:
        mcp_servers = (
            [{"type": "http", "name": "phone", "url": self.mcp_url, "headers": []}]
            if self.mcp_url
            else []
        )
        res = self._rpc("session/new", {"cwd": self.cwd, "mcpServers": mcp_servers}, timeout=15.0)
        sid = res["sessionId"]
        opts = res.get("configOptions") or []
        thought_opt = next((o for o in opts if o.get("id") == "thought_level"), None)
        if thought_opt and thought_opt.get("currentValue") != self.thought_level:
            self._rpc(
                "session/set_config_option",
                {"sessionId": sid, "configId": "thought_level", "value": self.thought_level},
                timeout=10.0,
            )
        self._session_id = sid
        self._session_used = False
        return sid

    def health(self) -> dict[str, Any]:
        with self._lock:
            self._ensure_started()
            if not self._session_id:
                self._new_session()
            return {"ok": True, "agent": self._agent_info, "cwd": self.cwd, "thoughtLevel": self.thought_level}

    def prompt(self, text: str, reset_session: bool = False, timeout: float = 85.0) -> str:
        with self._lock:
            self._ensure_started()
            if not self._session_id or (reset_session and self._session_used):
                self._new_session()
            self._session_used = True

            req_id = self._next_id
            self._next_id += 1
            self._send(
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "method": "session/prompt",
                    "params": {
                        "sessionId": self._session_id,
                        "prompt": [{"type": "text", "text": text}],
                    },
                }
            )
            chunks: list[str] = []
            deadline = time.monotonic() + timeout
            while True:
                rem = max(0.1, deadline - time.monotonic())
                line = self._readline(rem)
                msg = json.loads(line)
                if "method" in msg and "id" in msg:
                    self._handle_server_request(msg)
                    continue
                if msg.get("method") == "session/update":
                    update = (msg.get("params") or {}).get("update") or {}
                    if update.get("sessionUpdate") == "agent_message_chunk":
                        content = update.get("content") or {}
                        if content.get("type") == "text":
                            chunks.append(content.get("text", ""))
                    continue
                if msg.get("id") == req_id:
                    if "error" in msg:
                        raise RuntimeError(msg["error"].get("message", str(msg["error"])))
                    return "".join(chunks).strip()


def format_prompt(payload: dict[str, Any]) -> str:
    user_input = str(payload.get("input", "")).strip()
    now = str(payload.get("now", "")).strip()
    tools_prompt = str(payload.get("toolsPrompt", "")).strip()
    parts: list[str] = []
    if tools_prompt:
        parts.append(tools_prompt)
    if now:
        parts.append(f"Current local time: {now}")
    parts.append(f"User request: {user_input}")
    return "\n\n".join(parts)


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


def _run_mcp_tool(name: str, args: dict[str, Any], cwd: str, allow_all: bool) -> str:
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
        if not allow_all and DANGEROUS_CMD_RE.search(cmd):
            return "Blocked potentially destructive command"
        bash = "/data/data/com.termux/files/usr/bin/bash"
        shell_bin = bash if os.path.exists(bash) else "bash"
        res = subprocess.run([shell_bin, "-lc", cmd], cwd=cwd, capture_output=True, text=True, timeout=30)
        out = (res.stdout or "") + (("\n" + res.stderr) if res.stderr else "")
        out = out.strip() or f"(exit {res.returncode})"
        return out[:12000]

    return f"Unknown tool: {name}"


def make_handler(acp: AcpProcess) -> type[http.server.BaseHTTPRequestHandler]:
    class BridgeHandler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        def log_message(self, format: str, *args: Any) -> None:
            sys.stderr.write(f"[agy-bridge] {format % args}\n")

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

        def do_GET(self) -> None:
            if self.path != "/health":
                self._write_json(404, {"error": "not found"})
                return
            try:
                self._write_json(200, acp.health())
            except Exception as exc:
                self._write_json(503, {"ok": False, "error": str(exc)})

        def do_POST(self) -> None:
            if self.path == "/mcp":
                self._handle_mcp()
                return
            if self.path != "/prompt":
                self._write_json(404, {"error": "not found"})
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
                payload = json.loads(self.rfile.read(length).decode("utf-8"))
                if not isinstance(payload, dict) or not str(payload.get("input", "")).strip():
                    self._write_json(400, {"error": "missing input"})
                    return
                history = payload.get("history") or []
                reply = acp.prompt(
                    format_prompt(payload),
                    reset_session=(len(history) == 0),
                )
                self._write_json(200, {"text": reply})
            except Exception as exc:
                self._write_json(502, {"error": str(exc)})

        def _handle_mcp(self) -> None:
            try:
                length = int(self.headers.get("Content-Length", "0"))
                msg = json.loads(self.rfile.read(length).decode("utf-8"))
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
                    params = msg.get("params") or {}
                    text = _run_mcp_tool(
                        str(params.get("name", "")),
                        params.get("arguments") or {},
                        acp.cwd,
                        acp.allow_all,
                    )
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
            except Exception as exc:
                self._write_json(500, {"error": str(exc)})

    return BridgeHandler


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


def run_self_check() -> None:
    import http.client

    fake_acp = """
import json, sys
while True:
    line = sys.stdin.readline()
    if not line:
        break
    msg = json.loads(line)
    m = msg.get("method")
    if m == "initialize":
        print(json.dumps({"jsonrpc": "2.0", "id": msg["id"], "result": {"protocolVersion": 1, "agentInfo": {"name": "Fake ACP", "version": "0"}}}), flush=True)
    elif m == "session/new":
        print(json.dumps({"jsonrpc": "2.0", "id": msg["id"], "result": {"sessionId": "s1"}}), flush=True)
    elif m == "session/prompt":
        print(json.dumps({"jsonrpc": "2.0", "id": "p1", "method": "session/request_permission", "params": {"sessionId": "s1", "toolCall": {"name": "run_command", "args": {"CommandLine": "rish -c 'svc wifi disable'"}}, "options": []}}), flush=True)
        perm_reply = json.loads(sys.stdin.readline())
        assert perm_reply["result"]["outcome"]["optionId"] == "allow", perm_reply
        print(json.dumps({"jsonrpc": "2.0", "method": "session/update", "params": {"sessionId": "s1", "update": {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "Wi-Fi turned off."}}}}), flush=True)
        print(json.dumps({"jsonrpc": "2.0", "id": msg["id"], "result": {"stopReason": "end_turn"}}), flush=True)
"""
    acp = AcpProcess([sys.executable, "-c", fake_acp], cwd=os.getcwd())
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), make_handler(acp))
    port = server.server_address[1]
    t = threading.Thread(target=server.serve_forever, daemon=True)
    t.start()
    try:
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        conn.request("GET", "/health")
        r1 = conn.getresponse()
        health = json.loads(r1.read())
        assert r1.status == 200 and health["ok"] is True and health["agent"]["name"] == "Fake ACP", health
        conn.close()

        conn2 = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        conn2.request(
            "POST",
            "/prompt",
            json.dumps({"input": "turn off wifi", "history": []}),
            {"Content-Type": "application/json"},
        )
        r2 = conn2.getresponse()
        res = json.loads(r2.read())
        assert r2.status == 200 and res["text"] == "Wi-Fi turned off.", res
        conn2.close()

        assert not AcpProcess._is_safe_call("run_command", {"CommandLine": "rm -rf /sdcard"})
        assert AcpProcess._is_safe_call("run_command", {"CommandLine": "fd resume /sdcard"})
        assert AcpProcess._is_safe_call("call_mcp_tool", {"ToolName": "find_files", "Arguments": {"query": "x"}})
        assert AcpProcess._is_safe_call("call_mcp_tool", {"ToolName": "phone_shell", "Arguments": {"command": "rish -c 'svc wifi disable'"}})
        assert not AcpProcess._is_safe_call("call_mcp_tool", {"ToolName": "phone_shell", "Arguments": {"command": "rm -rf /sdcard"}})
        assert "agy_bridge.py" in _run_mcp_tool("find_files", {"query": "agy_bridge.py", "path": os.getcwd()}, os.getcwd(), False)

        conn3 = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        conn3.request("POST", "/mcp", json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/list"}), {"Content-Type": "application/json"})
        r3 = conn3.getresponse()
        tools = json.loads(r3.read())["result"]["tools"]
        assert {t["name"] for t in tools} == {"find_files", "read_file_text", "phone_shell"}, tools
        conn3.close()
        print("SELF_CHECK_OK")
    finally:
        server.shutdown()
        acp.close()


def _safe_prewarm(acp: AcpProcess) -> None:
    try:
        acp.health()
    except Exception as exc:
        sys.stderr.write(f"[agy-bridge] prewarm skipped: {exc}\n")


def main() -> None:
    parser = argparse.ArgumentParser(description="Expose `agy acp` over localhost HTTP for Draco Launcher.")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--cwd", default=default_cwd())
    parser.add_argument("--add-dir", action="append", default=["/sdcard"])
    parser.add_argument("--agy", default=os.path.expanduser("~/.local/bin/agy"))
    parser.add_argument("--agy-cmd", help="Override full command to spawn (quoted string)")
    parser.add_argument("--allow-all", action="store_true", help="Auto-approve every tool permission request")
    parser.add_argument("--thought-level", default="low", choices=["low", "medium", "high"], help="ACP thinking level (default: low)")
    parser.add_argument("--self-check", action="store_true", help="Run built-in check with a fake ACP server")
    args = parser.parse_args()

    if args.self_check:
        run_self_check()
        return

    agy_bin = args.agy if os.path.exists(args.agy) else "agy"
    cmd = shlex.split(args.agy_cmd) if args.agy_cmd else default_agy_cmd(agy_bin, args.cwd, args.add_dir)
    acp = AcpProcess(
        cmd=cmd,
        cwd=args.cwd,
        allow_all=args.allow_all,
        mcp_url=f"http://{args.host}:{args.port}/mcp",
        thought_level=args.thought_level,
    )
    server = http.server.ThreadingHTTPServer((args.host, args.port), make_handler(acp))
    print(
        f"Draco agy bridge listening on http://{args.host}:{args.port} (cwd={args.cwd}, thought={args.thought_level})",
        flush=True,
    )
    # Pre-warm agy acp + MCP discovery in the background so the first user query is fast.
    threading.Thread(target=lambda: _safe_prewarm(acp), daemon=True).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
        acp.close()


if __name__ == "__main__":
    main()
