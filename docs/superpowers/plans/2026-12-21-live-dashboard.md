# Nova Dash: live backend dashboard on the Mac (Feature 17, second slice)

> **For agentic workers:** In this repo `agy` writes the code (AGENTS.md); Claude reviews each task, builds, and tests on the S22. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** One command on the Mac (`python3 tools/nova-dash/server.py`) opens a web dashboard on `http://127.0.0.1:8765` that shows, live, everything NovaAgent does on the phone: each turn as it runs (router pass, every model call with its tokens streaming in, every tool step and confirm wait, screen tasks, the final status), the app's debug logcat, and the phone's memory and temperature. Past turns stay browsable and searchable.

**Depends on:** `docs/superpowers/plans/2026-12-21-run-traces.md` Tasks 1–3 (the `Recorder` in `nova-ffi/src/trace.rs` and `TracesStore`).

**Architecture:**
- **Phone → Mac (live):** in **debug builds only**, the `Recorder` also sends small JSON events to `127.0.0.1:8765` over a plain `std::net::TcpStream` HTTP POST. `adb reverse tcp:8765 tcp:8765` (run by the server) carries that loopback port over USB to the Mac. The phone never runs a server and never sends to any host other than `127.0.0.1`. If nothing listens, the connect fails at once and the events are dropped.
- **Mac → phone (pull):** the server reads logcat and `dumpsys` through `adb`, and can import the phone's `traces.db` for turns made while the Mac was not connected.
- **Mac server:** Python standard library only (`http.server.ThreadingHTTPServer`, `sqlite3`, `subprocess`, `json`, `threading`). It keeps everything in its own `~/.nova-dash/dash.db` and pushes updates to the browser with Server-Sent Events.
- **Browser UI:** one `index.html` + `app.js` + `style.css`, vanilla JS, no CDN, no npm, no build step.

## Global Constraints

- No new dependencies. `nova-ffi` may add `serde_json` (already in the workspace, allowed by AGENTS.md).
- Live sending is off unless Kotlin passes a port; Kotlin passes `8765` only when `BuildConfig.DEBUG`, else `null`. The host is hard-coded `127.0.0.1`: no host setting anywhere.
- Live sending never blocks or slows a turn: events go into a bounded `std::sync::mpsc::sync_channel(512)` with `try_send` (drop when full); one background thread drains it, batches whatever is queued into one POST (newline-separated JSON), 500 ms connect/write timeouts, drops on any error. The thread is started once per process (`OnceLock`).
- Live text uses the same `text_cap` as `traces.db`.
- Server binds `127.0.0.1` only. UI puts all phone text in the page with `textContent`/`createTextNode`, never `innerHTML` (the text includes screen, notification and web content).
- Dashboard colors from `NovaColors` (`ui/design/NovaDesign.kt`): background `#000000`, panels `#141414`/`#1C1C1C`/`#2A2A2A`, text `#E6E6E6`/`#9A9A9A`, primary `#1F6F78`, accent `#4FA3AD`, errors `#FF8A80`. Title "Nova Dash". App name is always "NovaAgent".
- Rust: `cargo fmt`, `cargo clippy --all-targets -- -D warnings`, `cargo test` pass. Kotlin: `./gradlew :app:assembleDebug` builds. Python: `python3 -m py_compile tools/nova-dash/server.py` and `python3 tools/nova-dash/test_server.py` pass.
- Commit after each task; messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Live event format (phone → `POST /ingest`, one JSON object per line)

Every event has `type`, `key` (`"<turn_id>-<started_at_ms>"`, unique per turn) and `t` (ms since the turn started).

| type | extra fields | sent when |
|---|---|---|
| `turn_start` | `turn_id`, `source`, `model`, `input`, `started_at_ms` | recorder created |
| `span_start` | `seq`, `kind`, `name`, `input` | before an `llm` / `tool` / `screen` call |
| `tokens` | `seq`, `text` | each chunk through the tee sink (raw model output, router pass included) |
| `span_end` | the full `SpanRecord` fields | after the call (and for `note` spans, alone) |
| `reply` | `text` | each listener `TextDelta` |
| `turn_end` | `status`, `error`, `tainted`, `output`, `duration_ms`, `trace_id` (from `insert`, or null) | after `insert` |

---

### Task 5: live sender in `nova-ffi`

**Files:** create `core/crates/nova-ffi/src/live.rs`; modify `trace.rs`, `lib.rs`, `Cargo.toml`; `PhoneBrain.kt`/`AppGraph.kt` only if the open signature changes.

- `pub(crate) struct Live { port: u16 }` with `fn send(&self, event: serde_json::Value)`; the shared sender thread writes `POST /ingest HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/x-ndjson\r\nContent-Length: N\r\nConnection: close\r\n\r\n<body>` and reads/discards the response.
- `TracesStore::open(path, text_cap, live_port: Option<u16>)` and `open_in_memory(text_cap, live_port)`; `AppGraph` passes `if (BuildConfig.DEBUG) 8765u else null`.
- `Recorder` gets `live: Option<Live>` and emits the events in the table above. `span_start` before the inner call, `span_end` after; `seq` is assigned at start so both share it.
- [ ] **Tests:** `live::tests::posts_batched_ndjson` (bind a `TcpListener` on `127.0.0.1:0`, send 3 events, read one request, assert 3 lines and the headers); `trace::tests::live_events_in_order` (turn_start, span_start/tokens/span_end for llm#1, …, turn_end); `trace::tests::no_listener_does_not_block` (port with nothing listening: the turn takes < 1 s extra).
- [ ] **Commit** `FFI: stream run traces live to the Mac in debug builds`.

### Task 6: `tools/nova-dash/server.py`

**Files:** create `tools/nova-dash/server.py`, `tools/nova-dash/test_server.py`, `tools/nova-dash/README.md` (how to run, 10 lines).

CLI: `python3 tools/nova-dash/server.py [--port 8765] [--db ~/.nova-dash/dash.db] [--serial <adb serial>] [--no-adb]`. Prints the URL and opens it (`webbrowser.open`).

- **Storage (`dash.db`):** tables `turns` (key PK, turn_id, source, model, input, output, status, error, tainted, started_at_ms, duration_ms, origin `live|import`) and `spans` (key, seq, kind, name, offset_ms, duration_ms, input, output, is_error, tokens TEXT — the streamed raw text; PK (key, seq)). Upserts, so a live turn later imported is not duplicated (import key = same `"<turn_id>-<started_at_ms>"`).
- **`POST /ingest`:** parse each line, upsert into `dash.db`, broadcast to SSE clients. Bad lines are skipped, not fatal. Body limit 2 MB.
- **`GET /events`:** SSE stream of `{"ch":"trace","ev":<event>}`, `{"ch":"log",…}`, `{"ch":"stats",…}`, `{"ch":"conn",…}`. Each client has its own bounded queue; a slow client is dropped.
- **adb loop (thread, every 3 s unless `--no-adb`):** `adb devices` → `conn` event (device serial/model or none); when a device is present ensure `adb reverse tcp:8765 tcp:8765`; app pid via `adb shell pidof com.prajanova.agent`. Stats: TOTAL PSS from `dumpsys meminfo com.prajanova.agent`, battery temperature from `dumpsys battery`, thermal status from `dumpsys thermalservice` (first `Thermal Status:` line) → `stats` event, last 600 kept in memory.
- **logcat (thread):** `adb logcat -v epoch -T 1 NovaBrain:D NovaTiming:D NovaMemory:D NovaChats:D NovaSkills:D AndroidRuntime:E *:S` → `log` events `{ts, level, tag, msg}`; restart when it exits or the device reconnects; last 2,000 kept in memory.
- **`POST /api/import`:** `adb exec-out run-as com.prajanova.agent cat databases/traces.db` (and `-wal`, `-shm` if present) into a temp dir, open with `sqlite3`, upsert all traces/spans with origin `import`; returns counts.
- **`GET /api/turns?limit=&q=&source=&status=`**, **`GET /api/turn/<key>`** (turn + spans), **`GET /api/logs`**, **`GET /api/stats`**, **`GET /api/summary`** (last 24 h: turn count, ok/failed/cancelled, median and p90 turn ms, median router ms (`llm#1`), median ms per tool name, tool error rate, top 5 failing tools).
- Static files from `tools/nova-dash/web/`.
- [ ] **Tests (`test_server.py`, `unittest`, `--no-adb`, temp db, random port):** ingest a full fake turn → `/api/turn/<key>` returns spans in order with streamed tokens joined; bad line skipped; import from a fixture `traces.db` built with the same schema as `nova-store` and re-import does not duplicate; summary numbers on a known set.
- [ ] **Commit** `Nova Dash: Mac server for live run traces`.

### Task 7: `tools/nova-dash/web/` UI

**Files:** `index.html`, `app.js`, `style.css`.

Layout (desktop, full height, dark):
- **Top bar:** "Nova Dash", phone connection pill (green: device + app pid + a live event in the last 60 s; amber: device but no events; red: no device), phone PSS MB and temperature with tiny sparklines, **Import from phone** button, **Pause live** toggle.
- **Left — Turns:** newest first; each row: status dot (running pulses, ok, failed in `#FF8A80`, cancelled grey), source chip (chat/voice/bubble/task), first line of input, total ms, model. Search box + source/status filters. A running turn appears the moment `turn_start` arrives.
- **Center — Turn detail:** header (input, final reply, status, tainted badge, model, total ms). **Waterfall:** one row per span, bar placed by `offset_ms`/`duration_ms`, colored by kind (llm accent, tool primary, screen amber, note thin grey tick), label `name · ms`; a running span grows live. Click a row → expands: input, output (monospace, wrap, copy button); for `llm` spans the raw tokens stream in while running. Tool rows show `ask=true` as an "asked" badge and errors in red. Auto-follow the running turn unless the user picked another.
- **Right — tabs:** **Log** (live logcat, tag filter chips, text filter, pause, auto-scroll; lines with the selected turn's `turn=<id>` highlighted), **Stats** (summary from `/api/summary`, refreshed every 10 s: counts, median/p90, slowest tools, failing tools).
- Reconnects SSE with backoff; on load, fills from the `/api/*` endpoints first.
- [ ] Manual check with `--no-adb` and `curl` posting a fake turn (put the curl in the README).
- [ ] **Commit** `Nova Dash: live web UI`.

### Task 8: Phone check (Claude, not agy)

- [ ] Tell the owner before using the phone. Install the debug build, start `python3 tools/nova-dash/server.py`, check NovaAgent is in front, send a chat request and a bubble request; tap Deny/Cancel only.
- [ ] Expect: turn appears live, router tokens stream, tool span with "asked", logcat lines, PSS/temperature moving; then **Import from phone** adds nothing new (no duplicates).
