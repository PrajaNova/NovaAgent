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


if __name__ == "__main__":
    unittest.main()
