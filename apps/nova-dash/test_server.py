#!/usr/bin/env python3
"""Unit tests for Nova Dash server (uses temp db, random port, --no-adb)."""

import json
import pathlib
import sqlite3
import tempfile
import threading
import unittest
import urllib.request

import server

TRACES_SCHEMA = """
CREATE TABLE traces (
  id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
  turn_id INTEGER NOT NULL,
  source TEXT NOT NULL,
  model TEXT NOT NULL,
  input TEXT NOT NULL,
  output TEXT NOT NULL,
  status TEXT NOT NULL,
  error TEXT,
  tainted INTEGER NOT NULL,
  started_at_ms INTEGER NOT NULL,
  duration_ms INTEGER NOT NULL
);
CREATE TABLE spans (
  id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
  trace_id INTEGER NOT NULL REFERENCES traces(id) ON DELETE CASCADE,
  seq INTEGER NOT NULL,
  kind TEXT NOT NULL,
  name TEXT NOT NULL,
  offset_ms INTEGER NOT NULL,
  duration_ms INTEGER NOT NULL,
  input TEXT NOT NULL,
  output TEXT NOT NULL,
  is_error INTEGER NOT NULL
);
"""


class DashServerTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp_dir = pathlib.Path(self._tmp.name)
        self.db_path = self.tmp_dir / "dash.db"
        self.httpd, self.hub = server.create_server(
            host="127.0.0.1",
            port=0,
            db_path=self.db_path,
            enable_adb=False,
        )
        self.port = self.httpd.server_address[1]
        self.base = f"http://127.0.0.1:{self.port}"
        self._thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self._thread.start()

    def tearDown(self) -> None:
        self.httpd.shutdown()
        self.hub.stop()
        self.httpd.server_close()
        self.hub.store.close()
        self._tmp.cleanup()

    def _get_json(self, path: str) -> dict:
        with urllib.request.urlopen(f"{self.base}{path}", timeout=5) as resp:
            return json.loads(resp.read().decode("utf-8"))

    def _post_ndjson(self, lines: list[str]) -> dict:
        body = "\n".join(lines).encode("utf-8")
        req = urllib.request.Request(
            f"{self.base}/ingest",
            data=body,
            headers={"Content-Type": "application/x-ndjson"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=5) as resp:
            return json.loads(resp.read().decode("utf-8"))

    def test_ingest_turn_joins_tokens_and_skips_bad_line(self) -> None:
        key = "7-1700000000000"
        events = [
            json.dumps(
                {
                    "type": "turn_start",
                    "key": key,
                    "t": 0,
                    "turn_id": 7,
                    "source": "brain",
                    "model": "qwen3_1_7b",
                    "input": "set a timer",
                    "started_at_ms": 1700000000000,
                }
            ),
            "not valid json {{{",
            json.dumps(
                {
                    "type": "span_start",
                    "key": key,
                    "t": 10,
                    "seq": 0,
                    "kind": "llm",
                    "name": "llm#1",
                    "input": "route?",
                }
            ),
            json.dumps({"type": "tokens", "key": key, "t": 20, "seq": 0, "text": "route: "}),
            json.dumps({"type": "tokens", "key": key, "t": 30, "seq": 0, "text": "chat"}),
            json.dumps(
                {
                    "type": "span_end",
                    "key": key,
                    "t": 50,
                    "seq": 0,
                    "kind": "llm",
                    "name": "llm#1",
                    "offset_ms": 10,
                    "duration_ms": 40,
                    "input": "route?",
                    "output": "route: chat",
                    "is_error": False,
                }
            ),
            json.dumps(
                {
                    "type": "span_end",
                    "key": key,
                    "t": 60,
                    "seq": 1,
                    "kind": "tool",
                    "name": "set_timer",
                    "offset_ms": 55,
                    "duration_ms": 5,
                    "input": "ask=false\nseconds=60",
                    "output": "Timer set",
                    "is_error": False,
                }
            ),
            json.dumps({"type": "reply", "key": key, "t": 70, "text": "Done!"}),
            json.dumps(
                {
                    "type": "turn_end",
                    "key": key,
                    "t": 80,
                    "status": "ok",
                    "error": None,
                    "tainted": False,
                    "output": "Done!",
                    "duration_ms": 80,
                    "trace_id": 1,
                }
            ),
        ]
        res = self._post_ndjson(events)
        self.assertEqual(res["ingested"], 8)
        self.assertEqual(res["skipped"], 1)

        data = self._get_json(f"/api/turn/{key}")
        turn = data["turn"]
        spans = data["spans"]
        self.assertEqual(turn["status"], "ok")
        self.assertEqual(turn["output"], "Done!")
        self.assertEqual(turn["origin"], "live")
        self.assertEqual([s["seq"] for s in spans], [0, 1])
        self.assertEqual(spans[0]["tokens"], "route: chat")
        self.assertEqual(spans[1]["name"], "set_timer")

    def test_import_and_reimport_no_duplicates(self) -> None:
        fixture = self.tmp_dir / "traces.db"
        conn = sqlite3.connect(str(fixture))
        conn.executescript(TRACES_SCHEMA)
        cur = conn.execute(
            "INSERT INTO traces (turn_id, source, model, input, output, status, error, tainted, started_at_ms, duration_ms) "
            "VALUES (11, 'bubble', 'qwen3_1_7b', 'hi', 'hey', 'ok', NULL, 0, 1700000010000, 120)"
        )
        tid = cur.lastrowid
        conn.execute(
            "INSERT INTO spans (trace_id, seq, kind, name, offset_ms, duration_ms, input, output, is_error) "
            "VALUES (?, 0, 'llm', 'llm#1', 0, 30, 'in', 'out', 0)",
            (tid,),
        )
        conn.commit()
        conn.close()

        first = self.hub.store.import_traces_db(fixture)
        self.assertEqual(first, {"imported": 1, "inserted": 1, "spans": 1})
        second = self.hub.store.import_traces_db(fixture)
        self.assertEqual(second, {"imported": 1, "inserted": 0, "spans": 1})

        turns = self._get_json("/api/turns")["turns"]
        self.assertEqual(len(turns), 1)
        self.assertEqual(turns[0]["key"], "11-1700000010000")
        self.assertEqual(turns[0]["origin"], "import")

    def test_summary_numbers(self) -> None:
        base_ms = 1_700_000_000_000
        samples = [
            (1, base_ms - 1000, "ok", 100, 20, "set_timer", 10, False),
            (2, base_ms - 2000, "failed", 300, 40, "send_sms", 50, True),
            (3, base_ms - 3000, "cancelled", 200, 60, "set_timer", 30, False),
        ]
        for tid, ts, status, dur, r_dur, tool, t_dur, is_err in samples:
            key = f"{tid}-{ts}"
            self.hub.store.apply_event(
                {
                    "type": "turn_start",
                    "key": key,
                    "t": 0,
                    "turn_id": tid,
                    "source": "brain",
                    "model": "m",
                    "input": f"q{tid}",
                    "started_at_ms": ts,
                }
            )
            self.hub.store.apply_event(
                {
                    "type": "span_end",
                    "key": key,
                    "t": r_dur,
                    "seq": 0,
                    "kind": "llm",
                    "name": "llm#1",
                    "offset_ms": 0,
                    "duration_ms": r_dur,
                    "input": "",
                    "output": "",
                    "is_error": False,
                }
            )
            self.hub.store.apply_event(
                {
                    "type": "span_end",
                    "key": key,
                    "t": r_dur + t_dur,
                    "seq": 1,
                    "kind": "tool",
                    "name": tool,
                    "offset_ms": r_dur,
                    "duration_ms": t_dur,
                    "input": "",
                    "output": "",
                    "is_error": is_err,
                }
            )
            self.hub.store.apply_event(
                {
                    "type": "turn_end",
                    "key": key,
                    "t": dur,
                    "status": status,
                    "error": "err" if status == "failed" else None,
                    "tainted": False,
                    "output": "",
                    "duration_ms": dur,
                    "trace_id": tid,
                }
            )

        summary = self._get_json(f"/api/summary?now_ms={base_ms}")
        self.assertEqual(summary["turn_count"], 3)
        self.assertEqual(summary["ok"], 1)
        self.assertEqual(summary["failed"], 1)
        self.assertEqual(summary["cancelled"], 1)
        self.assertEqual(summary["median_turn_ms"], 200.0)
        self.assertEqual(summary["p90_turn_ms"], 300.0)
        self.assertEqual(summary["median_router_ms"], 40.0)
        self.assertAlmostEqual(summary["tool_error_rate"], 1 / 3)
        self.assertEqual(summary["failing_tools"][0]["name"], "send_sms")


if __name__ == "__main__":
    unittest.main()
