use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use nova_store::{MemoryRecord, MemoryStore, NoteRecord, NotesStore, StoreError};
use rusqlite::Connection;

static NEXT_ID: AtomicU64 = AtomicU64::new(1);

struct TempDir(PathBuf);

impl TempDir {
    fn new(name: &str) -> Self {
        let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "nova_store_test_{name}_{}_{id}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).expect("create temp dir");
        Self(dir)
    }

    fn path(&self, file: &str) -> PathBuf {
        self.0.join(file)
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn fixture_path(name: &str) -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("tests")
        .join("fixtures")
        .join(name)
}

fn copy_db_with_sidecars(src: &Path, dst: &Path) {
    fs::copy(src, dst).expect("copy db");
    for suffix in ["-wal", "-shm"] {
        let src_sidecar = PathBuf::from(format!("{}{}", src.display(), suffix));
        if src_sidecar.exists() {
            let dst_sidecar = PathBuf::from(format!("{}{}", dst.display(), suffix));
            fs::copy(&src_sidecar, &dst_sidecar).expect("copy sidecar");
        }
    }
}

fn schema_sql_rows(db_path: &Path) -> Vec<(String, String, String)> {
    let conn = Connection::open(db_path).expect("open sqlite");
    let mut stmt = conn
        .prepare(
            "SELECT type, name, COALESCE(sql, '') FROM sqlite_master \
             WHERE name IN ('notes', 'memories', 'room_master_table') \
             ORDER BY name",
        )
        .expect("prepare sqlite_master");
    stmt.query_map([], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))
        .expect("query sqlite_master")
        .map(|r| r.expect("row"))
        .collect()
}

#[test]
fn notes_fixture_reads_writes_and_preserves_room_metadata() {
    let dir = TempDir::new("notes_fixture");
    let db_path = dir.path("notes.db");
    copy_db_with_sidecars(&fixture_path("notes.db"), &db_path);

    let store = NotesStore::open(&db_path).expect("open notes fixture");
    let rows = store.all().expect("read notes");
    assert_eq!(
        rows,
        vec![
            NoteRecord {
                id: 3,
                text: "Renew passport".to_string(),
                created_at: 1_700_000_200_000,
            },
            NoteRecord {
                id: 2,
                text: "Call dentist".to_string(),
                created_at: 1_700_000_100_000,
            },
            NoteRecord {
                id: 1,
                text: "Buy milk".to_string(),
                created_at: 1_700_000_000_000,
            },
        ]
    );

    let new_id = store
        .insert("Pick up dry cleaning", 1_700_000_300_000)
        .expect("insert");
    assert_eq!(new_id, 4);
    assert_eq!(store.delete(2).expect("delete"), 1);
    assert_eq!(store.delete(999).expect("delete missing"), 0);

    let after = store.all().expect("re-read");
    assert_eq!(
        after.iter().map(|n| n.id).collect::<Vec<_>>(),
        vec![4, 3, 1]
    );

    drop(store);
    let conn = Connection::open(&db_path).expect("reopen");
    let hash: String = conn
        .query_row(
            "SELECT identity_hash FROM room_master_table WHERE id = 42",
            [],
            |r| r.get(0),
        )
        .expect("room_master_table");
    assert_eq!(hash, "6bcca7b57c9f5368d797923b817ab79a");
    let user_version: i32 = conn
        .pragma_query_value(None, "user_version", |r| r.get(0))
        .expect("user_version");
    assert_eq!(user_version, 1);
}

#[test]
fn notes_wal_fixture_reads_uncheckpointed_rows_and_writes() {
    let dir = TempDir::new("notes_wal_fixture");
    let db_path = dir.path("notes_wal.db");
    copy_db_with_sidecars(&fixture_path("notes_wal.db"), &db_path);

    let store = NotesStore::open(&db_path).expect("open wal notes fixture");
    let rows = store.all().expect("read wal notes");
    assert_eq!(
        rows,
        vec![
            NoteRecord {
                id: 3,
                text: "WAL note 2".to_string(),
                created_at: 1_700_000_200_000,
            },
            NoteRecord {
                id: 2,
                text: "WAL note 1".to_string(),
                created_at: 1_700_000_100_000,
            },
            NoteRecord {
                id: 1,
                text: "Checkpointed note".to_string(),
                created_at: 1_700_000_000_000,
            },
        ]
    );

    let id4 = store
        .insert("After WAL", 1_700_000_300_000)
        .expect("insert");
    assert_eq!(id4, 4);
    assert_eq!(store.all().expect("re-read").len(), 4);
}

#[test]
fn memory_fixture_reads_writes_and_preserves_room_metadata() {
    let dir = TempDir::new("memory_fixture");
    let db_path = dir.path("memory.db");
    copy_db_with_sidecars(&fixture_path("memory.db"), &db_path);

    let store = MemoryStore::open(&db_path).expect("open memory fixture");
    let rows = store.all().expect("read memories");
    assert_eq!(
        rows,
        vec![
            MemoryRecord {
                key: "food_dislikes".to_string(),
                text: "User hates coriander".to_string(),
                updated_at: 1_700_000_100_000,
            },
            MemoryRecord {
                key: "pet".to_string(),
                text: "User's dog is called Biscuit".to_string(),
                updated_at: 1_700_000_100_000,
            },
            MemoryRecord {
                key: "car_location".to_string(),
                text: "User's car is at B2".to_string(),
                updated_at: 1_700_000_000_000,
            },
        ]
    );

    // Upsert replaces existing key and inserts new key.
    store
        .save("car_location", "User's car is at C7", 1_700_000_200_000)
        .expect("upsert");
    assert_eq!(store.delete("pet").expect("delete"), 1);
    assert_eq!(store.delete("missing").expect("delete missing"), 0);

    let after = store.all().expect("re-read");
    assert_eq!(
        after,
        vec![
            MemoryRecord {
                key: "car_location".to_string(),
                text: "User's car is at C7".to_string(),
                updated_at: 1_700_000_200_000,
            },
            MemoryRecord {
                key: "food_dislikes".to_string(),
                text: "User hates coriander".to_string(),
                updated_at: 1_700_000_100_000,
            },
        ]
    );

    drop(store);
    let conn = Connection::open(&db_path).expect("reopen");
    let hash: String = conn
        .query_row(
            "SELECT identity_hash FROM room_master_table WHERE id = 42",
            [],
            |r| r.get(0),
        )
        .expect("room_master_table");
    assert_eq!(hash, "b5e7134b7ef66bfdbc55d6379cde7e41");
}

#[test]
fn fresh_databases_match_room_fixture_schemas_byte_for_byte() {
    let dir = TempDir::new("fresh_schema");

    let fresh_notes = dir.path("notes.db");
    let notes_store = NotesStore::open(&fresh_notes).expect("create fresh notes");
    // Trigger sqlite_sequence creation just like Room after an autoincrement insert.
    let id = notes_store.insert("first", 1).expect("insert");
    assert_eq!(id, 1);
    drop(notes_store);
    assert_eq!(
        schema_sql_rows(&fresh_notes),
        schema_sql_rows(&fixture_path("notes.db"))
    );

    let fresh_memory = dir.path("memory.db");
    let memory_store = MemoryStore::open(&fresh_memory).expect("create fresh memory");
    drop(memory_store);
    assert_eq!(
        schema_sql_rows(&fresh_memory),
        schema_sql_rows(&fixture_path("memory.db"))
    );
}

#[test]
fn migration_safety_refuses_wrong_version_or_layout_without_modifying_file() {
    let dir = TempDir::new("safety");

    // 1. Unsupported user_version
    let wrong_ver = dir.path("wrong_ver.db");
    {
        let conn = Connection::open(&wrong_ver).expect("create");
        conn.execute_batch(
            "CREATE TABLE notes (id INTEGER PRIMARY KEY, text TEXT); PRAGMA user_version = 9;",
        )
        .expect("setup");
    }
    let before_bytes = fs::read(&wrong_ver).expect("read bytes");
    let err = NotesStore::open(&wrong_ver).err().expect("must fail");
    assert_eq!(
        err,
        StoreError::UnsupportedVersion {
            expected: 1,
            actual: 9
        }
    );
    assert_eq!(fs::read(&wrong_ver).expect("read after"), before_bytes);

    // 2. Wrong layout at user_version = 1
    let wrong_layout = dir.path("wrong_layout.db");
    {
        let conn = Connection::open(&wrong_layout).expect("create");
        conn.execute_batch(
            "CREATE TABLE memories (`key` TEXT PRIMARY KEY); PRAGMA user_version = 1;",
        )
        .expect("setup");
    }
    let before_mem = fs::read(&wrong_layout).expect("read bytes");
    let err = MemoryStore::open(&wrong_layout).err().expect("must fail");
    assert!(matches!(err, StoreError::SchemaMismatch { .. }));
    assert_eq!(fs::read(&wrong_layout).expect("read after"), before_mem);

    // 3. Corrupt / non-sqlite file
    let corrupt = dir.path("corrupt.db");
    fs::write(&corrupt, b"not a sqlite database").expect("write corrupt");
    let err = NotesStore::open(&corrupt).err().expect("must fail");
    assert!(matches!(err, StoreError::Sqlite(_)));
    assert_eq!(
        fs::read(&corrupt).expect("read after"),
        b"not a sqlite database"
    );
}

#[test]
fn notes_ordering_matches_room_dao() {
    let store = NotesStore::open_in_memory().expect("in memory");
    let a = store.insert("a", 1).expect("insert a");
    let b = store.insert("b", 2).expect("insert b");
    let c = store.insert("c", 2).expect("insert c");
    assert_eq!(
        store
            .all()
            .expect("all")
            .into_iter()
            .map(|n| n.id)
            .collect::<Vec<_>>(),
        vec![c, b, a]
    );
}
