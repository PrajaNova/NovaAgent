use std::path::Path;
use std::sync::{Mutex, MutexGuard};

use rusqlite::{params, Connection, OptionalExtension};

use crate::sqlite::{open_and_init, open_in_memory_and_init, SchemaSpec, StoreError, TableSpec};

/// A reminder NovaAgent set, kept so the Today widget can list it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReminderRecord {
    pub key: String,
    pub text: String,
    pub at_millis: i64,
}

const WIDGETS_SCHEMA: SchemaSpec = SchemaSpec {
    version: 1,
    identity_hash: "8f3c2a71d4e94b0c9a5e6d1f7b2c3e40",
    tables: &[
        TableSpec {
            name: "widgets",
            create_sql: "CREATE TABLE IF NOT EXISTS `widgets` (`appWidgetId` INTEGER PRIMARY KEY NOT NULL, `template` TEXT NOT NULL)",
            expected_columns: &[("appWidgetId", "INTEGER", 1, 1), ("template", "TEXT", 1, 0)],
        },
        TableSpec {
            name: "reminders",
            create_sql: "CREATE TABLE IF NOT EXISTS `reminders` (`key` TEXT PRIMARY KEY NOT NULL, `text` TEXT NOT NULL, `atMillis` INTEGER NOT NULL)",
            expected_columns: &[
                ("key", "TEXT", 1, 1),
                ("text", "TEXT", 1, 0),
                ("atMillis", "INTEGER", 1, 0),
            ],
        },
        TableSpec {
            name: "ticks",
            create_sql: "CREATE TABLE IF NOT EXISTS `ticks` (`key` TEXT PRIMARY KEY NOT NULL)",
            expected_columns: &[("key", "TEXT", 1, 1)],
        },
    ],
    migrate: None,
};

/// Home screen widgets: each placed widget's template, the reminders it lists and its ticks.
pub struct WidgetsStore {
    conn: Mutex<Connection>,
}

impl WidgetsStore {
    pub fn open(path: impl AsRef<Path>) -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_and_init(path.as_ref(), &WIDGETS_SCHEMA)?,
        })
    }

    pub fn open_in_memory() -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_in_memory_and_init(&WIDGETS_SCHEMA)?,
        })
    }

    fn lock(&self) -> Result<MutexGuard<'_, Connection>, StoreError> {
        self.conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))
    }

    pub fn set_template(&self, app_widget_id: i64, template: &str) -> Result<(), StoreError> {
        self.lock()?.execute(
            "INSERT OR REPLACE INTO widgets (appWidgetId, template) VALUES (?1, ?2)",
            params![app_widget_id, template],
        )?;
        Ok(())
    }

    pub fn template(&self, app_widget_id: i64) -> Result<Option<String>, StoreError> {
        self.lock()?
            .query_row(
                "SELECT template FROM widgets WHERE appWidgetId = ?1",
                params![app_widget_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(StoreError::from)
    }

    pub fn remove_widget(&self, app_widget_id: i64) -> Result<(), StoreError> {
        self.lock()?.execute(
            "DELETE FROM widgets WHERE appWidgetId = ?1",
            params![app_widget_id],
        )?;
        Ok(())
    }

    /// Saves a reminder; the same key replaces the earlier one.
    pub fn add_reminder(&self, key: &str, text: &str, at_millis: i64) -> Result<(), StoreError> {
        self.lock()?.execute(
            "INSERT OR REPLACE INTO reminders (key, text, atMillis) VALUES (?1, ?2, ?3)",
            params![key, text, at_millis],
        )?;
        Ok(())
    }

    /// Reminders with `from_millis <= at < to_millis`, soonest first.
    pub fn reminders_between(
        &self,
        from_millis: i64,
        to_millis: i64,
    ) -> Result<Vec<ReminderRecord>, StoreError> {
        let conn = self.lock()?;
        let mut stmt = conn.prepare(
            "SELECT key, text, atMillis FROM reminders WHERE atMillis >= ?1 AND atMillis < ?2 ORDER BY atMillis, key",
        )?;
        let rows = stmt.query_map(params![from_millis, to_millis], |row| {
            Ok(ReminderRecord {
                key: row.get(0)?,
                text: row.get(1)?,
                at_millis: row.get(2)?,
            })
        })?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    pub fn prune_reminders(&self, before_millis: i64) -> Result<(), StoreError> {
        self.lock()?.execute(
            "DELETE FROM reminders WHERE atMillis < ?1",
            params![before_millis],
        )?;
        Ok(())
    }

    /// Flips a tick and returns its new state.
    pub fn toggle_tick(&self, key: &str) -> Result<bool, StoreError> {
        let conn = self.lock()?;
        let removed = conn.execute("DELETE FROM ticks WHERE key = ?1", params![key])?;
        if removed > 0 {
            return Ok(false);
        }
        conn.execute("INSERT INTO ticks (key) VALUES (?1)", params![key])?;
        Ok(true)
    }

    pub fn ticks(&self) -> Result<Vec<String>, StoreError> {
        let conn = self.lock()?;
        let mut stmt = conn.prepare("SELECT key FROM ticks ORDER BY key")?;
        let rows = stmt.query_map([], |row| row.get(0))?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    /// Deletes every tick whose key does not end in `keep_suffix` (such as ":2026-12-24").
    pub fn prune_ticks(&self, keep_suffix: &str) -> Result<(), StoreError> {
        let conn = self.lock()?;
        let keys: Vec<String> = {
            let mut stmt = conn.prepare("SELECT key FROM ticks")?;
            let rows = stmt.query_map([], |row| row.get::<_, String>(0))?;
            rows.collect::<Result<Vec<_>, _>>()?
        };
        for key in keys.iter().filter(|k| !k.ends_with(keep_suffix)) {
            conn.execute("DELETE FROM ticks WHERE key = ?1", params![key])?;
        }
        Ok(())
    }
}
