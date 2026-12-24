use std::path::Path;
use std::sync::Mutex;

use rusqlite::{params, Connection};

use crate::sqlite::{open_and_init, open_in_memory_and_init, SchemaSpec, StoreError, TableSpec};

const MAX_TRACES: i64 = 200;
const MAX_AGE_MS: i64 = 7 * 24 * 60 * 60 * 1000;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TraceRecord {
    pub id: i64,
    pub turn_id: i64,
    pub source: String,
    pub model: String,
    pub input: String,
    pub output: String,
    pub status: String,
    pub error: Option<String>,
    pub tainted: bool,
    pub started_at_ms: i64,
    pub duration_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SpanRecord {
    pub seq: i64,
    pub kind: String,
    pub name: String,
    pub offset_ms: i64,
    pub duration_ms: i64,
    pub input: String,
    pub output: String,
    pub is_error: bool,
    /// A tool's own words for what it did ("Torch on"), for the Activity list (v2).
    pub step: Option<String>,
}

const TRACES_SCHEMA: SchemaSpec = SchemaSpec {
    version: 2,
    identity_hash: "9f3a1c7e4b2d8056a1e3c5f7b9d20468",
    tables: &[
        TableSpec {
            name: "traces",
            create_sql: "CREATE TABLE IF NOT EXISTS `traces` (\
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, \
                `turn_id` INTEGER NOT NULL, \
                `source` TEXT NOT NULL, \
                `model` TEXT NOT NULL, \
                `input` TEXT NOT NULL, \
                `output` TEXT NOT NULL, \
                `status` TEXT NOT NULL, \
                `error` TEXT, \
                `tainted` INTEGER NOT NULL, \
                `started_at_ms` INTEGER NOT NULL, \
                `duration_ms` INTEGER NOT NULL\
            )",
            expected_columns: &[
                ("id", "INTEGER", 1, 1),
                ("turn_id", "INTEGER", 1, 0),
                ("source", "TEXT", 1, 0),
                ("model", "TEXT", 1, 0),
                ("input", "TEXT", 1, 0),
                ("output", "TEXT", 1, 0),
                ("status", "TEXT", 1, 0),
                ("error", "TEXT", 0, 0),
                ("tainted", "INTEGER", 1, 0),
                ("started_at_ms", "INTEGER", 1, 0),
                ("duration_ms", "INTEGER", 1, 0),
            ],
        },
        TableSpec {
            name: "spans",
            create_sql: "CREATE TABLE IF NOT EXISTS `spans` (\
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, \
                `trace_id` INTEGER NOT NULL REFERENCES `traces`(`id`) ON DELETE CASCADE, \
                `seq` INTEGER NOT NULL, \
                `kind` TEXT NOT NULL, \
                `name` TEXT NOT NULL, \
                `offset_ms` INTEGER NOT NULL, \
                `duration_ms` INTEGER NOT NULL, \
                `input` TEXT NOT NULL, \
                `output` TEXT NOT NULL, \
                `is_error` INTEGER NOT NULL, \
                `step` TEXT\
            );\
            CREATE INDEX IF NOT EXISTS `idx_spans_trace` ON `spans`(`trace_id`, `seq`);",
            expected_columns: &[
                ("id", "INTEGER", 1, 1),
                ("trace_id", "INTEGER", 1, 0),
                ("seq", "INTEGER", 1, 0),
                ("kind", "TEXT", 1, 0),
                ("name", "TEXT", 1, 0),
                ("offset_ms", "INTEGER", 1, 0),
                ("duration_ms", "INTEGER", 1, 0),
                ("input", "TEXT", 1, 0),
                ("output", "TEXT", 1, 0),
                ("is_error", "INTEGER", 1, 0),
                ("step", "TEXT", 0, 0),
            ],
        },
    ],
    migrate: Some(migrate_traces),
};

fn migrate_traces(conn: &Connection, from_version: i32) -> Result<bool, StoreError> {
    if from_version != 1 {
        return Ok(false);
    }
    let tx = conn.unchecked_transaction()?;
    tx.execute_batch("ALTER TABLE spans ADD COLUMN `step` TEXT")?;
    tx.pragma_update(None, "user_version", 2)?;
    tx.commit()?;
    Ok(true)
}

pub struct TracesStore {
    conn: Mutex<Connection>,
    text_cap: usize,
}

impl TracesStore {
    pub fn open(path: impl AsRef<Path>, text_cap: usize) -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_and_init(path.as_ref(), &TRACES_SCHEMA)?,
            text_cap,
        })
    }

    pub fn open_in_memory(text_cap: usize) -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_in_memory_and_init(&TRACES_SCHEMA)?,
            text_cap,
        })
    }

    /// One transaction: insert trace + spans, then prune (7 days by `started_at_ms`, newest 200). Returns the trace id.
    pub fn insert(&self, trace: &TraceRecord, spans: &[SpanRecord]) -> Result<i64, StoreError> {
        let mut conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let tx = conn.transaction()?;
        let cap = self.text_cap;
        tx.execute(
            "INSERT INTO traces (turn_id, source, model, input, output, status, error, tainted, started_at_ms, duration_ms) \
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
            params![
                trace.turn_id,
                cap_text(&trace.source, cap),
                cap_text(&trace.model, cap),
                cap_text(&trace.input, cap),
                cap_text(&trace.output, cap),
                cap_text(&trace.status, cap),
                trace.error.as_deref().map(|s| cap_text(s, cap)),
                i32::from(trace.tainted),
                trace.started_at_ms,
                trace.duration_ms,
            ],
        )?;
        let trace_id = tx.last_insert_rowid();
        {
            let mut stmt = tx.prepare(
                "INSERT INTO spans (trace_id, seq, kind, name, offset_ms, duration_ms, input, output, is_error, step) \
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
            )?;
            for span in spans {
                stmt.execute(params![
                    trace_id,
                    span.seq,
                    cap_text(&span.kind, cap),
                    cap_text(&span.name, cap),
                    span.offset_ms,
                    span.duration_ms,
                    cap_text(&span.input, cap),
                    cap_text(&span.output, cap),
                    i32::from(span.is_error),
                    span.step.as_deref().map(|s| cap_text(s, cap)),
                ])?;
            }
        }
        let newest: i64 =
            tx.query_row("SELECT MAX(started_at_ms) FROM traces", [], |r| r.get(0))?;
        tx.execute(
            "DELETE FROM traces WHERE started_at_ms < ?1",
            params![newest.saturating_sub(MAX_AGE_MS)],
        )?;
        tx.execute(
            "DELETE FROM traces WHERE id NOT IN (\
                SELECT id FROM traces ORDER BY started_at_ms DESC, id DESC LIMIT ?1\
            )",
            params![MAX_TRACES],
        )?;
        tx.commit()?;
        Ok(trace_id)
    }

    pub fn list(&self, limit: i64) -> Result<Vec<TraceRecord>, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let mut stmt = conn.prepare(
            "SELECT id, turn_id, source, model, input, output, status, error, tainted, started_at_ms, duration_ms \
             FROM traces ORDER BY started_at_ms DESC, id DESC LIMIT ?1",
        )?;
        let rows = stmt.query_map(params![limit], |row| {
            Ok(TraceRecord {
                id: row.get(0)?,
                turn_id: row.get(1)?,
                source: row.get(2)?,
                model: row.get(3)?,
                input: row.get(4)?,
                output: row.get(5)?,
                status: row.get(6)?,
                error: row.get(7)?,
                tainted: row.get::<_, i32>(8)? != 0,
                started_at_ms: row.get(9)?,
                duration_ms: row.get(10)?,
            })
        })?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    pub fn spans(&self, trace_id: i64) -> Result<Vec<SpanRecord>, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let mut stmt = conn.prepare(
            "SELECT seq, kind, name, offset_ms, duration_ms, input, output, is_error, step \
             FROM spans WHERE trace_id = ?1 ORDER BY seq ASC",
        )?;
        let rows = stmt.query_map(params![trace_id], |row| {
            Ok(SpanRecord {
                seq: row.get(0)?,
                kind: row.get(1)?,
                name: row.get(2)?,
                offset_ms: row.get(3)?,
                duration_ms: row.get(4)?,
                input: row.get(5)?,
                output: row.get(6)?,
                is_error: row.get::<_, i32>(7)? != 0,
                step: row.get(8)?,
            })
        })?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    pub fn clear(&self) -> Result<(), StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        conn.execute("DELETE FROM traces", [])?;
        Ok(())
    }
}

fn cap_text(s: &str, cap: usize) -> String {
    if s.len() <= cap || s.chars().count() <= cap {
        return s.to_string();
    }
    if cap == 0 {
        return String::new();
    }
    let mut out: String = s.chars().take(cap - 1).collect();
    out.push('…');
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    const DAY_MS: i64 = 24 * 60 * 60 * 1000;

    fn sample_trace(turn_id: i64, started_at_ms: i64) -> TraceRecord {
        TraceRecord {
            id: 999, // ignored on insert
            turn_id,
            source: "brain".to_string(),
            model: "qwen3_1_7b".to_string(),
            input: format!("input {turn_id}"),
            output: format!("output {turn_id}"),
            status: "ok".to_string(),
            error: None,
            tainted: false,
            started_at_ms,
            duration_ms: 42,
        }
    }

    fn sample_span(seq: i64, name: &str) -> SpanRecord {
        SpanRecord {
            seq,
            kind: "tool".to_string(),
            name: name.to_string(),
            offset_ms: seq * 10,
            duration_ms: 5,
            input: format!("in {seq}"),
            output: format!("out {seq}"),
            is_error: false,
            step: Some(format!("step {seq}")),
        }
    }

    fn span_row_count(store: &TracesStore) -> i64 {
        let conn = store.conn.lock().expect("lock");
        conn.query_row("SELECT count(*) FROM spans", [], |r| r.get(0))
            .expect("count spans")
    }

    #[test]
    fn insert_and_read_back() {
        let store = TracesStore::open_in_memory(16_000).expect("open");
        let mut t1 = sample_trace(1, 1_000);
        t1.tainted = true;
        t1.error = Some("boom".to_string());
        let id1 = store
            .insert(&t1, &[sample_span(0, "llm#1"), sample_span(1, "set_timer")])
            .expect("insert 1");

        let t2 = sample_trace(2, 2_000);
        let id2 = store
            .insert(&t2, &[sample_span(0, "llm#1")])
            .expect("insert 2");

        assert_ne!(id1, id2);
        let traces = store.list(10).expect("list");
        assert_eq!(traces.len(), 2);
        // Newest first.
        assert_eq!(traces[0].id, id2);
        assert_eq!(traces[0].turn_id, 2);
        assert_eq!(traces[0].error, None);
        assert!(!traces[0].tainted);

        assert_eq!(traces[1].id, id1);
        assert_eq!(traces[1].turn_id, 1);
        assert_eq!(traces[1].source, "brain");
        assert_eq!(traces[1].model, "qwen3_1_7b");
        assert_eq!(traces[1].input, "input 1");
        assert_eq!(traces[1].output, "output 1");
        assert_eq!(traces[1].status, "ok");
        assert_eq!(traces[1].error.as_deref(), Some("boom"));
        assert!(traces[1].tainted);
        assert_eq!(traces[1].started_at_ms, 1_000);
        assert_eq!(traces[1].duration_ms, 42);

        let limited = store.list(1).expect("list limit 1");
        assert_eq!(limited.len(), 1);
        assert_eq!(limited[0].id, id2);

        let spans1 = store.spans(id1).expect("spans 1");
        assert_eq!(
            spans1,
            vec![sample_span(0, "llm#1"), sample_span(1, "set_timer")]
        );
        let spans2 = store.spans(id2).expect("spans 2");
        assert_eq!(spans2, vec![sample_span(0, "llm#1")]);
    }

    #[test]
    fn cuts_long_text() {
        let store = TracesStore::open_in_memory(10).expect("open");
        let trace = TraceRecord {
            id: 0,
            turn_id: 1,
            source: "brain".to_string(),
            model: "abcdefghijk".to_string(), // 11 ascii chars
            input: "ééééééééééé".to_string(), // 11 multibyte chars
            output: "1234567890".to_string(), // exactly 10 chars
            status: "ok".to_string(),
            error: Some("😀😀😀😀😀😀😀😀😀😀😀".to_string()), // 11 4-byte chars
            tainted: false,
            started_at_ms: 1_000,
            duration_ms: 1,
        };
        let span = SpanRecord {
            seq: 0,
            kind: "llm".to_string(),
            name: "very_long_span_name".to_string(),
            offset_ms: 0,
            duration_ms: 1,
            input: "abcdefghijklm".to_string(),
            output: "αβγδεζηθικλ".to_string(),
            is_error: false,
            step: None,
        };
        let id = store.insert(&trace, &[span]).expect("insert");
        let got = &store.list(1).expect("list")[0];
        assert_eq!(got.model, "abcdefghi…");
        assert_eq!(got.model.chars().count(), 10);
        assert_eq!(got.input, "ééééééééé…");
        assert_eq!(got.input.chars().count(), 10);
        assert_eq!(got.output, "1234567890");
        assert_eq!(got.error.as_deref(), Some("😀😀😀😀😀😀😀😀😀…"));
        assert_eq!(got.error.as_deref().unwrap().chars().count(), 10);

        let got_span = &store.spans(id).expect("spans")[0];
        assert_eq!(got_span.name, "very_long…");
        assert_eq!(got_span.input, "abcdefghi…");
        assert_eq!(got_span.output, "αβγδεζηθι…");
    }

    #[test]
    fn keeps_newest_200() {
        let store = TracesStore::open_in_memory(100).expect("open");
        for i in 1..=205 {
            store
                .insert(&sample_trace(i, 1_000 + i), &[sample_span(0, "llm#1")])
                .expect("insert");
        }
        let traces = store.list(300).expect("list");
        assert_eq!(traces.len(), 200);
        assert_eq!(traces[0].turn_id, 205);
        assert_eq!(traces[199].turn_id, 6);
        assert_eq!(span_row_count(&store), 200);
    }

    #[test]
    fn drops_older_than_7_days_with_spans() {
        let store = TracesStore::open_in_memory(100).expect("open");
        let base = 100 * DAY_MS;
        let old_id = store
            .insert(
                &sample_trace(1, base),
                &[sample_span(0, "llm#1"), sample_span(1, "tool")],
            )
            .expect("insert old");
        let kept_id = store
            .insert(&sample_trace(2, base + DAY_MS), &[sample_span(0, "llm#1")])
            .expect("insert 7d boundary");
        let newest_id = store
            .insert(
                &sample_trace(3, base + 8 * DAY_MS),
                &[sample_span(0, "llm#1")],
            )
            .expect("insert newest");

        let traces = store.list(10).expect("list");
        let ids: Vec<i64> = traces.iter().map(|t| t.id).collect();
        assert_eq!(ids, vec![newest_id, kept_id]);
        assert!(store.spans(old_id).expect("old spans").is_empty());
        assert_eq!(store.spans(kept_id).expect("kept spans").len(), 1);
        assert_eq!(store.spans(newest_id).expect("newest spans").len(), 1);
        assert_eq!(span_row_count(&store), 2);
    }

    #[test]
    fn clear_removes_all() {
        let store = TracesStore::open_in_memory(100).expect("open");
        store
            .insert(&sample_trace(1, 1_000), &[sample_span(0, "llm#1")])
            .expect("insert");
        store.clear().expect("clear");
        assert!(store.list(10).expect("list").is_empty());
        assert_eq!(span_row_count(&store), 0);
    }
}
