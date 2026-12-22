use std::path::Path;
use std::sync::Mutex;

use rusqlite::{params, Connection};

use crate::sqlite::{open_and_init, open_in_memory_and_init, SchemaSpec, StoreError, TableSpec};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MemoryRecord {
    pub key: String,
    pub text: String,
    pub updated_at: i64,
}

const MEMORY_SCHEMA: SchemaSpec = SchemaSpec {
    version: 1,
    identity_hash: "b5e7134b7ef66bfdbc55d6379cde7e41",
    tables: &[TableSpec {
        name: "memories",
        create_sql: "CREATE TABLE IF NOT EXISTS `memories` (`key` TEXT NOT NULL, `text` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))",
        expected_columns: &[
            ("key", "TEXT", 1, 1),
            ("text", "TEXT", 1, 0),
            ("updatedAt", "INTEGER", 1, 0),
        ],
    }],
    migrate: None,
};

pub struct MemoryStore {
    conn: Mutex<Connection>,
}

impl MemoryStore {
    pub fn open(path: impl AsRef<Path>) -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_and_init(path.as_ref(), &MEMORY_SCHEMA)?,
        })
    }

    pub fn open_in_memory() -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_in_memory_and_init(&MEMORY_SCHEMA)?,
        })
    }

    pub fn save(&self, key: &str, text: &str, updated_at: i64) -> Result<(), StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        conn.execute(
            "INSERT INTO memories (`key`, `text`, `updatedAt`) VALUES (?1, ?2, ?3) \
             ON CONFLICT(`key`) DO UPDATE SET `text` = excluded.`text`, `updatedAt` = excluded.`updatedAt`",
            params![key, text, updated_at],
        )?;
        Ok(())
    }

    pub fn all(&self) -> Result<Vec<MemoryRecord>, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let mut stmt = conn.prepare(
            "SELECT `key`, `text`, `updatedAt` FROM memories ORDER BY updatedAt DESC, `key`",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(MemoryRecord {
                key: row.get(0)?,
                text: row.get(1)?,
                updated_at: row.get(2)?,
            })
        })?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    pub fn delete(&self, key: &str) -> Result<u64, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let changed = conn.execute("DELETE FROM memories WHERE `key` = ?1", params![key])?;
        Ok(changed as u64)
    }
}
