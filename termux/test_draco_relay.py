#!/usr/bin/env python3
"""Tests for termux/draco_relay.py."""

from __future__ import annotations

import http.client
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import unittest


TERMUX_DIR = os.path.dirname(os.path.abspath(__file__))
RELAY_PATH = os.path.join(TERMUX_DIR, "draco_relay.py")
FAKE_AGENT_PATH = os.path.join(TERMUX_DIR, "fake_acp_agent.py")
SETUP_SH_PATH = os.path.join(TERMUX_DIR, "setup_termux.sh")
TEST_TOKEN = "0123456789abcdef0123456789abcdef"


def _free_port_pair() -> int:
    """Find a TCP port P where both P and P+1 are bindable on 127.0.0.1."""
    for _ in range(50):
        s1 = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            s1.bind(("127.0.0.1", 0))
            p = s1.getsockname()[1]
        finally:
            s1.close()
        s2 = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            s2.bind(("127.0.0.1", p + 1))
            return p
        except OSError:
            continue
        finally:
            s2.close()
    raise RuntimeError("Could not find a free port pair")


def _non_loopback_ip() -> str | None:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.0.2.1", 80))
        ip = s.getsockname()[0]
        s.close()
        if ip and not ip.startswith("127."):
            return ip
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127."):
                return ip
    except OSError:
        pass
    return None


class LineSocket:
    """Buffered line reader/writer over a TCP socket."""

    def __init__(self, host: str, port: int, timeout: float = 5.0) -> None:
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.sock.settimeout(timeout)
        self._buf = bytearray()

    def send_json(self, obj: dict) -> None:
        self.sock.sendall((json.dumps(obj) + "\n").encode("utf-8"))

    def recv_line(self) -> str | None:
        while True:
            nl = self._buf.find(b"\n")
            if nl >= 0:
                line = bytes(self._buf[:nl]).decode("utf-8")
                del self._buf[: nl + 1]
                return line
            chunk = self.sock.recv(65536)
            if not chunk:
                if self._buf:
                    rem = bytes(self._buf).decode("utf-8")
                    self._buf.clear()
                    return rem
                return None
            self._buf.extend(chunk)

    def recv_json(self) -> dict | None:
        line = self.recv_line()
        if line is None:
            return None
        return json.loads(line)

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


class DracoRelayTest(unittest.TestCase):
    WAKE_IDLE_SECS = 0.4

    def setUp(self) -> None:
        self.port = _free_port_pair()
        self.tmpdir = tempfile.TemporaryDirectory()
        self.home = os.path.join(self.tmpdir.name, "home")
        os.makedirs(self.home)
        self.log_path = os.path.join(self.tmpdir.name, "relay.log")
        self.wake_log = os.path.join(self.tmpdir.name, "wake.log")
        bin_dir = os.path.join(self.tmpdir.name, "bin")
        os.makedirs(bin_dir)
        # Fake termux-wake-lock/unlock: record each call so tests can count them.
        for tool, word in (("termux-wake-lock", "lock"), ("termux-wake-unlock", "unlock")):
            path = os.path.join(bin_dir, tool)
            with open(path, "w", encoding="utf-8") as f:
                f.write(f'#!/bin/sh\necho {word} >> "$DRACO_WAKE_LOG"\n')
            os.chmod(path, 0o755)
        self.env = dict(
            os.environ,
            HOME=self.home,
            PATH=bin_dir + os.pathsep + os.environ.get("PATH", ""),
            DRACO_WAKE_LOG=self.wake_log,
        )
        self._start_relay()

    def _start_relay(self, extra_args: list[str] | None = None) -> None:
        cmd = [
            sys.executable,
            RELAY_PATH,
            "--token",
            TEST_TOKEN,
            "--port",
            str(self.port),
            "--cwd",
            self.tmpdir.name,
            "--agent-cmd",
            f"agy={sys.executable} {FAKE_AGENT_PATH}",
            "--log-file",
            self.log_path,
            "--wake-idle-secs",
            str(self.WAKE_IDLE_SECS),
        ] + (extra_args or [])
        self.proc = subprocess.Popen(
            cmd,
            cwd=TERMUX_DIR,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=self.env,
        )
        self._wait_ready()

    def _stop_relay(self) -> None:
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout=2)
        if self.proc.stdout:
            self.proc.stdout.close()
        if self.proc.stderr:
            self.proc.stderr.close()

    def _wake_calls(self) -> list[str]:
        try:
            with open(self.wake_log, "r", encoding="utf-8") as f:
                return f.read().split()
        except FileNotFoundError:
            return []

    def _wait_wake_calls(self, expected: list[str], timeout: float = 3.0) -> None:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if self._wake_calls() == expected:
                return
            time.sleep(0.02)
        self.assertEqual(self._wake_calls(), expected)

    def tearDown(self) -> None:
        self._stop_relay()
        self.tmpdir.cleanup()

    def _wait_ready(self) -> None:
        deadline = time.monotonic() + 5.0
        while time.monotonic() < deadline:
            if self.proc.poll() is not None:
                err = self.proc.stderr.read() if self.proc.stderr else ""
                raise RuntimeError(f"Relay exited early ({self.proc.returncode}): {err}")
            try:
                s = socket.create_connection(("127.0.0.1", self.port), timeout=0.5)
                s.close()
                # Also wait for MCP server on port+1
                s2 = socket.create_connection(("127.0.0.1", self.port + 1), timeout=0.5)
                s2.close()
                return
            except OSError:
                time.sleep(0.05)
        raise TimeoutError("Timed out waiting for relay to listen")

    def _connect_and_handshake(self, token: str = TEST_TOKEN, agent: str = "agy") -> tuple[LineSocket, dict]:
        client = LineSocket("127.0.0.1", self.port)
        client.send_json({"token": token, "agent": agent})
        reply = client.recv_json()
        self.assertIsNotNone(reply)
        assert reply is not None
        return client, reply

    def test_shutdown_with_good_token_frees_both_ports(self) -> None:
        # Start the agent so shutdown must also stop it.
        agent, reply = self._connect_and_handshake()
        self.assertTrue(reply["ok"])
        client = LineSocket("127.0.0.1", self.port)
        try:
            client.send_json({"token": TEST_TOKEN, "agent": "agy", "control": "shutdown"})
            self.assertEqual(client.recv_json(), {"ok": True, "shutdown": True})
        finally:
            client.close()
            agent.close()
        self.proc.wait(timeout=5)
        for port in (self.port, self.port + 1):
            s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            try:
                s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                s.bind(("127.0.0.1", port))  # a new relay can bind now
            finally:
                s.close()

    def test_shutdown_with_bad_token_refused_and_relay_keeps_running(self) -> None:
        client = LineSocket("127.0.0.1", self.port)
        try:
            client.send_json({"token": "wrong-token", "agent": "agy", "control": "shutdown"})
            self.assertEqual(client.recv_json(), {"ok": False, "error": "bad token"})
        finally:
            client.close()
        time.sleep(0.3)
        self.assertIsNone(self.proc.poll())
        c2, reply = self._connect_and_handshake()
        c2.close()
        self.assertTrue(reply["ok"])

    def test_bad_token_refused(self) -> None:
        client, reply = self._connect_and_handshake(token="wrong-token")
        try:
            self.assertEqual(reply, {"ok": False, "error": "bad token"})
            self.assertIsNone(client.recv_line())
        finally:
            client.close()

    def test_unknown_agent_refused(self) -> None:
        client, reply = self._connect_and_handshake(agent="nonexistent")
        try:
            self.assertEqual(reply, {"ok": False, "error": "unknown agent"})
            self.assertIsNone(client.recv_line())
        finally:
            client.close()

    def test_good_token_pipes_ndjson(self) -> None:
        client, reply = self._connect_and_handshake()
        try:
            self.assertTrue(reply["ok"])
            self.assertEqual(reply["agent"], "agy")
            self.assertFalse(reply["warm"])
            client.send_json({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1}})
            res = client.recv_json()
            assert res is not None
            self.assertEqual(res["id"], 1)
            self.assertEqual(res["result"]["agentInfo"]["name"], "Fake ACP")
        finally:
            client.close()

    def test_second_client_replaces_first(self) -> None:
        c1, r1 = self._connect_and_handshake()
        c2 = None
        try:
            self.assertTrue(r1["ok"])
            c2, r2 = self._connect_and_handshake()
            self.assertTrue(r2["ok"])
            self.assertTrue(r2["warm"])
            self.assertIsNone(c1.recv_line())
        finally:
            c1.close()
            if c2:
                c2.close()

    def test_initialize_cached_for_reconnect(self) -> None:
        c1, _ = self._connect_and_handshake()
        try:
            c1.send_json({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1}})
            res1 = c1.recv_json()
            assert res1 is not None
        finally:
            c1.close()

        c2, r2 = self._connect_and_handshake()
        try:
            self.assertTrue(r2["warm"])
            c2.send_json({"jsonrpc": "2.0", "id": 42, "method": "initialize", "params": {"protocolVersion": 1}})
            res2 = c2.recv_json()
            assert res2 is not None
            self.assertEqual(res2["id"], 42)
            self.assertEqual(res2["result"], res1["result"])

            c2.send_json({"jsonrpc": "2.0", "id": 43, "method": "stats", "params": {}})
            stats = c2.recv_json()
            assert stats is not None
            self.assertEqual(stats["result"]["initCount"], 1)
        finally:
            c2.close()

    def test_agent_restart_after_exit(self) -> None:
        c1, r1 = self._connect_and_handshake()
        try:
            self.assertFalse(r1["warm"])
            c1.send_json({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1}})
            res1 = c1.recv_json()
            assert res1 is not None
            pid1 = res1["result"]["pid"]

            c1.send_json({"jsonrpc": "2.0", "id": 2, "method": "die", "params": {}})
            self.assertIsNone(c1.recv_line())
        finally:
            c1.close()

        c2, r2 = self._connect_and_handshake()
        try:
            self.assertTrue(r2["ok"])
            self.assertFalse(r2["warm"])
            c2.send_json({"jsonrpc": "2.0", "id": 3, "method": "initialize", "params": {"protocolVersion": 1}})
            res2 = c2.recv_json()
            assert res2 is not None
            self.assertEqual(res2["id"], 3)
            self.assertNotEqual(res2["result"]["pid"], pid1)
            self.assertEqual(res2["result"]["initCount"], 1)
        finally:
            c2.close()

    def test_binds_loopback_only(self) -> None:
        ip = _non_loopback_ip()
        if not ip:
            self.skipTest("No non-loopback IPv4 address available")
        for p in (self.port, self.port + 1):
            with self.assertRaises(OSError):
                s = socket.create_connection((ip, p), timeout=1.0)
                s.close()

    def test_mcp_requires_bearer(self) -> None:
        body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/list"})

        conn = http.client.HTTPConnection("127.0.0.1", self.port + 1, timeout=5)
        try:
            conn.request("POST", "/mcp", body, {"Content-Type": "application/json"})
            r1 = conn.getresponse()
            r1.read()
            self.assertEqual(r1.status, 401)
        finally:
            conn.close()

        conn2 = http.client.HTTPConnection("127.0.0.1", self.port + 1, timeout=5)
        try:
            conn2.request(
                "POST",
                "/mcp",
                body,
                {
                    "Content-Type": "application/json",
                    "Authorization": f"Bearer {TEST_TOKEN}",
                },
            )
            r2 = conn2.getresponse()
            data = json.loads(r2.read())
            self.assertEqual(r2.status, 200)
            tools = data["result"]["tools"]
            self.assertEqual({t["name"] for t in tools}, {"find_files", "read_file_text", "phone_shell"})
        finally:
            conn2.close()

        sample_file = os.path.join(self.tmpdir.name, "hello.txt")
        with open(sample_file, "w", encoding="utf-8") as f:
            f.write("draco relay test\n")

        call_body = json.dumps(
            {
                "jsonrpc": "2.0",
                "id": 2,
                "method": "tools/call",
                "params": {"name": "read_file_text", "arguments": {"path": "hello.txt"}},
            }
        )
        conn3 = http.client.HTTPConnection("127.0.0.1", self.port + 1, timeout=5)
        try:
            conn3.request(
                "POST",
                "/mcp",
                call_body,
                {
                    "Content-Type": "application/json",
                    "Authorization": f"Bearer {TEST_TOKEN}",
                },
            )
            r3 = conn3.getresponse()
            data3 = json.loads(r3.read())
            self.assertEqual(r3.status, 200)
            self.assertEqual(data3["result"]["content"][0]["text"], "draco relay test")
        finally:
            conn3.close()

    def _raw_mcp_post(self, headers_lines: list[bytes], body: bytes = b"") -> tuple[int, bytes]:
        s = socket.create_connection(("127.0.0.1", self.port + 1), timeout=5.0)
        try:
            req = b"POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n"
            for h in headers_lines:
                req += h + b"\r\n"
            req += b"\r\n" + body
            s.sendall(req)
            chunks: list[bytes] = []
            while True:
                data = s.recv(65536)
                if not data:
                    break
                chunks.append(data)
            raw = b"".join(chunks)
            head, _, resp_body = raw.partition(b"\r\n\r\n")
            status_line = head.split(b"\r\n", 1)[0]
            return int(status_line.split()[1]), resp_body
        finally:
            s.close()

    def test_oversized_handshake_closed(self) -> None:
        s = socket.create_connection(("127.0.0.1", self.port), timeout=2.0)
        try:
            s.settimeout(2.0)
            try:
                s.sendall(b"a" * 5000 + b"\n")
            except OSError:
                pass
            data = s.recv(4096)
            self.assertEqual(data, b"")
        finally:
            s.close()

    def test_giant_ndjson_line_drops_client_and_keeps_relay_alive(self) -> None:
        c1, r1 = self._connect_and_handshake()
        try:
            self.assertTrue(r1["ok"])
            giant = (b'{"jsonrpc":"2.0","id":1,"method":"ping","data":"' + (b"x" * (8 * 1024 * 1024 + 1024)) + b'"}\n')
            try:
                c1.sock.sendall(giant)
            except OSError:
                pass
            err_line = c1.recv_json()
            self.assertIsNotNone(err_line)
            assert err_line is not None
            self.assertIn("error", err_line)
            self.assertIsNone(c1.recv_line())
        finally:
            c1.close()

        c2, r2 = self._connect_and_handshake()
        try:
            self.assertTrue(r2["ok"])
            c2.send_json({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1}})
            res = c2.recv_json()
            assert res is not None
            self.assertEqual(res["id"], 1)
            self.assertEqual(res["result"]["agentInfo"]["name"], "Fake ACP")
        finally:
            c2.close()

    def test_mcp_non_ascii_bearer_returns_401(self) -> None:
        status, _ = self._raw_mcp_post(
            [
                b"Authorization: Bearer caf\xc3\xa9",
                b"Content-Type: application/json",
                b"Content-Length: 2",
            ],
            b"{}",
        )
        self.assertEqual(status, 401)

    def test_mcp_content_length_validation(self) -> None:
        auth = f"Authorization: Bearer {TEST_TOKEN}".encode("ascii")
        for bad_len in (b"-1", b"abc"):
            status, _ = self._raw_mcp_post(
                [auth, b"Content-Type: application/json", b"Content-Length: " + bad_len],
            )
            self.assertEqual(status, 400, f"Expected 400 for Content-Length {bad_len!r}")

        status_huge, _ = self._raw_mcp_post(
            [auth, b"Content-Type: application/json", b"Content-Length: 2000000"],
        )
        self.assertEqual(status_huge, 413)

    def test_mcp_non_object_json_returns_jsonrpc_error(self) -> None:
        auth = f"Authorization: Bearer {TEST_TOKEN}".encode("ascii")
        for payload in (b"[1, 2, 3]", b"123", b"null"):
            status, body = self._raw_mcp_post(
                [
                    auth,
                    b"Content-Type: application/json",
                    f"Content-Length: {len(payload)}".encode("ascii"),
                ],
                payload,
            )
            self.assertNotEqual(status, 500)
            data = json.loads(body)
            self.assertEqual(data.get("jsonrpc"), "2.0")
            self.assertIn("error", data)

    def test_mcp_socket_timeout_configured(self) -> None:
        import draco_relay

        handler_cls = draco_relay.make_mcp_handler(TEST_TOKEN, self.tmpdir.name)
        self.assertEqual(handler_cls.timeout, 10)

    def test_replace_clients_while_streaming_stress(self) -> None:
        c0, _ = self._connect_and_handshake()
        c0.send_json({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1}})
        self.assertIsNotNone(c0.recv_json())
        c0.send_json({"jsonrpc": "2.0", "id": 2, "method": "stream", "params": {"count": 200, "delay": 0.002}})

        prev = c0
        for _ in range(30):
            nxt, reply = self._connect_and_handshake()
            self.assertTrue(reply["ok"])
            prev.close()
            prev = nxt
            time.sleep(0.005)

        # Wait for stream end or stats response on final client; must not raise or hang
        prev.send_json({"jsonrpc": "2.0", "id": 999, "method": "stats", "params": {}})
        got_stats = False
        try:
            for _ in range(300):
                msg = prev.recv_json()
                if msg is None:
                    break
                if msg.get("id") == 999:
                    got_stats = True
                    self.assertEqual(msg["result"]["initCount"], 1)
                    break
        finally:
            prev.close()

        self.assertTrue(got_stats)
        self.assertIsNone(self.proc.poll())

    def test_replace_client_mid_initialize_waits_for_result(self) -> None:
        c1, _ = self._connect_and_handshake()
        c2 = None
        try:
            c1.send_json(
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1, "delay": 0.25}}
            )
            time.sleep(0.05)
            c2, r2 = self._connect_and_handshake()
            self.assertTrue(r2["ok"])
            self.assertIsNone(c1.recv_line())

            c2.send_json({"jsonrpc": "2.0", "id": 77, "method": "initialize", "params": {"protocolVersion": 1}})
            res2 = c2.recv_json()
            assert res2 is not None
            self.assertEqual(res2["id"], 77)
            self.assertEqual(res2["result"]["initCount"], 1)

            c2.send_json({"jsonrpc": "2.0", "id": 78, "method": "stats", "params": {}})
            stats = c2.recv_json()
            assert stats is not None
            self.assertEqual(stats["result"]["initCount"], 1)
        finally:
            c1.close()
            if c2:
                c2.close()

    def test_initialize_error_not_cached_and_clears_pending(self) -> None:
        c1, _ = self._connect_and_handshake()
        try:
            c1.send_json(
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1, "fail": True}}
            )
            res1 = c1.recv_json()
            assert res1 is not None
            self.assertEqual(res1["id"], 1)
            self.assertIn("error", res1)
            self.assertNotIn("result", res1)

            # Pending state must be cleared on error so reusing id=1 for stats is not cached
            c1.send_json({"jsonrpc": "2.0", "id": 1, "method": "stats", "params": {}})
            stats_res = c1.recv_json()
            assert stats_res is not None
            self.assertEqual(stats_res["id"], 1)
            self.assertIn("initCount", stats_res["result"])

            c1.send_json({"jsonrpc": "2.0", "id": 2, "method": "initialize", "params": {"protocolVersion": 1}})
            res2 = c1.recv_json()
            assert res2 is not None
            self.assertEqual(res2["id"], 2)
            self.assertEqual(res2["result"]["agentInfo"]["name"], "Fake ACP")
            self.assertEqual(res2["result"]["initCount"], 1)
        finally:
            c1.close()

    def test_other_rpc_reusing_id_not_cached_as_initialize(self) -> None:
        c1, _ = self._connect_and_handshake()
        try:
            c1.send_json(
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1, "delay": 0.25}}
            )
            time.sleep(0.05)
            c2, _ = self._connect_and_handshake()
        finally:
            c1.close()

        try:
            # Reuse id=1 for a different RPC while initialize(id=1) is in flight
            c2.send_json({"jsonrpc": "2.0", "id": 1, "method": "stats", "params": {}})
            stats_reply = c2.recv_json()
            assert stats_reply is not None
            self.assertEqual(stats_reply["id"], 1)
            self.assertIn("initCount", stats_reply["result"])
            self.assertNotIn("agentInfo", stats_reply["result"])

            # Wait for in-flight initialize to complete, then request cached initialize
            time.sleep(0.3)
            c2.send_json({"jsonrpc": "2.0", "id": 99, "method": "initialize", "params": {"protocolVersion": 1}})
            init_reply = c2.recv_json()
            assert init_reply is not None
            self.assertEqual(init_reply["id"], 99)
            self.assertEqual(init_reply["result"]["agentInfo"]["name"], "Fake ACP")
            self.assertEqual(init_reply["result"]["initCount"], 1)
        finally:
            c2.close()

    def _ping(self, agent: str = "agy", token: str = TEST_TOKEN) -> dict:
        c = LineSocket("127.0.0.1", self.port)
        try:
            c.send_json({"token": token, "control": "ping", "agent": agent})
            reply = c.recv_json()
            assert reply is not None
            # The relay closes a ping connection after replying.
            self.assertIsNone(c.recv_line())
            return reply
        finally:
            c.close()

    def _rpc(self, client: LineSocket, req_id: int, method: str, params: dict | None = None) -> dict:
        client.send_json({"jsonrpc": "2.0", "id": req_id, "method": method, "params": params or {}})
        while True:
            msg = client.recv_json()
            assert msg is not None, f"connection closed waiting for {method}"
            if msg.get("id") == req_id and "method" not in msg:
                return msg

    def test_ping_does_not_evict_attached_client(self) -> None:
        c1, r1 = self._connect_and_handshake()
        try:
            self.assertTrue(r1["ok"])
            self._rpc(c1, 1, "initialize", {"protocolVersion": 1})
            reply = self._ping()
            self.assertEqual(reply["ok"], True)
            self.assertEqual(reply["warm"], True)
            self.assertIn("signedIn", reply)
            # The attached client still works after the ping.
            stats = self._rpc(c1, 2, "stats")
            self.assertEqual(stats["result"]["initCount"], 1)
        finally:
            c1.close()

    def test_ping_reports_cold_without_starting_agent(self) -> None:
        reply = self._ping()
        self.assertEqual(reply, {"ok": True, "warm": False, "signedIn": None})
        # Still cold: a ping never starts the agent.
        self.assertFalse(self._ping()["warm"])

    def test_ping_with_start_prestarts_agent_without_attaching(self) -> None:
        c = LineSocket("127.0.0.1", self.port)
        try:
            c.send_json({"token": TEST_TOKEN, "control": "ping", "agent": "agy", "start": True})
            self.assertEqual(c.recv_json(), {"ok": True, "warm": False, "signedIn": None})
        finally:
            c.close()
        self.assertTrue(self._ping()["warm"])
        # The pre-started agent is the one the next client gets (warm attach, same process).
        c1, r1 = self._connect_and_handshake()
        try:
            self.assertTrue(r1["warm"])
            pid = self._rpc(c1, 1, "stats")["result"]["pid"]
            c2 = LineSocket("127.0.0.1", self.port)
            try:
                c2.send_json({"token": TEST_TOKEN, "control": "ping", "agent": "agy", "start": True})
                self.assertTrue(c2.recv_json()["warm"])
            finally:
                c2.close()
            # Still attached, same agent.
            self.assertEqual(self._rpc(c1, 2, "stats")["result"]["pid"], pid)
        finally:
            c1.close()

    def test_ping_bad_token_and_unknown_agent_refused(self) -> None:
        self.assertEqual(self._ping(token="nope"), {"ok": False, "error": "bad token"})
        self.assertEqual(self._ping(agent="nope"), {"ok": False, "error": "unknown agent"})

    def test_signed_in_from_agy_credential_file(self) -> None:
        cli_dir = os.path.join(self.home, ".gemini", "antigravity-cli")
        os.makedirs(cli_dir)
        self.assertEqual(self._ping()["signedIn"], False)
        with open(os.path.join(cli_dir, "antigravity-oauth-token-unified"), "w", encoding="utf-8") as f:
            f.write("secret")
        self.assertEqual(self._ping()["signedIn"], True)
        c, reply = self._connect_and_handshake()
        c.close()
        self.assertEqual(reply["signedIn"], True)

    def test_no_wake_lock_while_idle(self) -> None:
        c, _ = self._connect_and_handshake()
        try:
            self._rpc(c, 1, "initialize", {"protocolVersion": 1})
            self._rpc(c, 2, "stats")
            time.sleep(self.WAKE_IDLE_SECS + 0.3)
            self.assertEqual(self._wake_calls(), [])
        finally:
            c.close()

    def test_wake_lock_held_during_prompt_and_released_when_idle(self) -> None:
        c, _ = self._connect_and_handshake()
        try:
            c.send_json({"jsonrpc": "2.0", "id": 5, "method": "session/prompt", "params": {"delay": 0.6}})
            self._wait_wake_calls(["lock"], timeout=0.5)
            while True:
                msg = c.recv_json()
                assert msg is not None
                if msg.get("id") == 5:
                    break
            # Debounced: still held right after the reply...
            self.assertEqual(self._wake_calls(), ["lock"])
            # ...then released once idle.
            self._wait_wake_calls(["lock", "unlock"])
            # A second prompt soon after locks again (once).
            self._rpc(c, 6, "session/prompt", {"delay": 0.2})
            self._wait_wake_calls(["lock", "unlock", "lock", "unlock"])
        finally:
            c.close()

    def test_back_to_back_prompts_keep_one_lock(self) -> None:
        c, _ = self._connect_and_handshake()
        try:
            self._rpc(c, 1, "session/prompt", {"delay": 0.2})
            self._rpc(c, 2, "session/prompt", {"delay": 0.2})
            self._wait_wake_calls(["lock", "unlock"])
        finally:
            c.close()

    def test_wake_lock_held_while_permission_outstanding(self) -> None:
        c, _ = self._connect_and_handshake()
        try:
            perm_id = self._rpc(c, 1, "ask_permission", {"delay": 0.2})["result"]["permId"]
            req = c.recv_json()
            assert req is not None
            self.assertEqual(req["method"], "session/request_permission")
            self._wait_wake_calls(["lock"], timeout=0.5)
            time.sleep(self.WAKE_IDLE_SECS + 0.3)
            self.assertEqual(self._wake_calls(), ["lock"])
            c.send_json({"jsonrpc": "2.0", "id": perm_id, "result": {"outcome": {"outcome": "cancelled"}}})
            self._wait_wake_calls(["lock", "unlock"])
        finally:
            c.close()

    def test_unlock_at_exit_only_when_held(self) -> None:
        self._stop_relay()
        self.assertEqual(self._wake_calls(), [])
        self._start_relay()
        c, _ = self._connect_and_handshake()
        c.send_json({"jsonrpc": "2.0", "id": 1, "method": "session/prompt", "params": {"delay": 1.0}})
        self._wait_wake_calls(["lock"], timeout=0.5)
        shut = LineSocket("127.0.0.1", self.port)
        try:
            shut.send_json({"token": TEST_TOKEN, "agent": "agy", "control": "shutdown"})
            self.assertEqual(shut.recv_json(), {"ok": True, "shutdown": True})
        finally:
            shut.close()
            c.close()
        self.proc.wait(timeout=5)
        self.assertEqual(self._wake_calls(), ["lock", "unlock"])

    def test_permission_request_without_client_is_cancelled(self) -> None:
        c, _ = self._connect_and_handshake()
        try:
            perm_id = self._rpc(c, 1, "ask_permission", {"delay": 0.4})["result"]["permId"]
        finally:
            c.close()
        time.sleep(0.8)
        c2, _ = self._connect_and_handshake()
        try:
            stats = self._rpc(c2, 2, "stats")
            self.assertIn(
                {"jsonrpc": "2.0", "id": perm_id, "result": {"outcome": {"outcome": "cancelled"}}},
                stats["result"]["responses"],
            )
        finally:
            c2.close()
        # Nothing left outstanding, so the wake lock is not held.
        time.sleep(self.WAKE_IDLE_SECS + 0.3)
        calls = self._wake_calls()
        self.assertTrue(calls == [] or calls[-1] == "unlock", calls)

    def test_replacing_client_cancels_its_outstanding_permission(self) -> None:
        c1, _ = self._connect_and_handshake()
        try:
            perm_id = self._rpc(c1, 1, "ask_permission", {"delay": 0.1})["result"]["permId"]
            req = c1.recv_json()
            assert req is not None
            self.assertEqual(req["id"], perm_id)
            c2, _ = self._connect_and_handshake()
        finally:
            c1.close()
        try:
            stats = self._rpc(c2, 2, "stats")
            self.assertIn(
                {"jsonrpc": "2.0", "id": perm_id, "result": {"outcome": {"outcome": "cancelled"}}},
                stats["result"]["responses"],
            )
        finally:
            c2.close()

    def test_unauthenticated_handshakes_capped(self) -> None:
        idle = []
        try:
            for _ in range(16):
                s = socket.create_connection(("127.0.0.1", self.port), timeout=2)
                idle.append(s)
            time.sleep(0.2)
            extra = LineSocket("127.0.0.1", self.port, timeout=2)
            try:
                try:
                    extra.send_json({"token": TEST_TOKEN, "control": "ping", "agent": "agy"})
                    line = extra.recv_line()
                except ConnectionResetError:
                    line = None
                self.assertIsNone(line)
            finally:
                extra.close()
        finally:
            for s in idle:
                s.close()
        time.sleep(0.2)
        self.assertTrue(self._ping()["ok"])

    def test_output_goes_to_capped_log_file(self) -> None:
        self._stop_relay()
        self._start_relay(["--log-max-bytes", "20000"])
        c, _ = self._connect_and_handshake()
        try:
            self._rpc(c, 1, "spam_stderr", {"bytes": 50000})
            time.sleep(0.5)
        finally:
            c.close()
        self.assertTrue(os.path.exists(self.log_path))
        self.assertTrue(os.path.exists(self.log_path + ".1"))
        self.assertLessEqual(os.path.getsize(self.log_path), 20000 + 200)
        self.assertLessEqual(os.path.getsize(self.log_path + ".1"), 20000 + 200)
        self.proc.terminate()
        self.proc.wait(timeout=3)
        assert self.proc.stdout is not None and self.proc.stderr is not None
        self.assertEqual(self.proc.stdout.read(), "")
        self.assertEqual(self.proc.stderr.read(), "")

    def test_setup_termux_allow_external_apps_idempotent_and_newline_safe(self) -> None:
        with open(SETUP_SH_PATH, "r", encoding="utf-8") as f:
            lines = f.read().splitlines()
        start = next(i for i, l in enumerate(lines) if l.startswith('TERMUX_PROPS='))
        end = next(i for i in range(start, len(lines)) if lines[i] == "fi")
        snippet = "set -euo pipefail\nmkdir -p \"$HOME/.termux\"\n" + "\n".join(lines[start : end + 1]) + "\n"

        cases = [
            ("allow-external-apps = true   \n", "allow-external-apps = true   \n"),
            ("foo=bar", "foo=bar\nallow-external-apps=true\n"),
            ("foo=bar\nallow-external-apps=false", "foo=bar\nallow-external-apps=true\n"),
            ("", "allow-external-apps=true\n"),
        ]
        for initial, expected in cases:
            with tempfile.TemporaryDirectory() as home:
                props = os.path.join(home, ".termux", "termux.properties")
                os.makedirs(os.path.dirname(props), exist_ok=True)
                with open(props, "wb") as f:
                    f.write(initial.encode("utf-8"))
                env = dict(os.environ, HOME=home)
                subprocess.run(["bash", "-c", snippet], env=env, check=True)
                with open(props, "rb") as f:
                    first = f.read().decode("utf-8")
                self.assertEqual(first, expected, f"initial={initial!r}")
                # Second run must be idempotent
                subprocess.run(["bash", "-c", snippet], env=env, check=True)
                with open(props, "rb") as f:
                    second = f.read().decode("utf-8")
                self.assertEqual(second, expected, f"second run for initial={initial!r}")


class DefaultCwdTest(unittest.TestCase):
    """default_cwd never falls back to Termux home (secrets live there)."""

    def _cwd_with(self, existing: set[str]) -> str:
        from unittest import mock

        if TERMUX_DIR not in sys.path:
            sys.path.insert(0, TERMUX_DIR)
        import draco_relay

        home = "/data/data/com.termux/files/home"
        with mock.patch.object(draco_relay.os.path, "expanduser", lambda p: p.replace("~", home, 1)), \
                mock.patch.object(draco_relay.os.path, "isdir", lambda p: p in existing):
            return draco_relay.default_cwd()

    def test_prefers_storage_link_then_sdcard_then_emulated(self) -> None:
        home = "/data/data/com.termux/files/home"
        shared = home + "/storage/shared"
        self.assertEqual(self._cwd_with({shared, "/sdcard", "/storage/emulated/0", home}), shared)
        self.assertEqual(self._cwd_with({"/sdcard", "/storage/emulated/0", home}), "/sdcard")
        self.assertEqual(self._cwd_with({"/storage/emulated/0", home}), "/storage/emulated/0")

    def test_without_shared_storage_exits_instead_of_using_home(self) -> None:
        with self.assertRaises(SystemExit) as cm:
            self._cwd_with({"/data/data/com.termux/files/home"})
        self.assertIn("termux-setup-storage", str(cm.exception.code))

    def test_explicit_cwd_skips_default(self) -> None:
        if TERMUX_DIR not in sys.path:
            sys.path.insert(0, TERMUX_DIR)
        import draco_relay
        from unittest import mock

        with mock.patch.object(draco_relay, "default_cwd", side_effect=AssertionError("default_cwd called")):
            self.assertEqual(draco_relay.resolve_cwd("/tmp/x"), "/tmp/x")
        with mock.patch.object(draco_relay, "default_cwd", return_value="/sdcard"):
            self.assertEqual(draco_relay.resolve_cwd(None), "/sdcard")


if __name__ == "__main__":
    unittest.main()
