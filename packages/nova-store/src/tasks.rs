use std::path::Path;
use std::sync::Mutex;

use rusqlite::{params, Connection, OptionalExtension};

use crate::sqlite::{
    open_and_init, open_in_memory_and_init, verify_columns, SchemaSpec, StoreError, TableSpec,
};

/// One rule (owner design 2026-12-23, `docs/superpowers/specs/2026-12-23-scheduled-rules-design.md`).
/// An empty string means "not set". Rows from schema v2 read as timed `agent` rules delivered as a notification.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TaskRecord {
    pub id: i64,
    pub request: String,
    pub time: String,
    pub days: String,
    pub enabled: bool,
    /// "time" or "message".
    pub trigger: String,
    pub contact: String,
    pub app: String,
    pub window_from: String,
    pub window_to: String,
    /// "agent", "send_text" or "write_reply".
    pub action: String,
    pub text: String,
    pub note: String,
    /// "notify" or a contact name.
    pub deliver: String,
    /// "auto" or "ask_me".
    pub mode: String,
    pub last_run_ms: i64,
    pub last_result: String,
    /// The rule's own name, shown instead of its description when set (v5).
    pub name: String,
}

impl Default for TaskRecord {
    fn default() -> Self {
        Self {
            id: 0,
            request: String::new(),
            time: String::new(),
            days: String::new(),
            enabled: true,
            trigger: "time".into(),
            contact: String::new(),
            app: String::new(),
            window_from: String::new(),
            window_to: String::new(),
            action: "agent".into(),
            text: String::new(),
            note: String::new(),
            deliver: "notify".into(),
            mode: "auto".into(),
            last_run_ms: 0,
            last_result: String::new(),
            name: String::new(),
        }
    }
}

const TASKS_V1_TABLE: TableSpec = TableSpec {
    name: "tasks",
    create_sql: "",
    expected_columns: &[
        ("id", "INTEGER", 1, 1),
        ("request", "TEXT", 1, 0),
        ("time", "TEXT", 1, 0),
        ("days", "TEXT", 1, 0),
    ],
};

const TASKS_V2_TABLE: TableSpec = TableSpec {
    name: "tasks",
    create_sql: "",
    expected_columns: &[
        ("id", "INTEGER", 1, 1),
        ("request", "TEXT", 1, 0),
        ("time", "TEXT", 1, 0),
        ("days", "TEXT", 1, 0),
        ("enabled", "INTEGER", 1, 0),
    ],
};

/// Columns added in v3, as `ALTER TABLE ADD COLUMN` writes them, so a fresh table and a migrated one read the same.
const V3_COLUMNS: &[&str] = &[
    "`trigger` TEXT NOT NULL DEFAULT 'time'",
    "`contact` TEXT NOT NULL DEFAULT ''",
    "`app` TEXT NOT NULL DEFAULT ''",
    "`window_from` TEXT NOT NULL DEFAULT ''",
    "`window_to` TEXT NOT NULL DEFAULT ''",
    "`action` TEXT NOT NULL DEFAULT 'agent'",
    "`text` TEXT NOT NULL DEFAULT ''",
    "`note` TEXT NOT NULL DEFAULT ''",
    "`deliver` TEXT NOT NULL DEFAULT 'notify'",
    "`mode` TEXT NOT NULL DEFAULT 'auto'",
    "`last_run_ms` INTEGER NOT NULL DEFAULT 0",
    "`last_result` TEXT NOT NULL DEFAULT ''",
];

/// One past run of a rule, for its history (newest last; the last [`MAX_RUNS`] per rule are kept).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RunRecord {
    pub id: i64,
    pub task_id: i64,
    pub at_ms: i64,
    /// "sent", "notified", "waiting for your tap" or "failed: <why>".
    pub result: String,
    /// What was sent or shown, or why it failed.
    pub text: String,
}

pub const MAX_RUNS: i64 = 30;

const RUNS_CREATE_SQL: &str = "CREATE TABLE IF NOT EXISTS `rule_runs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `task_id` INTEGER NOT NULL, `at_ms` INTEGER NOT NULL, `result` TEXT NOT NULL, `text` TEXT NOT NULL)";

const TASKS_V3_TABLE: TableSpec = TableSpec {
    name: "tasks",
    create_sql: "",
    expected_columns: TASKS_V3_COLUMNS,
};

/// The column added in v5.
const V5_COLUMN: &str = "`name` TEXT NOT NULL DEFAULT ''";

const TASKS_COLUMNS: &[(&str, &str, i32, i32)] = &[
    ("id", "INTEGER", 1, 1),
    ("request", "TEXT", 1, 0),
    ("time", "TEXT", 1, 0),
    ("days", "TEXT", 1, 0),
    ("enabled", "INTEGER", 1, 0),
    ("trigger", "TEXT", 1, 0),
    ("contact", "TEXT", 1, 0),
    ("app", "TEXT", 1, 0),
    ("window_from", "TEXT", 1, 0),
    ("window_to", "TEXT", 1, 0),
    ("action", "TEXT", 1, 0),
    ("text", "TEXT", 1, 0),
    ("note", "TEXT", 1, 0),
    ("deliver", "TEXT", 1, 0),
    ("mode", "TEXT", 1, 0),
    ("last_run_ms", "INTEGER", 1, 0),
    ("last_result", "TEXT", 1, 0),
    ("name", "TEXT", 1, 0),
];

const TASKS_V3_COLUMNS: &[(&str, &str, i32, i32)] = &[
    ("id", "INTEGER", 1, 1),
    ("request", "TEXT", 1, 0),
    ("time", "TEXT", 1, 0),
    ("days", "TEXT", 1, 0),
    ("enabled", "INTEGER", 1, 0),
    ("trigger", "TEXT", 1, 0),
    ("contact", "TEXT", 1, 0),
    ("app", "TEXT", 1, 0),
    ("window_from", "TEXT", 1, 0),
    ("window_to", "TEXT", 1, 0),
    ("action", "TEXT", 1, 0),
    ("text", "TEXT", 1, 0),
    ("note", "TEXT", 1, 0),
    ("deliver", "TEXT", 1, 0),
    ("mode", "TEXT", 1, 0),
    ("last_run_ms", "INTEGER", 1, 0),
    ("last_result", "TEXT", 1, 0),
];

const TASKS_SCHEMA: SchemaSpec = SchemaSpec {
    version: 5,
    identity_hash: "b1c4e9a07d3f4e2a9c6b5d8e1f203a47",
    tables: &[TableSpec {
        name: "tasks",
        create_sql: "CREATE TABLE IF NOT EXISTS `tasks` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `request` TEXT NOT NULL, `time` TEXT NOT NULL, `days` TEXT NOT NULL, `enabled` INTEGER NOT NULL DEFAULT 1, `trigger` TEXT NOT NULL DEFAULT 'time', `contact` TEXT NOT NULL DEFAULT '', `app` TEXT NOT NULL DEFAULT '', `window_from` TEXT NOT NULL DEFAULT '', `window_to` TEXT NOT NULL DEFAULT '', `action` TEXT NOT NULL DEFAULT 'agent', `text` TEXT NOT NULL DEFAULT '', `note` TEXT NOT NULL DEFAULT '', `deliver` TEXT NOT NULL DEFAULT 'notify', `mode` TEXT NOT NULL DEFAULT 'auto', `last_run_ms` INTEGER NOT NULL DEFAULT 0, `last_result` TEXT NOT NULL DEFAULT '', `name` TEXT NOT NULL DEFAULT '')",
        expected_columns: TASKS_COLUMNS,
    },
    TableSpec {
        name: "rule_runs",
        create_sql: RUNS_CREATE_SQL,
        expected_columns: &[
            ("id", "INTEGER", 1, 1),
            ("task_id", "INTEGER", 1, 0),
            ("at_ms", "INTEGER", 1, 0),
            ("result", "TEXT", 1, 0),
            ("text", "TEXT", 1, 0),
        ],
    }],
    migrate: Some(migrate_tasks),
};

fn migrate_tasks(conn: &Connection, from_version: i32) -> Result<bool, StoreError> {
    match from_version {
        1 => verify_columns(conn, &TASKS_V1_TABLE)?,
        2 => verify_columns(conn, &TASKS_V2_TABLE)?,
        3 | 4 => verify_columns(conn, &TASKS_V3_TABLE)?,
        _ => return Ok(false),
    }
    let tx = conn.unchecked_transaction()?;
    if from_version == 1 {
        tx.execute_batch("ALTER TABLE tasks ADD COLUMN `enabled` INTEGER NOT NULL DEFAULT 1")?;
    }
    if from_version <= 2 {
        for col in V3_COLUMNS {
            tx.execute_batch(&format!("ALTER TABLE tasks ADD COLUMN {col}"))?;
        }
    }
    tx.execute_batch(RUNS_CREATE_SQL)?;
    tx.execute_batch(&format!("ALTER TABLE tasks ADD COLUMN {V5_COLUMN}"))?;
    tx.pragma_update(None, "user_version", 5)?;
    tx.commit()?;
    Ok(true)
}

const COLUMNS: &str = "id, request, time, days, enabled, `trigger`, contact, app, window_from, window_to, action, text, note, deliver, mode, last_run_ms, last_result, name";

pub struct TasksStore {
    conn: Mutex<Connection>,
}

impl TasksStore {
    pub fn open(path: impl AsRef<Path>) -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_and_init(path.as_ref(), &TASKS_SCHEMA)?,
        })
    }

    pub fn open_in_memory() -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_in_memory_and_init(&TASKS_SCHEMA)?,
        })
    }

    fn lock(&self) -> Result<std::sync::MutexGuard<'_, Connection>, StoreError> {
        self.conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))
    }

    /// Saves [r] as a new rule; its `id`, `last_run_ms` and `last_result` are ignored.
    pub fn insert(&self, r: &TaskRecord) -> Result<i64, StoreError> {
        let conn = self.lock()?;
        conn.execute(
            "INSERT INTO tasks (request, time, days, enabled, `trigger`, contact, app, window_from, window_to, action, text, note, deliver, mode, name) \
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15)",
            params![
                r.request, r.time, r.days, i32::from(r.enabled), r.trigger, r.contact, r.app,
                r.window_from, r.window_to, r.action, r.text, r.note, r.deliver, r.mode, r.name
            ],
        )?;
        Ok(conn.last_insert_rowid())
    }

    /// Replaces the rule with [r]'s id; `last_run_ms` and `last_result` are kept.
    pub fn update(&self, r: &TaskRecord) -> Result<(), StoreError> {
        let conn = self.lock()?;
        conn.execute(
            "UPDATE tasks SET request = ?1, time = ?2, days = ?3, enabled = ?4, `trigger` = ?5, contact = ?6, app = ?7, \
             window_from = ?8, window_to = ?9, action = ?10, text = ?11, note = ?12, deliver = ?13, mode = ?14, name = ?15 WHERE id = ?16",
            params![
                r.request, r.time, r.days, i32::from(r.enabled), r.trigger, r.contact, r.app,
                r.window_from, r.window_to, r.action, r.text, r.note, r.deliver, r.mode, r.name, r.id
            ],
        )?;
        Ok(())
    }

    /// Saves a run as the rule's last run and in its history, keeping the last [`MAX_RUNS`].
    pub fn record_run(
        &self,
        id: i64,
        at_ms: i64,
        result: &str,
        text: &str,
    ) -> Result<(), StoreError> {
        let conn = self.lock()?;
        let tx = conn.unchecked_transaction()?;
        tx.execute(
            "UPDATE tasks SET last_run_ms = ?1, last_result = ?2 WHERE id = ?3",
            params![at_ms, result, id],
        )?;
        tx.execute(
            "INSERT INTO rule_runs (task_id, at_ms, result, text) VALUES (?1, ?2, ?3, ?4)",
            params![id, at_ms, result, text],
        )?;
        tx.execute(
            "DELETE FROM rule_runs WHERE task_id = ?1 AND id NOT IN \
             (SELECT id FROM rule_runs WHERE task_id = ?1 ORDER BY id DESC LIMIT ?2)",
            params![id, MAX_RUNS],
        )?;
        tx.commit()?;
        Ok(())
    }

    /// The rule's past runs, oldest first.
    pub fn runs(&self, task_id: i64) -> Result<Vec<RunRecord>, StoreError> {
        let conn = self.lock()?;
        let mut stmt = conn.prepare(
            "SELECT id, task_id, at_ms, result, text FROM rule_runs WHERE task_id = ?1 ORDER BY id",
        )?;
        let rows = stmt.query_map(params![task_id], |r| {
            Ok(RunRecord {
                id: r.get(0)?,
                task_id: r.get(1)?,
                at_ms: r.get(2)?,
                result: r.get(3)?,
                text: r.get(4)?,
            })
        })?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    pub fn all(&self) -> Result<Vec<TaskRecord>, StoreError> {
        let conn = self.lock()?;
        let mut stmt = conn.prepare(&format!("SELECT {COLUMNS} FROM tasks ORDER BY time, id"))?;
        let rows = stmt.query_map([], row_to_task)?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    pub fn get(&self, id: i64) -> Result<Option<TaskRecord>, StoreError> {
        let conn = self.lock()?;
        conn.query_row(
            &format!("SELECT {COLUMNS} FROM tasks WHERE id = ?1"),
            params![id],
            row_to_task,
        )
        .optional()
        .map_err(StoreError::from)
    }

    pub fn delete(&self, id: i64) -> Result<u64, StoreError> {
        let conn = self.lock()?;
        // One transaction, so a failure can't leave a rule without its history or a history without its rule.
        let tx = conn.unchecked_transaction()?;
        tx.execute("DELETE FROM rule_runs WHERE task_id = ?1", params![id])?;
        let changed = tx.execute("DELETE FROM tasks WHERE id = ?1", params![id])?;
        tx.commit()?;
        Ok(changed as u64)
    }

    pub fn set_enabled(&self, id: i64, enabled: bool) -> Result<(), StoreError> {
        let conn = self.lock()?;
        conn.execute(
            "UPDATE tasks SET enabled = ?1 WHERE id = ?2",
            params![i32::from(enabled), id],
        )?;
        Ok(())
    }
}

fn row_to_task(row: &rusqlite::Row<'_>) -> rusqlite::Result<TaskRecord> {
    Ok(TaskRecord {
        id: row.get(0)?,
        request: row.get(1)?,
        time: row.get(2)?,
        days: row.get(3)?,
        enabled: row.get::<_, i32>(4)? != 0,
        trigger: row.get(5)?,
        contact: row.get(6)?,
        app: row.get(7)?,
        window_from: row.get(8)?,
        window_to: row.get(9)?,
        action: row.get(10)?,
        text: row.get(11)?,
        note: row.get(12)?,
        deliver: row.get(13)?,
        mode: row.get(14)?,
        last_run_ms: row.get(15)?,
        last_result: row.get(16)?,
        name: row.get(17)?,
    })
}
