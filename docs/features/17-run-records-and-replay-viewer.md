# Feature 17: End-to-end observability (SQLite traces, Run Inspector, optional OTLP)

Status: **plan** (updated 2026-12-21). Replaces the earlier minimal `run_step` sketch with a complete end-to-end trace store in `nova-store` (`traces.db`) covering the full pipeline from voice/text input through routing, LLM inference, `nova-policy`, tool/screen execution, and voice output.

## Summary

Record every NovaAgent interaction as a single nested **trace** in a dedicated SQLite database (`traces.db`) inside `nova-store`. One `trace_id` follows a request end-to-end across Kotlin and Rust—capturing inputs, outputs, prompts, raw model output, LiteRT-LM `BenchmarkInfo` stats, `nova-policy` decisions, user approvals, tool/screen steps, voice STT/TTS latency, and device memory/thermal state. View traces on the phone in Settings → Run Inspector, export JSONL for offline analysis, or optionally stream them over home Wi-Fi as standard OTLP/HTTP JSON to Arize Phoenix or Langfuse during development.

## End-to-end span tree

Every interaction (typed chat, voice chat, voice bubble, or scheduled task) produces one root `trace` and nested child `spans`:

```text
trace (root: trace_id, chat_id, source=Brain|Voice|Bubble|Task, brain=phone|hosted, model, status, total_ms)
 ├── voice_stt        (engine=moonshine|android, audio_ms, transcript, ms)
 ├── route            (fast_path, matched_skills, offered_tools, recalled_memories, est_prompt_tokens, ms)
 ├── llm_call #1      (round=1, brain, model, backend=cpu|gpu|npu|http, system_prompt, messages, raw_output,
 │                     thinking, input_tokens, output_tokens, ttft_ms, prefill_tok_s, decode_tok_s,
 │                     native_ram_mb, thermal_status, ms)
 ├── policy_check #1  (tool, decision=Run|AskFirst|Refuse, tainted, always_allow_hit)
 ├── user_approval #1 (card_desc, outcome=approved_once|approved_always|denied|cancelled|spoken_yes, wait_ms)
 ├── tool_exec #1     (tool, args_json, result_text, is_error, ms)
 │    ├── screen_read (pkg, item_count, ms)
 │    ├── screen_step (action=tap|gesture_tap|type|scroll|back, target, ok, ms)
 │    └── mcp_call    (server, tool, http_status, ms)
 ├── llm_call #2      (final answer synthesis after tool result)
 └── voice_tts        (engine=supertonic|android, first_audio_ms, spoken_ms, interrupted, ms)
```

## SQLite schema (`nova-store/src/traces.rs` → `traces.db`)

Uses the existing `nova-store/src/sqlite.rs` helper (`open_and_init`, WAL mode, `PRAGMA foreign_keys = ON`, `user_version = 1`). Keeping traces in a separate `traces.db` isolates heavy debug writes and pruning from `chats.db`.

```sql
CREATE TABLE traces (
    trace_id            TEXT PRIMARY KEY,          -- UUID / monotonic hex id
    chat_id             TEXT,                      -- nullable for standalone scheduled runs
    turn_id             INTEGER,
    source              TEXT NOT NULL,             -- brain | voice | bubble | task
    brain               TEXT NOT NULL,             -- phone | hosted | local_parser
    model               TEXT NOT NULL,
    user_input          TEXT NOT NULL,
    final_output        TEXT,
    status              TEXT NOT NULL,             -- running | ok | failed | cancelled | max_steps
    error               TEXT,
    tainted             INTEGER NOT NULL DEFAULT 0,
    started_at_ms       INTEGER NOT NULL,
    ended_at_ms         INTEGER,
    duration_ms         INTEGER,
    total_input_tokens  INTEGER NOT NULL DEFAULT 0,
    total_output_tokens INTEGER NOT NULL DEFAULT 0,
    peak_native_ram_mb  INTEGER,
    thermal_status      TEXT                       -- none | light | moderate | severe | critical
);

CREATE TABLE spans (
    span_id             TEXT PRIMARY KEY,
    trace_id            TEXT NOT NULL REFERENCES traces(trace_id) ON DELETE CASCADE,
    parent_span_id      TEXT REFERENCES spans(span_id) ON DELETE CASCADE,
    seq                 INTEGER NOT NULL,          -- monotonic order within trace
    kind                TEXT NOT NULL,             -- voice_stt | route | llm_call | policy_check |
                                                   -- user_approval | tool_exec | screen_read |
                                                   -- screen_step | mcp_call | voice_tts
    name                TEXT NOT NULL,             -- e.g. "llm_call#1", "send_whatsapp", "moonshine_stt"
    status              TEXT NOT NULL,             -- ok | error | cancelled
    started_at_ms       INTEGER NOT NULL,
    ended_at_ms         INTEGER NOT NULL,
    duration_ms         INTEGER NOT NULL,
    input_json          TEXT,                      -- structured input payload (redacted/trimmed in release)
    output_json         TEXT,                      -- structured output payload (redacted/trimmed in release)
    metrics_json        TEXT,                      -- tokens, ttft_ms, prefill_tok_s, decode_tok_s, ram_mb
    error               TEXT
);

CREATE TABLE trace_events (
    id                  INTEGER PRIMARY KEY AUTOINCREMENT,
    trace_id            TEXT NOT NULL REFERENCES traces(trace_id) ON DELETE CASCADE,
    span_id             TEXT REFERENCES spans(span_id) ON DELETE CASCADE,
    ts_ms               INTEGER NOT NULL,
    kind                TEXT NOT NULL,             -- first_token | barge_in | gesture_fallback | retry | oom
    detail              TEXT
);

CREATE INDEX idx_traces_started ON traces(started_at_ms DESC);
CREATE INDEX idx_traces_chat    ON traces(chat_id, started_at_ms DESC);
CREATE INDEX idx_spans_trace    ON spans(trace_id, seq);
CREATE INDEX idx_events_trace   ON trace_events(trace_id, ts_ms);
```

### Retention & size bounds
- Auto-prune on app start and every 25 finished traces: delete traces older than **7 days** or beyond the newest **200 traces** (`ON DELETE CASCADE` clears `spans` and `trace_events`).
- Cap individual `input_json` / `output_json` blobs (300 chars in release builds; 16 KB in debug / full-capture mode) so `traces.db` stays small.

## Privacy & redaction rules

- **Never stored (even in debug):** password field contents (`ScreenReader.PASSWORD_MARK`), `SecretStore` API keys/tokens, and denied-package screens (`ScreenReader.DENIED_PACKAGES`).
- **Two capture modes:**
  - **Standard (release default):** stores span structure, timings, token counts, `BenchmarkInfo`, policy decisions, tool names, and truncated inputs/outputs (≤ 300 chars).
  - **Full capture (debug / developer toggle):** stores full system prompt, message history, raw model output, thinking blocks, and full tool results.
- **Network export is off by default:** nothing leaves the phone unless the developer explicitly configures a local OTLP endpoint in Developer Settings.

## End-to-end instrumentation flow (Kotlin + Rust)

1. **Kotlin starts the trace** as soon as the interaction begins (Send tap, Voice/Bubble mic tap, or `TaskWorker` start) via FFI `traceStart(chatId, source)` → receives `trace_id`.
2. **Voice STT (`VoiceController`):** records `voice_stt` span (Moonshine vs Android fallback, audio ms, transcript).
3. **Rust `nova-brain/src/turn.rs`:** receives `trace_id` in `run_turn(...)` and emits `route`, `llm_call`, `policy_check`, and `tool_exec` spans through a `TraceSink` trait (in-memory sink in unit tests, `TraceStore` in production).
4. **LiteRT-LM `BenchmarkInfo` (`SlotLlmEngine` / Kotlin bridge):** right after each local inference finishes, reads `getBenchmarkInfo()` (`lastPrefillTokenCount`, `lastPrefillTokensPerSecond`, `lastDecodeTokensPerSecond`, TTFT) plus `Debug.MemoryInfo` native PSS/RSS and attaches them to the `llm_call` span's `metrics_json`.
5. **Kotlin tools & UI:** `ChatViewModel` / `BubbleController` log `user_approval` (wait time + outcome); `ScreenTask` / `NovaAccessibilityService` log child `screen_read` and `screen_step` spans; `VoiceController` logs `voice_tts`.
6. **Kotlin finishes the trace** via `traceFinish(traceId, status, finalOutput, error)`.

## Viewing & local server access (no HTTP server on the phone)

NovaAgent never runs an HTTP server on the phone (consistent with Feature 28; Android kills background servers anyway). Instead, `traces.db` is always saved locally on the device, and during development the phone pushes finished traces **out** to a local server running on your Mac over USB (`adb reverse`) or home Wi-Fi:

### 1. Live local Mac server: Arize Phoenix (richest UI)
- Run on your Mac: `phoenix serve` (or `docker run -p 6006:6006 arizephoenix/phoenix:latest`), then open `localhost:6006` in your browser.
- **Over USB (recommended, no LAN IP changes):** run `adb reverse tcp:6006 tcp:6006` and set NovaAgent's dev OTLP endpoint to `127.0.0.1:6006/v1/traces`.
- **Over home Wi-Fi:** point the dev OTLP endpoint at `<mac-lan-ip>:6006/v1/traces`.
- `nova-net/src/otlp.rs` (~80 lines using existing `reqwest` + `serde_json`) posts each completed trace in standard OTLP/HTTP JSON (`gen_ai.*` semantic conventions). Plain HTTP is allowed only for loopback/private LAN IPs (reusing `page_fetch::is_blocked_host`, same rule as Feature 28). Also compatible with Langfuse.

### 2. Zero-dependency local Mac server (`scripts/trace-viewer.py`)
- Single Python script in the repo using only Python's standard library (`http.server` + `sqlite3`), serving a NovaAgent-specific waterfall UI on `127.0.0.1:8765`:
  - **Live mode:** `adb reverse tcp:8765 tcp:8765` → phone posts finished trace JSON to `127.0.0.1:8765/trace` and the browser shows each turn live.
  - **Offline pull mode:** pull the phone's database directly via USB and browse it locally:
    ```bash
    adb exec-out run-as com.prajanova.agent cat databases/traces.db > /tmp/traces.db
    python3 scripts/trace-viewer.py /tmp/traces.db
    ```
- Useful when you want zero external installs (no Phoenix/Docker) and direct views of `nova-policy` decisions, `ScreenReader` output, and `BenchmarkInfo` tok/s. Doubles as the eval/export corpus for Feature 08 (named routines) and FunctionGemma fine-tuning.

### 3. On the phone (away from your Mac)
- **Settings → Diagnostics → Run Inspector:** Compose screen reading `traces.db` via `nova-ffi`. Lists recent traces (status badge, source, model, total ms, token count); tapping opens the nested span tree with expandable input/output/metrics JSON and a **Share / Export JSON** button.

## Where the code goes

- **`core/crates/nova-types`:** `TraceSpan`, `SpanKind`, `TraceEvent`, `TraceSummary`.
- **`core/crates/nova-store/src/traces.rs` (new):** `TraceStore` with `traces.db` schema, insert/finish/query/prune/export-JSON, and unit tests.
- **`core/crates/nova-brain/src/turn.rs`:** `TraceSink` trait + span emission at route, LLM, policy, and tool boundaries.
- **`core/crates/nova-net/src/otlp.rs` (new, optional dev):** OTLP/HTTP JSON serializer + async fire-and-forget POST (loopback/LAN plain HTTP or HTTPS only).
- **`core/crates/nova-ffi`:** Expose `trace_start`, `trace_add_span`, `trace_add_event`, `trace_finish`, `trace_list`, `trace_get`, `trace_export_json`, `trace_clear`.
- **`scripts/trace-viewer.py` (new, dev tool):** Zero-dependency local Mac web viewer + optional live ingest server for `traces.db`.
- **`android/`:** Wire `trace_id` across `VoiceController`, `ChatViewModel`, `BubbleController`, `PhoneBrain` (`BenchmarkInfo` + `Debug.MemoryInfo`), `ScreenTask`, and `TaskWorker`; add Settings → Run Inspector UI (Stitch design before building).

## Build order

1. `nova-types` + `nova-store/src/traces.rs` (SQLite schema, pruning, JSON export, unit tests).
2. `nova-brain/src/turn.rs` (`TraceSink` instrumentation across route, LLM, policy, tool loop, unit tests).
3. `nova-ffi` + Kotlin end-to-end wiring (`VoiceController` STT/TTS, `BenchmarkInfo`, `user_approval`, `ScreenTask`, `TaskWorker`).
4. Local Mac viewer: `nova-net/src/otlp.rs` (Arize Phoenix via `adb reverse tcp:6006 tcp:6006`) and/or `scripts/trace-viewer.py` (zero-dep viewer over `adb` pull or `adb reverse tcp:8765 tcp:8765`).
5. Settings → Run Inspector UI on phone.

## Tests

- `nova-store`: schema init/verify, cascade delete, 7-day & 200-trace pruning, JSON export round-trip.
- `nova-brain`: in-memory `TraceSink` verifies exact span tree (`route` → `llm_call` → `policy_check` → `tool_exec` → `llm_call`) for both local and hosted turns, plus error/cancel cases.
- Redaction: password fields, API keys, and denied packages never appear in `input_json` or `output_json`.
- `nova-net/src/otlp.rs`: unit test verifies valid OTLP/HTTP JSON payload with `gen_ai.*` attributes and blocks public `http://` endpoints.
