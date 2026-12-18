use std::fmt;
use std::path::Path;
use std::sync::Mutex;

use rusqlite::{Connection, OpenFlags};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum StoreError {
    Sqlite(String),
    UnsupportedVersion { expected: i32, actual: i32 },
    SchemaMismatch { expected: String, actual: String },
}

impl fmt::Display for StoreError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Sqlite(msg) => write!(f, "sqlite error: {msg}"),
            Self::UnsupportedVersion { expected, actual } => {
                write!(
                    f,
                    "unsupported database user_version {actual}, expected {expected}"
                )
            }
            Self::SchemaMismatch { expected, actual } => {
                write!(
                    f,
                    "database schema mismatch: expected {expected}, got {actual}"
                )
            }
        }
    }
}

impl std::error::Error for StoreError {}

impl From<rusqlite::Error> for StoreError {
    fn from(err: rusqlite::Error) -> Self {
        Self::Sqlite(err.to_string())
    }
}

pub(crate) struct TableSpec {
    pub name: &'static str,
    pub create_sql: &'static str,
    pub expected_columns: &'static [(&'static str, &'static str, i32, i32)],
}

pub(crate) type MigrateFn = fn(&Connection, i32) -> Result<bool, StoreError>;

pub(crate) struct SchemaSpec {
    pub version: i32,
    pub identity_hash: &'static str,
    pub tables: &'static [TableSpec],
    pub migrate: Option<MigrateFn>,
}

const CREATE_ROOM_MASTER_SQL: &str =
    "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)";

pub(crate) fn open_and_init(
    path: &Path,
    spec: &SchemaSpec,
) -> Result<Mutex<Connection>, StoreError> {
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)
                .map_err(|e| StoreError::Sqlite(format!("create parent dir: {e}")))?;
        }
    }
    let flags = OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_CREATE;
    let conn = Connection::open_with_flags(path, flags)?;
    conn.busy_timeout(std::time::Duration::from_secs(5))?;
    ensure_schema(&conn, spec)?;
    configure_connection(&conn)?;
    Ok(Mutex::new(conn))
}

pub(crate) fn open_in_memory_and_init(spec: &SchemaSpec) -> Result<Mutex<Connection>, StoreError> {
    let conn = Connection::open_in_memory()?;
    conn.pragma_update(None, "foreign_keys", "ON")?;
    ensure_schema(&conn, spec)?;
    Ok(Mutex::new(conn))
}

fn configure_connection(conn: &Connection) -> Result<(), StoreError> {
    // Room opens databases in WAL mode on Android.
    conn.pragma_update(None, "journal_mode", "WAL")?;
    conn.pragma_update(None, "foreign_keys", "ON")?;
    Ok(())
}

fn ensure_schema(conn: &Connection, spec: &SchemaSpec) -> Result<(), StoreError> {
    let user_version: i32 = conn.pragma_query_value(None, "user_version", |row| row.get(0))?;
    let table_count: i64 = conn.query_row(
        "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'",
        [],
        |row| row.get(0),
    )?;

    if user_version == 0 && table_count == 0 {
        let tx = conn.unchecked_transaction()?;
        for table in spec.tables {
            tx.execute_batch(table.create_sql)?;
        }
        tx.execute_batch(CREATE_ROOM_MASTER_SQL)?;
        tx.execute(
            "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, ?1)",
            [spec.identity_hash],
        )?;
        tx.pragma_update(None, "user_version", spec.version)?;
        tx.commit()?;
        return Ok(());
    }

    if user_version != spec.version {
        let migrated = match spec.migrate {
            Some(migrate_fn) => migrate_fn(conn, user_version)?,
            None => false,
        };
        if !migrated {
            return Err(StoreError::UnsupportedVersion {
                expected: spec.version,
                actual: user_version,
            });
        }
    }

    for table in spec.tables {
        verify_columns(conn, table)?;
    }
    Ok(())
}

pub(crate) fn verify_columns(conn: &Connection, table: &TableSpec) -> Result<(), StoreError> {
    let pragma = format!("PRAGMA table_info(`{}`)", table.name);
    let mut stmt = conn.prepare(&pragma)?;
    let actual: Vec<(String, String, i32, i32)> = stmt
        .query_map([], |row| {
            Ok((
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, i32>(3)?,
                row.get::<_, i32>(5)?,
            ))
        })?
        .collect::<Result<Vec<_>, _>>()?;

    if actual.is_empty() {
        return Err(StoreError::SchemaMismatch {
            expected: format!("table `{}`", table.name),
            actual: "missing table".to_string(),
        });
    }

    let expected: Vec<(&str, &str, i32, i32)> = table.expected_columns.to_vec();
    let actual_refs: Vec<(&str, &str, i32, i32)> = actual
        .iter()
        .map(|(n, t, nn, pk)| (n.as_str(), t.as_str(), *nn, *pk))
        .collect();

    if actual_refs != expected {
        return Err(StoreError::SchemaMismatch {
            expected: format!("{expected:?}"),
            actual: format!("{actual_refs:?}"),
        });
    }

    Ok(())
}
