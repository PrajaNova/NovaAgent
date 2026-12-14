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
    def setUp(self) -> None:
        self.port = _free_port_pair()
        self.tmpdir = tempfile.TemporaryDirectory()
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
        ]
        self.proc = subprocess.Popen(
            cmd,
            cwd=TERMUX_DIR,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        self._wait_ready()

    def tearDown(self) -> None:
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


if __name__ == "__main__":
    unittest.main()
