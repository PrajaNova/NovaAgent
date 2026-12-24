use std::path::Path;
use std::sync::Mutex;

use rusqlite::{params, Connection};

use crate::sqlite::{open_and_init, open_in_memory_and_init, SchemaSpec, StoreError, TableSpec};

/// One saved ✓✓ "always allow" entry. The store only keeps rows; which calls may be saved and what
/// a saved row allows is decided in `nova-policy` (`allow_entry`, `decide_call`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AllowRecord {
    pub key: String,
    pub tool: String,
    pub target: String,
    pub label: String,
    pub created_at: i64,
}

const ALLOW_SCHEMA: SchemaSpec = SchemaSpec {
    version: 1,
    identity_hash: "3f0d6c2a9b1e4d7f8a5c0e2b6d9f1a37",
    tables: &[TableSpec {
        name: "allow_list",
        create_sql: "CREATE TABLE IF NOT EXISTS `allow_list` (`key` TEXT NOT NULL, `tool` TEXT NOT NULL, `target` TEXT NOT NULL, `label` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`key`))",
        expected_columns: &[
            ("key", "TEXT", 1, 1),
            ("tool", "TEXT", 1, 0),
            ("target", "TEXT", 1, 0),
            ("label", "TEXT", 1, 0),
            ("createdAt", "INTEGER", 1, 0),
        ],
    }],
    migrate: None,
};

pub struct AllowListStore {
    conn: Mutex<Connection>,
}

impl AllowListStore {
    pub fn open(path: impl AsRef<Path>) -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_and_init(path.as_ref(), &ALLOW_SCHEMA)?,
        })
    }

    pub fn open_in_memory() -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_in_memory_and_init(&ALLOW_SCHEMA)?,
        })
    }

    fn lock(&self) -> Result<std::sync::MutexGuard<'_, Connection>, StoreError> {
        self.conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))
    }

    /// Adds or replaces the entry with `record.key` (saving it twice keeps one row).
    pub fn add(&self, record: &AllowRecord) -> Result<(), StoreError> {
        self.lock()?.execute(
            "INSERT INTO allow_list (`key`, `tool`, `target`, `label`, `createdAt`) VALUES (?1, ?2, ?3, ?4, ?5) \
             ON CONFLICT(`key`) DO UPDATE SET `tool` = excluded.`tool`, `target` = excluded.`target`, \
             `label` = excluded.`label`, `createdAt` = excluded.`createdAt`",
            params![record.key, record.tool, record.target, record.label, record.created_at],
        )?;
        Ok(())
    }

    /// All entries, newest first.
    pub fn all(&self) -> Result<Vec<AllowRecord>, StoreError> {
        let conn = self.lock()?;
        let mut stmt = conn.prepare(
            "SELECT `key`, `tool`, `target`, `label`, `createdAt` FROM allow_list ORDER BY createdAt DESC, `key`",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(AllowRecord {
                key: row.get(0)?,
                tool: row.get(1)?,
                target: row.get(2)?,
                label: row.get(3)?,
                created_at: row.get(4)?,
            })
        })?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    /// Just the keys, for `TurnConfig::allow_list`.
    pub fn keys(&self) -> Result<Vec<String>, StoreError> {
        Ok(self.all()?.into_iter().map(|r| r.key).collect())
    }

    /// Removes the entry; returns how many rows went (0 or 1).
    pub fn remove(&self, key: &str) -> Result<u64, StoreError> {
        let n = self
            .lock()?
            .execute("DELETE FROM allow_list WHERE `key` = ?1", params![key])?;
        Ok(n as u64)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rec(key: &str, at: i64) -> AllowRecord {
        AllowRecord {
            key: key.to_string(),
            tool: "message".to_string(),
            target: "Mom".to_string(),
            label: "Message to Mom".to_string(),
            created_at: at,
        }
    }

    #[test]
    fn add_list_remove() {
        let s = AllowListStore::open_in_memory().unwrap();
        s.add(&rec("message|mom", 1)).unwrap();
        s.add(&rec("message|dad", 2)).unwrap();
        s.add(&rec("message|mom", 3)).unwrap();
        assert_eq!(s.keys().unwrap(), vec!["message|mom", "message|dad"]);
        assert_eq!(s.remove("message|mom").unwrap(), 1);
        assert_eq!(s.remove("message|mom").unwrap(), 0);
        assert_eq!(s.all().unwrap(), vec![rec("message|dad", 2)]);
    }

    #[test]
    fn persists_across_open() {
        let dir = std::env::temp_dir().join(format!("nova-allow-{}", std::process::id()));
        let path = dir.join("allow.db");
        let _ = std::fs::remove_file(&path);
        AllowListStore::open(&path)
            .unwrap()
            .add(&rec("toggle|wifi|on", 5))
            .unwrap();
        assert_eq!(
            AllowListStore::open(&path).unwrap().keys().unwrap(),
            vec!["toggle|wifi|on"]
        );
        let _ = std::fs::remove_dir_all(&dir);
    }
}
