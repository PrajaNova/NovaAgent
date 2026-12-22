use std::path::Path;
use std::sync::Mutex;

use rusqlite::{params, Connection};

use crate::sqlite::{open_and_init, open_in_memory_and_init, SchemaSpec, StoreError, TableSpec};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NoteRecord {
    pub id: i64,
    pub text: String,
    pub created_at: i64,
}

const NOTES_SCHEMA: SchemaSpec = SchemaSpec {
    version: 1,
    identity_hash: "6bcca7b57c9f5368d797923b817ab79a",
    tables: &[TableSpec {
        name: "notes",
        create_sql: "CREATE TABLE IF NOT EXISTS `notes` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `text` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)",
        expected_columns: &[
            ("id", "INTEGER", 1, 1),
            ("text", "TEXT", 1, 0),
            ("createdAt", "INTEGER", 1, 0),
        ],
    }],
    migrate: None,
};

pub struct NotesStore {
    conn: Mutex<Connection>,
}

impl NotesStore {
    pub fn open(path: impl AsRef<Path>) -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_and_init(path.as_ref(), &NOTES_SCHEMA)?,
        })
    }

    pub fn open_in_memory() -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_in_memory_and_init(&NOTES_SCHEMA)?,
        })
    }

    pub fn insert(&self, text: &str, created_at: i64) -> Result<i64, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        conn.execute(
            "INSERT INTO notes (text, createdAt) VALUES (?1, ?2)",
            params![text, created_at],
        )?;
        Ok(conn.last_insert_rowid())
    }

    pub fn all(&self) -> Result<Vec<NoteRecord>, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let mut stmt =
            conn.prepare("SELECT id, text, createdAt FROM notes ORDER BY createdAt DESC, id DESC")?;
        let rows = stmt.query_map([], |row| {
            Ok(NoteRecord {
                id: row.get(0)?,
                text: row.get(1)?,
                created_at: row.get(2)?,
            })
        })?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    pub fn delete(&self, id: i64) -> Result<u64, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let changed = conn.execute("DELETE FROM notes WHERE id = ?1", params![id])?;
        Ok(changed as u64)
    }
}
