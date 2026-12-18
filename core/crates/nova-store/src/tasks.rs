use std::path::Path;
use std::sync::Mutex;

use rusqlite::{params, Connection, OptionalExtension};

use crate::sqlite::{
    open_and_init, open_in_memory_and_init, verify_columns, SchemaSpec, StoreError, TableSpec,
};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TaskRecord {
    pub id: i64,
    pub request: String,
    pub time: String,
    pub days: String,
    pub enabled: bool,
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

const TASKS_SCHEMA: SchemaSpec = SchemaSpec {
    version: 2,
    identity_hash: "5204d4ced84f643136acb58c41d986b2",
    tables: &[TableSpec {
        name: "tasks",
        create_sql: "CREATE TABLE IF NOT EXISTS `tasks` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `request` TEXT NOT NULL, `time` TEXT NOT NULL, `days` TEXT NOT NULL, `enabled` INTEGER NOT NULL DEFAULT 1)",
        expected_columns: &[
            ("id", "INTEGER", 1, 1),
            ("request", "TEXT", 1, 0),
            ("time", "TEXT", 1, 0),
            ("days", "TEXT", 1, 0),
            ("enabled", "INTEGER", 1, 0),
        ],
    }],
    migrate: Some(migrate_tasks),
};

fn migrate_tasks(conn: &Connection, from_version: i32) -> Result<bool, StoreError> {
    if from_version != 1 {
        return Ok(false);
    }
    verify_columns(conn, &TASKS_V1_TABLE)?;
    let tx = conn.unchecked_transaction()?;
    tx.execute_batch("ALTER TABLE tasks ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1")?;
    tx.pragma_update(None, "user_version", 2)?;
    tx.commit()?;
    Ok(true)
}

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

    pub fn insert(
        &self,
        request: &str,
        time: &str,
        days: &str,
        enabled: bool,
    ) -> Result<i64, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        conn.execute(
            "INSERT INTO tasks (request, time, days, enabled) VALUES (?1, ?2, ?3, ?4)",
            params![request, time, days, i32::from(enabled)],
        )?;
        Ok(conn.last_insert_rowid())
    }

    pub fn update(
        &self,
        id: i64,
        request: &str,
        time: &str,
        days: &str,
        enabled: bool,
    ) -> Result<(), StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        conn.execute(
            "UPDATE tasks SET request = ?1, time = ?2, days = ?3, enabled = ?4 WHERE id = ?5",
            params![request, time, days, i32::from(enabled), id],
        )?;
        Ok(())
    }

    pub fn all(&self) -> Result<Vec<TaskRecord>, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let mut stmt =
            conn.prepare("SELECT id, request, time, days, enabled FROM tasks ORDER BY time, id")?;
        let rows = stmt.query_map([], row_to_task)?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    pub fn get(&self, id: i64) -> Result<Option<TaskRecord>, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        conn.query_row(
            "SELECT id, request, time, days, enabled FROM tasks WHERE id = ?1",
            params![id],
            row_to_task,
        )
        .optional()
        .map_err(StoreError::from)
    }

    pub fn delete(&self, id: i64) -> Result<u64, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let changed = conn.execute("DELETE FROM tasks WHERE id = ?1", params![id])?;
        Ok(changed as u64)
    }

    pub fn set_enabled(&self, id: i64, enabled: bool) -> Result<(), StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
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
    })
}
