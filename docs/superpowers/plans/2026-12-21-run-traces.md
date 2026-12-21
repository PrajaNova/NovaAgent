# Run Traces (Feature 17, first slice) Implementation Plan

> **For agentic workers:** In this repo `agy` writes the code (AGENTS.md); Claude reviews each task, builds, and tests on the S22. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every turn (chat, voice, bubble, scheduled task) is saved as one trace with its spans in `traces.db` on the phone, so a wrong action can be read back afterwards with `adb` + `sqlite3`.

**Architecture:** All turns pass through `nova-ffi` `TurnBrain::run_turn`. That function wraps the `LlmEngine`, the `PhoneHost` and the `TurnListener` in small recorders, collects spans in memory while the turn runs, and writes the whole trace in one transaction after `run_turn` returns. `nova-brain/src/turn.rs` is **not changed**. The store is a new `nova-store/src/traces.rs` built on the existing `sqlite.rs` helper.

**Spec:** `docs/features/17-run-records-and-replay-viewer.md`. This slice deliberately differs from it: no `TraceSink` in `turn.rs`, no `trace_events` table, no FFI `trace_start`/`trace_finish` (Rust records the whole turn itself), no OTLP, no Python viewer, no voice STT/TTS spans, no `BenchmarkInfo`, no Run Inspector screen. Those come later.

**Branch:** `run-traces` in the main checkout (no worktree).

## Global Constraints

- No new dependencies. No `serde_json` in `nova-ffi` for this: text fields are plain strings.
- `nova-policy` is not touched. Recording never changes what runs, asks or is refused, and never changes any event sent to the listener.
- A store write error never fails or delays a turn: log it through `host.trace` and move on.
- Every text column is cut to `text_cap` characters (char boundary safe; append `…` when cut). Kotlin passes `16_000` in debug builds, `300` in release.
- Never stored: hosted API keys or headers (the recorder only sees `LlmRequest`, which has none: keep it that way).
- Retention: after each insert, delete traces older than 7 days and all but the newest 200 (`ON DELETE CASCADE` removes their spans).
- Rust: in `core/`, `cargo fmt`, `cargo clippy --all-targets -- -D warnings`, `cargo test` pass before each review.
- Kotlin: `cd android && ./gradlew :app:assembleDebug` builds (regenerate UniFFI bindings the way the repo already does).
- Never commit `designs/`, `.env`, keys, model files, `*.aar`, `.avm.json`.
- Commit after each task; messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. **Turn unchanged:** the wrapped LLM/host/listener forward every call, every token and every event exactly as before (same order, same values). Test: `trace::tests::wrappers_forward_unchanged`.
2. **Store failure is harmless:** an unwritable store still lets the turn finish with the same events. Test: `trace::tests::store_error_does_not_break_turn` (in-memory store closed or a failing path).
3. **Cancelled turn:** a cancelled turn is saved with status `cancelled`, not `ok`. Test: `trace::tests::cancelled_status`.
4. **Caps and pruning:** text over `text_cap` is cut; 201 traces → 200; a trace 8 days old is deleted with its spans. Tests in `traces.rs`.

---

### Task 1: `nova-store/src/traces.rs`

**Files:**
- Create: `core/crates/nova-store/src/traces.rs` (tests inline, like `tasks.rs`)
- Modify: `core/crates/nova-store/src/lib.rs` (`mod traces; pub use traces::{TraceRecord, SpanRecord, TracesStore};`)

**Schema** (`SchemaSpec` version 1, `migrate: None`, a fresh identity hash string; follow `tasks.rs` for the `TableSpec` layout and `expected_columns`):

```sql
CREATE TABLE IF NOT EXISTS `traces` (
  `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
  `turn_id` INTEGER NOT NULL,
  `source` TEXT NOT NULL,          -- brain | local | voice | bubble | task
  `model` TEXT NOT NULL,
  `input` TEXT NOT NULL,
  `output` TEXT NOT NULL,          -- the reply text the user saw
  `status` TEXT NOT NULL,          -- ok | failed | cancelled
  `error` TEXT,
  `tainted` INTEGER NOT NULL,
  `started_at_ms` INTEGER NOT NULL,
  `duration_ms` INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS `spans` (
  `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
  `trace_id` INTEGER NOT NULL REFERENCES `traces`(`id`) ON DELETE CASCADE,
  `seq` INTEGER NOT NULL,
  `kind` TEXT NOT NULL,            -- llm | tool | screen | note
  `name` TEXT NOT NULL,
  `offset_ms` INTEGER NOT NULL,    -- ms since the trace started
  `duration_ms` INTEGER NOT NULL,
  `input` TEXT NOT NULL,
  `output` TEXT NOT NULL,
  `is_error` INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS `idx_spans_trace` ON `spans`(`trace_id`, `seq`);
```

If `sqlite.rs` runs one `create_sql` per table, put the index in the `spans` `create_sql` with `execute_batch` (it already uses `execute_batch`).

**Interfaces:**
```rust
pub struct TraceRecord { pub id: i64, pub turn_id: i64, pub source: String, pub model: String,
    pub input: String, pub output: String, pub status: String, pub error: Option<String>,
    pub tainted: bool, pub started_at_ms: i64, pub duration_ms: i64 }
pub struct SpanRecord { pub seq: i64, pub kind: String, pub name: String, pub offset_ms: i64,
    pub duration_ms: i64, pub input: String, pub output: String, pub is_error: bool }

impl TracesStore {
    pub fn open(path: impl AsRef<Path>, text_cap: usize) -> Result<Self, StoreError>;
    pub fn open_in_memory(text_cap: usize) -> Result<Self, StoreError>;
    /// One transaction: insert trace + spans, then prune (7 days by `started_at_ms`, newest 200). Returns the trace id.
    pub fn insert(&self, trace: &TraceRecord, spans: &[SpanRecord]) -> Result<i64, StoreError>; // trace.id ignored
    pub fn list(&self, limit: i64) -> Result<Vec<TraceRecord>, StoreError>;   // newest first
    pub fn spans(&self, trace_id: i64) -> Result<Vec<SpanRecord>, StoreError>; // by seq
    pub fn clear(&self) -> Result<(), StoreError>;
}
```
Prune uses the newest `started_at_ms` in the table as "now" (keeps tests deterministic, no clock).

- [ ] **Step 1: Failing tests:** `insert_and_read_back`, `cuts_long_text` (cap 10 → 10 chars incl. `…`, multibyte safe), `keeps_newest_200`, `drops_older_than_7_days_with_spans` (count rows in `spans` too), `clear_removes_all`.
- [ ] **Step 2: Implement** until they pass; fmt/clippy/test.
- [ ] **Step 3: Commit** `Store: traces.db for run traces`.

### Task 2: recorder in `nova-ffi`

**Files:**
- Create: `core/crates/nova-ffi/src/trace.rs` (tests inline)
- Modify: `core/crates/nova-ffi/src/lib.rs` (`mod trace;`, `TracesStore` UniFFI object, `run_turn` gets a new last parameter)

**Recorder** (`struct Recorder { start: Instant, spans: Mutex<Vec<SpanRecord>>, output: Mutex<String>, failed: Mutex<Option<String>>, tainted: AtomicBool }`):
- `TracingLlm<'a> { inner: &'a dyn nova_brain::turn::LlmEngine, rec: &'a Recorder }` implements `LlmEngine`. All methods forward. `generate` wraps the sink in a tee sink (forwards every chunk unchanged, also appends to a local `String`), times the call, pushes span `kind="llm"`, `name="llm#N"` (N from 1; #1 is the router pass), `input` = `system` (if any) + `"\n---\n"` + `user` + `"\ntools: "` + tool names joined by `,`, `output` = collected text, `is_error` = result is `Err` (put the `{err:?}` at the end of `output`).
- `TracingHost<'a> { inner: &'a dyn PhoneHost, rec: &'a Recorder }` implements `PhoneHost`. All methods forward. Plus:
  - `run_step` → span `kind="tool"`, `name=call.tool`, `input` = `ask=<require_confirm>` + one `k=v` line per arg (args sorted by key), `output` = `result.text`, `is_error` = `result.is_error`. Its duration includes the wait on the confirm card: that is intended.
  - `run_screen_task` → span `kind="screen"`, `name=app`, `input=goal`, `output` = result text or `"(none)"`, `is_error` from the result (true when `None`).
  - `trace(msg)` → forward, and push span `kind="note"`, `name="trace"`, `output=msg`, duration 0. (These are the existing route/model/tools lines.)
- `TracingListener { inner: Arc<dyn nova_brain::turn::TurnListener>, rec: Arc<Recorder> }`: forwards every event unchanged; `TextDelta` appends to `output`, `Failed` sets `failed`, `ReplyTainted` sets `tainted`.
- `Recorder::finish(self, turn_id, source, model, input, cancelled) -> (TraceRecord, Vec<SpanRecord>)`: status `cancelled` if the cancel flag is set, else `failed` if `failed` is set (error = message), else `ok`. `started_at_ms` from `SystemTime::now()` at recorder creation.

**FFI:**
- `#[derive(uniffi::Object)] pub struct TracesStore { inner: nova_store::TracesStore }` with constructors `open(path: String, text_cap: u32)` and `open_in_memory(text_cap: u32)`. No other methods are needed yet (viewing is `adb` + `sqlite3`).
- `TurnBrain::run_turn(..., handle: Arc<TurnHandle>, traces: Option<Arc<TracesStore>>)`. When `None`, behave exactly as today (no wrappers). When `Some`, wrap host, llm (both the hosted and slot branches) and listener; after `self.inner.run_turn` returns, `finish` and `insert`. Model name: `host.model_id()` for the slot branch, the hosted config's model for the hosted branch. Source: the `source` argument, lowercase. On insert error: `host.trace(format!("turn={turn_id} trace_store_err={e}"))`.

- [ ] **Step 1: Failing tests** with fake `LlmEngine`/`PhoneHost`/`TurnListener` (copy the fakes style from `nova-brain` turn tests, or drive `TurnBrain::run_turn` with an in-memory store): `wrappers_forward_unchanged`, `records_llm_tool_and_note_spans_in_order`, `cancelled_status`, `failed_status_keeps_message`, `store_error_does_not_break_turn`.
- [ ] **Step 2: Implement**; fmt/clippy/test.
- [ ] **Step 3: Commit** `FFI: record each turn into traces.db`.

### Task 3: Android wiring

**Files:**
- Modify: `android/app/src/main/java/com/prajanova/agent/app/AppGraph.kt`: open `TracesStore.open(app.getDatabasePath("traces.db").absolutePath, if (BuildConfig.DEBUG) 16_000u else 300u)` next to the other stores; pass it to `phoneBrain` and `unattendedBrain`.
- Modify: `android/app/src/main/java/com/prajanova/agent/core/PhoneBrain.kt`: constructor param `traces: TracesStore? = null`; pass it as the last argument of `rustBrain.runTurn(...)`.
- Regenerate UniFFI Kotlin bindings / native libs the way the repo already does.

- [ ] **Step 1:** Implement; `./gradlew :app:assembleDebug` builds.
- [ ] **Step 2: Commit** `Android: save run traces`.

### Task 4: Phone check (Claude, not agy)

- [ ] Install on the S22, check NovaAgent is in front, send "set a timer for 1 minute" in chat and one bubble request; tap Deny/Cancel only on any card.
- [ ] Pull and read:
  ```bash
  adb exec-out run-as com.prajanova.agent cat databases/traces.db > /private/tmp/claude-501/s/914864122787/scratchpad/traces.db
  sqlite3 …/traces.db "select id,source,model,status,duration_ms,substr(input,1,40) from traces order by id desc limit 5;"
  sqlite3 …/traces.db "select seq,kind,name,offset_ms,duration_ms,is_error from spans where trace_id=(select max(id) from traces) order by seq;"
  ```
  (WAL: if the newest trace is missing, also pull `traces.db-wal`.)
- [ ] Expect: `llm#1` (router), notes, `llm#2`, a `tool` span, status `ok` or `failed` matching what the screen showed.
