#!/usr/bin/env python3
"""Nova Dash: local live dashboard server for NovaAgent run traces."""

from __future__ import annotations

import argparse
import collections
import functools
import http.server
import json
import math
import mimetypes
import os
import pathlib
import queue
import re
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import webbrowser
from typing import Any

PACKAGE_NAME = "com.prajanova.agent"
MAX_INGEST_BYTES = 2 * 1024 * 1024
MAX_LOGS = 2000
MAX_STATS = 600
DAY_MS = 24 * 60 * 60 * 1000
SSE_QUEUE_SIZE = 256
WEB_DIR = pathlib.Path(__file__).resolve().parent / "web"

LOGCAT_RE = re.compile(
    r"^\s*(\d+(?:\.\d+)?)\s+\d+\s+\d+\s+([VDIWEFA])\s+([^:]+):\s?(.*)$"
)
PSS_RE = re.compile(r"^\s*TOTAL(?:\s+PSS)?:\s+(\d+)\b", re.MULTILINE)
TEMP_RE = re.compile(r"^\s*temperature:\s*(-?\d+)", re.MULTILINE)
THERMAL_RE = re.compile(r"^\s*Thermal Status:\s*(.+?)\s*$", re.MULTILINE)
MODEL_RE = re.compile(r"\bmodel:(\S+)")

SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS turns (
    key TEXT PRIMARY KEY,
    turn_id INTEGER NOT NULL,
    source TEXT NOT NULL,
    model TEXT NOT NULL,
    input TEXT NOT NULL,
    output TEXT NOT NULL,
    status TEXT NOT NULL,
    error TEXT,
    tainted INTEGER NOT NULL DEFAULT 0,
    started_at_ms INTEGER NOT NULL,
    duration_ms INTEGER NOT NULL DEFAULT 0,
    origin TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_turns_started ON turns(started_at_ms DESC);

CREATE TABLE IF NOT EXISTS spans (
    key TEXT NOT NULL,
    seq INTEGER NOT NULL,
    kind TEXT NOT NULL,
    name TEXT NOT NULL,
    offset_ms INTEGER NOT NULL,
    duration_ms INTEGER NOT NULL,
    input TEXT NOT NULL,
    output TEXT NOT NULL,
    is_error INTEGER NOT NULL,
    tokens TEXT NOT NULL DEFAULT '',
    PRIMARY KEY (key, seq)
);
"""


def now_ms() -> int:
    return int(time.time() * 1000)


def percentile(values: list[int | float], pct: float) -> float | None:
    if not values:
        return None
    s = sorted(values)
    n = len(s)
    if pct == 50:
        mid = n // 2
        if n % 2 == 1:
            return float(s[mid])
        return (s[mid - 1] + s[mid]) / 2.0
    idx = max(0, min(n - 1, math.ceil((pct / 100.0) * n) - 1))
    return float(s[idx])


def row_to_turn(row: sqlite3.Row) -> dict[str, Any]:
    return {
        "key": row["key"],
        "turn_id": row["turn_id"],
        "source": row["source"],
        "model": row["model"],
        "input": row["input"],
        "output": row["output"],
        "status": row["status"],
        "error": row["error"],
        "tainted": bool(row["tainted"]),
        "started_at_ms": row["started_at_ms"],
        "duration_ms": row["duration_ms"],
        "origin": row["origin"],
    }


def row_to_span(row: sqlite3.Row) -> dict[str, Any]:
    return {
        "key": row["key"],
        "seq": row["seq"],
        "kind": row["kind"],
        "name": row["name"],
        "offset_ms": row["offset_ms"],
        "duration_ms": row["duration_ms"],
        "input": row["input"],
        "output": row["output"],
        "is_error": bool(row["is_error"]),
        "tokens": row["tokens"],
    }


class DashStore:
    def __init__(self, db_path: str | pathlib.Path):
        path = pathlib.Path(db_path).expanduser()
        if str(path) != ":memory:":
            path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.Lock()
        self._conn = sqlite3.connect(str(path), check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._conn.executescript(SCHEMA_SQL)
            self._conn.execute("PRAGMA journal_mode=WAL")
            self._conn.commit()

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def apply_event(self, ev: dict[str, Any]) -> bool:
        ev_type = ev.get("type")
        key = ev.get("key")
        if not isinstance(ev_type, str) or not isinstance(key, str) or not key:
            return False
        t = int(ev.get("t") or 0)
        with self._lock:
            cur = self._conn
            if ev_type == "turn_start":
                cur.execute(
                    """
                    INSERT INTO turns (key, turn_id, source, model, input, output, status, error, tainted, started_at_ms, duration_ms, origin)
                    VALUES (?, ?, ?, ?, ?, '', 'running', NULL, 0, ?, 0, 'live')
                    ON CONFLICT(key) DO UPDATE SET
                        turn_id=excluded.turn_id,
                        source=excluded.source,
                        model=excluded.model,
                        input=excluded.input,
                        started_at_ms=excluded.started_at_ms,
                        origin='live'
                    """,
                    (
                        key,
                        int(ev.get("turn_id") or 0),
                        str(ev.get("source") or ""),
                        str(ev.get("model") or ""),
                        str(ev.get("input") or ""),
                        int(ev.get("started_at_ms") or 0),
                    ),
                )
            elif ev_type == "span_start":
                seq = int(ev.get("seq") or 0)
                cur.execute(
                    """
                    INSERT INTO spans (key, seq, kind, name, offset_ms, duration_ms, input, output, is_error, tokens)
                    VALUES (?, ?, ?, ?, ?, 0, ?, '', 0, '')
                    ON CONFLICT(key, seq) DO UPDATE SET
                        kind=excluded.kind,
                        name=excluded.name,
                        offset_ms=excluded.offset_ms,
                        input=excluded.input
                    """,
                    (
                        key,
                        seq,
                        str(ev.get("kind") or ""),
                        str(ev.get("name") or ""),
                        t,
                        str(ev.get("input") or ""),
                    ),
                )
            elif ev_type == "tokens":
                seq = int(ev.get("seq") or 0)
                text = str(ev.get("text") or "")
                cur.execute(
                    """
                    INSERT INTO spans (key, seq, kind, name, offset_ms, duration_ms, input, output, is_error, tokens)
                    VALUES (?, ?, 'llm', '', ?, 0, '', '', 0, ?)
                    ON CONFLICT(key, seq) DO UPDATE SET
                        tokens=spans.tokens || excluded.tokens
                    """,
                    (key, seq, t, text),
                )
            elif ev_type == "span_end":
                seq = int(ev.get("seq") or 0)
                cur.execute(
                    """
                    INSERT INTO spans (key, seq, kind, name, offset_ms, duration_ms, input, output, is_error, tokens)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, '')
                    ON CONFLICT(key, seq) DO UPDATE SET
                        kind=excluded.kind,
                        name=excluded.name,
                        offset_ms=excluded.offset_ms,
                        duration_ms=excluded.duration_ms,
                        input=excluded.input,
                        output=excluded.output,
                        is_error=excluded.is_error
                    """,
                    (
                        key,
                        seq,
                        str(ev.get("kind") or ""),
                        str(ev.get("name") or ""),
                        int(ev.get("offset_ms") if ev.get("offset_ms") is not None else t),
                        int(ev.get("duration_ms") or 0),
                        str(ev.get("input") or ""),
                        str(ev.get("output") or ""),
                        1 if ev.get("is_error") else 0,
                    ),
                )
            elif ev_type == "reply":
                text = str(ev.get("text") or "")
                cur.execute(
                    """
                    INSERT INTO turns (key, turn_id, source, model, input, output, status, error, tainted, started_at_ms, duration_ms, origin)
                    VALUES (?, 0, '', '', '', ?, 'running', NULL, 0, 0, 0, 'live')
                    ON CONFLICT(key) DO UPDATE SET
                        output=turns.output || excluded.output
                    """,
                    (key, text),
                )
            elif ev_type == "turn_end":
                error = ev.get("error")
                cur.execute(
                    """
                    INSERT INTO turns (key, turn_id, source, model, input, output, status, error, tainted, started_at_ms, duration_ms, origin)
                    VALUES (?, 0, '', '', '', ?, ?, ?, ?, 0, ?, 'live')
                    ON CONFLICT(key) DO UPDATE SET
                        status=excluded.status,
                        error=excluded.error,
                        tainted=excluded.tainted,
                        output=excluded.output,
                        duration_ms=excluded.duration_ms,
                        origin='live'
                    """,
                    (
                        key,
                        str(ev.get("output") or ""),
                        str(ev.get("status") or "ok"),
                        None if error is None else str(error),
                        1 if ev.get("tainted") else 0,
                        int(ev.get("duration_ms") if ev.get("duration_ms") is not None else t),
                    ),
                )
            else:
                return False
            cur.commit()
        return True

    def import_traces_db(self, db_path: str | pathlib.Path) -> dict[str, int]:
        src = sqlite3.connect(str(db_path))
        src.row_factory = sqlite3.Row
        try:
            traces = src.execute(
                "SELECT id, turn_id, source, model, input, output, status, error, tainted, started_at_ms, duration_ms FROM traces"
            ).fetchall()
            spans_by_trace: dict[int, list[sqlite3.Row]] = collections.defaultdict(list)
            for s in src.execute(
                "SELECT trace_id, seq, kind, name, offset_ms, duration_ms, input, output, is_error FROM spans ORDER BY trace_id, seq"
            ).fetchall():
                spans_by_trace[int(s["trace_id"])].append(s)
        finally:
            src.close()

        imported = 0
        inserted = 0
        span_count = 0
        with self._lock:
            cur = self._conn
            for tr in traces:
                key = f"{tr['turn_id']}-{tr['started_at_ms']}"
                existed = (
                    cur.execute("SELECT 1 FROM turns WHERE key = ?", (key,)).fetchone()
                    is not None
                )
                cur.execute(
                    """
                    INSERT INTO turns (key, turn_id, source, model, input, output, status, error, tainted, started_at_ms, duration_ms, origin)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'import')
                    ON CONFLICT(key) DO UPDATE SET
                        turn_id=excluded.turn_id,
                        source=excluded.source,
                        model=excluded.model,
                        input=excluded.input,
                        output=excluded.output,
                        status=excluded.status,
                        error=excluded.error,
                        tainted=excluded.tainted,
                        started_at_ms=excluded.started_at_ms,
                        duration_ms=excluded.duration_ms,
                        origin=CASE WHEN turns.origin = 'live' THEN 'live' ELSE 'import' END
                    """,
                    (
                        key,
                        int(tr["turn_id"]),
                        str(tr["source"]),
                        str(tr["model"]),
                        str(tr["input"]),
                        str(tr["output"]),
                        str(tr["status"]),
                        None if tr["error"] is None else str(tr["error"]),
                        1 if tr["tainted"] else 0,
                        int(tr["started_at_ms"]),
                        int(tr["duration_ms"]),
                    ),
                )
                imported += 1
                if not existed:
                    inserted += 1
                for sp in spans_by_trace.get(int(tr["id"]), []):
                    cur.execute(
                        """
                        INSERT INTO spans (key, seq, kind, name, offset_ms, duration_ms, input, output, is_error, tokens)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, '')
                        ON CONFLICT(key, seq) DO UPDATE SET
                            kind=excluded.kind,
                            name=excluded.name,
                            offset_ms=excluded.offset_ms,
                            duration_ms=excluded.duration_ms,
                            input=excluded.input,
                            output=excluded.output,
                            is_error=excluded.is_error
                        """,
                        (
                            key,
                            int(sp["seq"]),
                            str(sp["kind"]),
                            str(sp["name"]),
                            int(sp["offset_ms"]),
                            int(sp["duration_ms"]),
                            str(sp["input"]),
                            str(sp["output"]),
                            1 if sp["is_error"] else 0,
                        ),
                    )
                    span_count += 1
            cur.commit()
        return {"imported": imported, "inserted": inserted, "spans": span_count}

    def list_turns(
        self,
        limit: int = 100,
        q: str = "",
        source: str = "",
        status: str = "",
    ) -> list[dict[str, Any]]:
        limit = max(1, min(500, limit))
        clauses: list[str] = []
        params: list[Any] = []
        if q:
            like = f"%{q}%"
            clauses.append("(input LIKE ? OR output LIKE ? OR model LIKE ?)")
            params.extend([like, like, like])
        if source:
            clauses.append("source = ?")
            params.append(source)
        if status:
            clauses.append("status = ?")
            params.append(status)
        where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
        sql = f"SELECT * FROM turns {where} ORDER BY started_at_ms DESC, turn_id DESC LIMIT ?"
        params.append(limit)
        with self._lock:
            rows = self._conn.execute(sql, params).fetchall()
        return [row_to_turn(r) for r in rows]

    def get_turn(self, key: str) -> dict[str, Any] | None:
        with self._lock:
            trow = self._conn.execute(
                "SELECT * FROM turns WHERE key = ?", (key,)
            ).fetchone()
            if trow is None:
                return None
            srows = self._conn.execute(
                "SELECT * FROM spans WHERE key = ? ORDER BY seq ASC", (key,)
            ).fetchall()
        return {"turn": row_to_turn(trow), "spans": [row_to_span(r) for r in srows]}

    def summary(self, current_ms: int | None = None) -> dict[str, Any]:
        cutoff = (current_ms if current_ms is not None else now_ms()) - DAY_MS
        with self._lock:
            turns = self._conn.execute(
                "SELECT key, status, duration_ms FROM turns WHERE started_at_ms >= ?",
                (cutoff,),
            ).fetchall()
            keys = [r["key"] for r in turns]
            spans: list[sqlite3.Row] = []
            if keys:
                placeholders = ",".join("?" for _ in keys)
                spans = self._conn.execute(
                    f"SELECT kind, name, duration_ms, is_error FROM spans WHERE key IN ({placeholders})",
                    keys,
                ).fetchall()

        counts = {"ok": 0, "failed": 0, "cancelled": 0, "running": 0}
        turn_durations: list[int] = []
        for r in turns:
            st = str(r["status"])
            if st in counts:
                counts[st] += 1
            if st != "running":
                turn_durations.append(int(r["duration_ms"]))

        router_durations: list[int] = []
        tool_durations: dict[str, list[int]] = collections.defaultdict(list)
        tool_errors: dict[str, int] = collections.defaultdict(int)
        for s in spans:
            kind = str(s["kind"])
            name = str(s["name"])
            if kind == "llm" and name == "llm#1":
                router_durations.append(int(s["duration_ms"]))
            elif kind == "tool":
                tool_durations[name].append(int(s["duration_ms"]))
                if s["is_error"]:
                    tool_errors[name] += 1

        tools: list[dict[str, Any]] = []
        for name, durs in tool_durations.items():
            cnt = len(durs)
            errs = tool_errors.get(name, 0)
            tools.append(
                {
                    "name": name,
                    "count": cnt,
                    "errors": errs,
                    "error_rate": (errs / cnt) if cnt else 0.0,
                    "median_ms": percentile(durs, 50),
                }
            )
        tools.sort(key=lambda t: (-(t["median_ms"] or 0.0), t["name"]))

        failing_tools = sorted(
            [t for t in tools if t["errors"] > 0],
            key=lambda t: (-t["errors"], -t["error_rate"], t["name"]),
        )[:5]

        total_tools = sum(t["count"] for t in tools)
        total_tool_errors = sum(t["errors"] for t in tools)

        return {
            "turn_count": len(turns),
            "ok": counts["ok"],
            "failed": counts["failed"],
            "cancelled": counts["cancelled"],
            "running": counts["running"],
            "median_turn_ms": percentile(turn_durations, 50),
            "p90_turn_ms": percentile(turn_durations, 90),
            "median_router_ms": percentile(router_durations, 50),
            "tool_error_rate": (total_tool_errors / total_tools) if total_tools else 0.0,
            "tools": tools,
            "failing_tools": failing_tools,
        }


class Hub:
    def __init__(
        self,
        store: DashStore,
        port: int,
        serial: str | None = None,
        enable_adb: bool = True,
    ):
        self.store = store
        self.port = port
        self.serial = serial
        self.enable_adb = enable_adb
        self._lock = threading.Lock()
        self._clients: list[queue.Queue[str]] = []
        self.logs: collections.deque[dict[str, Any]] = collections.deque(maxlen=MAX_LOGS)
        self.stats: collections.deque[dict[str, Any]] = collections.deque(maxlen=MAX_STATS)
        self.last_live_ms: int | None = None
        self.conn_state: dict[str, Any] = {
            "device": None,
            "model": None,
            "pid": None,
            "last_live_ms": None,
        }
        self._stop = threading.Event()
        self._reversed_serial: str | None = None
        self._logcat_proc: subprocess.Popen[str] | None = None
        self._threads: list[threading.Thread] = []

    def start(self) -> None:
        if not self.enable_adb:
            return
        t_adb = threading.Thread(target=self._adb_loop, name="dash-adb", daemon=True)
        t_log = threading.Thread(target=self._logcat_loop, name="dash-logcat", daemon=True)
        t_adb.start()
        t_log.start()
        self._threads.extend([t_adb, t_log])

    def stop(self) -> None:
        self._stop.set()
        proc = self._logcat_proc
        if proc is not None:
            try:
                proc.terminate()
            except OSError:
                pass
        for t in self._threads:
            t.join(timeout=2.0)

    def subscribe(self) -> queue.Queue[str]:
        q: queue.Queue[str] = queue.Queue(maxsize=SSE_QUEUE_SIZE)
        with self._lock:
            self._clients.append(q)
            conn_msg = json.dumps({"ch": "conn", "ev": dict(self.conn_state)})
        try:
            q.put_nowait(conn_msg)
        except queue.Full:
            pass
        return q

    def unsubscribe(self, q: queue.Queue[str]) -> None:
        with self._lock:
            try:
                self._clients.remove(q)
            except ValueError:
                pass

    def broadcast(self, ch: str, ev: Any) -> None:
        payload = json.dumps({"ch": ch, "ev": ev})
        dead: list[queue.Queue[str]] = []
        with self._lock:
            clients = list(self._clients)
        for q in clients:
            try:
                q.put_nowait(payload)
            except queue.Full:
                dead.append(q)
        if dead:
            with self._lock:
                for q in dead:
                    try:
                        self._clients.remove(q)
                    except ValueError:
                        pass

    def ingest_event(self, ev: dict[str, Any]) -> bool:
        if not self.store.apply_event(ev):
            return False
        ts = now_ms()
        with self._lock:
            self.last_live_ms = ts
            self.conn_state["last_live_ms"] = ts
        self.broadcast("trace", ev)
        return True

    def get_logs(self) -> list[dict[str, Any]]:
        with self._lock:
            return list(self.logs)

    def get_stats(self) -> list[dict[str, Any]]:
        with self._lock:
            return list(self.stats)

    def _adb_cmd(self, *args: str, serial: str | None = None) -> list[str]:
        cmd = ["adb"]
        target = serial or self.serial
        if target:
            cmd.extend(["-s", target])
        cmd.extend(args)
        return cmd

    def _run_adb(
        self, *args: str, serial: str | None = None, timeout: float = 5.0
    ) -> str | None:
        try:
            res = subprocess.run(
                self._adb_cmd(*args, serial=serial),
                capture_output=True,
                text=True,
                timeout=timeout,
            )
            if res.returncode != 0:
                return None
            return res.stdout
        except (OSError, subprocess.SubprocessError):
            return None

    def _detect_device(self) -> tuple[str | None, str | None]:
        out = self._run_adb("devices", "-l")
        if not out:
            return (None, None)
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) < 2 or parts[1] != "device":
                continue
            ser = parts[0]
            if self.serial and ser != self.serial:
                continue
            m = MODEL_RE.search(line)
            model = m.group(1) if m else None
            return (ser, model)
        return (None, None)

    def _adb_loop(self) -> None:
        while not self._stop.is_set():
            device, model = self._detect_device()
            pid: int | None = None
            if device:
                if self._reversed_serial != device:
                    rev = self._run_adb(
                        "reverse",
                        f"tcp:{self.port}",
                        f"tcp:{self.port}",
                        serial=device,
                    )
                    if rev is not None:
                        self._reversed_serial = device
                pid_out = self._run_adb("shell", "pidof", PACKAGE_NAME, serial=device)
                if pid_out:
                    first = pid_out.strip().split()
                    if first and first[0].isdigit():
                        pid = int(first[0])
                mem_out = self._run_adb(
                    "shell", "dumpsys", "meminfo", PACKAGE_NAME, serial=device
                )
                bat_out = self._run_adb("shell", "dumpsys", "battery", serial=device)
                thm_out = self._run_adb(
                    "shell", "dumpsys", "thermalservice", serial=device
                )
                pss_mb: float | None = None
                if mem_out:
                    pm = PSS_RE.search(mem_out)
                    if pm:
                        pss_mb = round(int(pm.group(1)) / 1024.0, 1)
                temp_c: float | None = None
                if bat_out:
                    tm = TEMP_RE.search(bat_out)
                    if tm:
                        temp_c = round(int(tm.group(1)) / 10.0, 1)
                thermal: str | None = None
                if thm_out:
                    thm = THERMAL_RE.search(thm_out)
                    if thm:
                        thermal = thm.group(1).strip()
                if pss_mb is not None or temp_c is not None or thermal is not None:
                    sample = {
                        "ts": now_ms(),
                        "pss_mb": pss_mb,
                        "temp_c": temp_c,
                        "thermal": thermal,
                    }
                    with self._lock:
                        self.stats.append(sample)
                    self.broadcast("stats", sample)
            else:
                self._reversed_serial = None

            with self._lock:
                self.conn_state = {
                    "device": device,
                    "model": model,
                    "pid": pid,
                    "last_live_ms": self.last_live_ms,
                }
                state = dict(self.conn_state)
            self.broadcast("conn", state)
            self._stop.wait(3.0)

    def _logcat_loop(self) -> None:
        while not self._stop.is_set():
            with self._lock:
                device = self.conn_state.get("device")
            if not device:
                self._stop.wait(1.0)
                continue
            cmd = self._adb_cmd(
                "logcat",
                "-v",
                "epoch",
                "-T",
                "1",
                "NovaBrain:D",
                "NovaTiming:D",
                "NovaMemory:D",
                "NovaChats:D",
                "NovaSkills:D",
                "AndroidRuntime:E",
                "*:S",
                serial=device,
            )
            try:
                proc = subprocess.Popen(
                    cmd,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.DEVNULL,
                    text=True,
                    errors="replace",
                )
                self._logcat_proc = proc
                assert proc.stdout is not None
                for line in proc.stdout:
                    if self._stop.is_set():
                        break
                    m = LOGCAT_RE.match(line)
                    if not m:
                        continue
                    entry = {
                        "ts": int(float(m.group(1)) * 1000),
                        "level": m.group(2),
                        "tag": m.group(3).strip(),
                        "msg": m.group(4).rstrip("\r\n"),
                    }
                    with self._lock:
                        self.logs.append(entry)
                    self.broadcast("log", entry)
                proc.wait(timeout=2.0)
            except (OSError, subprocess.SubprocessError):
                pass
            finally:
                self._logcat_proc = None
            if not self._stop.is_set():
                self._stop.wait(1.0)

    def import_from_phone(self) -> dict[str, Any]:
        with self._lock:
            device = self.conn_state.get("device") or self.serial
        with tempfile.TemporaryDirectory(prefix="nova-dash-import-") as tmpdir:
            tmp = pathlib.Path(tmpdir)
            for suffix in ("", "-wal", "-shm"):
                remote = f"databases/traces.db{suffix}"
                try:
                    res = subprocess.run(
                        self._adb_cmd(
                            "exec-out",
                            "run-as",
                            PACKAGE_NAME,
                            "cat",
                            remote,
                            serial=device,
                        ),
                        capture_output=True,
                        timeout=15.0,
                    )
                except (OSError, subprocess.SubprocessError) as e:
                    if suffix == "":
                        return {"error": str(e), "imported": 0, "inserted": 0, "spans": 0}
                    continue
                if res.returncode != 0 or (suffix == "" and not res.stdout):
                    if suffix == "":
                        return {
                            "error": "Could not read traces.db from phone",
                            "imported": 0,
                            "inserted": 0,
                            "spans": 0,
                        }
                    continue
                (tmp / f"traces.db{suffix}").write_bytes(res.stdout)
            try:
                return self.store.import_traces_db(tmp / "traces.db")
            except sqlite3.Error as e:
                return {"error": str(e), "imported": 0, "inserted": 0, "spans": 0}


class DashHandler(http.server.BaseHTTPRequestHandler):
    hub: Hub

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        return

    def _send_json(self, code: int, obj: Any) -> None:
        data = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _send_static(self, rel_path: str) -> None:
        target = "index.html" if rel_path in ("", "/") else rel_path.lstrip("/")
        try:
            full = (WEB_DIR / target).resolve()
            full.relative_to(WEB_DIR.resolve())
        except ValueError:
            self.send_error(403)
            return
        if not full.is_file():
            self.send_error(404)
            return
        data = full.read_bytes()
        ctype, _ = mimetypes.guess_type(str(full))
        self.send_response(200)
        self.send_header("Content-Type", ctype or "application/octet-stream")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _handle_sse(self) -> None:
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "keep-alive")
        self.end_headers()
        q = self.hub.subscribe()
        try:
            while True:
                try:
                    msg = q.get(timeout=15.0)
                    chunk = f"data: {msg}\n\n".encode("utf-8")
                except queue.Empty:
                    chunk = b": ping\n\n"
                self.wfile.write(chunk)
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            self.hub.unsubscribe(q)

    def do_GET(self) -> None:  # noqa: N802
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)

        if path == "/events":
            self._handle_sse()
            return
        if path == "/api/turns":
            try:
                limit = int(qs.get("limit", ["100"])[0])
            except ValueError:
                limit = 100
            turns = self.hub.store.list_turns(
                limit=limit,
                q=qs.get("q", [""])[0],
                source=qs.get("source", [""])[0],
                status=qs.get("status", [""])[0],
            )
            self._send_json(200, {"turns": turns})
            return
        if path.startswith("/api/turn/"):
            key = urllib.parse.unquote(path[len("/api/turn/") :])
            data = self.hub.store.get_turn(key)
            if data is None:
                self._send_json(404, {"error": "not found"})
            else:
                self._send_json(200, data)
            return
        if path == "/api/logs":
            self._send_json(200, {"logs": self.hub.get_logs()})
            return
        if path == "/api/stats":
            self._send_json(200, {"stats": self.hub.get_stats()})
            return
        if path == "/api/summary":
            now_param = qs.get("now_ms", [None])[0]
            try:
                cur_ms = int(now_param) if now_param is not None else None
            except ValueError:
                cur_ms = None
            self._send_json(200, self.hub.store.summary(current_ms=cur_ms))
            return
        self._send_static(path)

    def do_POST(self) -> None:  # noqa: N802
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        if path == "/ingest":
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                self._send_json(400, {"error": "bad content-length"})
                return
            if length < 0:
                self._send_json(400, {"error": "bad content-length"})
                return
            if length > MAX_INGEST_BYTES:
                self._send_json(413, {"error": "body too large"})
                return
            body = self.rfile.read(length).decode("utf-8", errors="replace")
            ingested = 0
            skipped = 0
            for raw_line in body.splitlines():
                line = raw_line.strip()
                if not line:
                    continue
                try:
                    ev = json.loads(line)
                except json.JSONDecodeError:
                    skipped += 1
                    continue
                if isinstance(ev, dict) and self.hub.ingest_event(ev):
                    ingested += 1
                else:
                    skipped += 1
            self._send_json(200, {"ok": True, "ingested": ingested, "skipped": skipped})
            return
        if path == "/api/import":
            res = self.hub.import_from_phone()
            code = 200 if "error" not in res else 502
            self._send_json(code, res)
            return
        self._send_json(404, {"error": "not found"})


def create_server(
    host: str = "127.0.0.1",
    port: int = 8765,
    db_path: str | pathlib.Path = "~/.nova-dash/dash.db",
    serial: str | None = None,
    enable_adb: bool = True,
) -> tuple[http.server.ThreadingHTTPServer, Hub]:
    store = DashStore(db_path)
    hub = Hub(store=store, port=port, serial=serial, enable_adb=enable_adb)

    handler = type("BoundDashHandler", (DashHandler,), {"hub": hub})
    httpd = http.server.ThreadingHTTPServer((host, port), handler)
    httpd.daemon_threads = True
    hub.port = httpd.server_address[1]
    return httpd, hub


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Nova Dash live trace dashboard")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--db", default="~/.nova-dash/dash.db")
    parser.add_argument("--serial", default=None)
    parser.add_argument("--no-adb", action="store_true")
    args = parser.parse_args(argv)

    httpd, hub = create_server(
        host="127.0.0.1",
        port=args.port,
        db_path=args.db,
        serial=args.serial,
        enable_adb=not args.no_adb,
    )
    hub.start()
    url = f"http://127.0.0.1:{httpd.server_address[1]}"
    print(f"Nova Dash running at {url}", flush=True)
    try:
        webbrowser.open(url)
    except Exception:
        pass
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        hub.stop()
        httpd.server_close()
        hub.store.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
