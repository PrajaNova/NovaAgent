use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use nova_store::{
    ChatRecord, ChatsStore, MemoryRecord, MemoryStore, MessageRecord, NoteRecord, NotesStore,
    StoreError, TaskRecord, TasksStore,
};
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
             WHERE name IN ('notes', 'memories', 'tasks', 'chats', 'messages', 'room_master_table') \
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

    let fresh_tasks = dir.path("tasks.db");
    let tasks_store = TasksStore::open(&fresh_tasks).expect("create fresh tasks");
    tasks_store
        .insert(&timed(0, "first", "07:00", "daily", true))
        .expect("insert task");
    drop(tasks_store);
    // Schema v3 (rules) is newer than the Room fixture: a fresh table must read the same as a migrated fixture.
    let migrated_tasks = dir.path("tasks_migrated.db");
    copy_db_with_sidecars(&fixture_path("tasks.db"), &migrated_tasks);
    drop(TasksStore::open(&migrated_tasks).expect("migrate fixture"));
    assert_eq!(
        schema_sql_rows(&fresh_tasks),
        schema_sql_rows(&migrated_tasks)
    );

    let fresh_chats = dir.path("chats.db");
    let chats_store = ChatsStore::open(&fresh_chats).expect("create fresh chats");
    drop(chats_store);
    let expected_chats: Vec<(String, String, String)> = schema_sql_rows(&fixture_path("chats.db"))
        .into_iter()
        .map(|(t, n, sql)| {
            if n == "chats" {
                (
                    t,
                    n,
                    "CREATE TABLE `chats` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, `brain` TEXT NOT NULL DEFAULT 'phone', `customTitle` INTEGER NOT NULL DEFAULT 0, `skill` TEXT, PRIMARY KEY(`id`))".to_string(),
                )
            } else if n == "messages" {
                (
                    t,
                    n,
                    "CREATE TABLE `messages` (`chatId` TEXT NOT NULL, `position` INTEGER NOT NULL, `fromUser` INTEGER NOT NULL, `text` TEXT NOT NULL, `attachment` TEXT, `fromFile` INTEGER NOT NULL, `tainted` INTEGER NOT NULL DEFAULT 0, `thinking` TEXT, `stats` TEXT, `skillId` TEXT, PRIMARY KEY(`chatId`, `position`), FOREIGN KEY(`chatId`) REFERENCES `chats`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )".to_string(),
                )
            } else {
                (t, n, sql)
            }
        })
        .collect();
    assert_eq!(schema_sql_rows(&fresh_chats), expected_chats);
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

#[test]
fn tasks_fixture_reads_writes_and_preserves_room_metadata() {
    let dir = TempDir::new("tasks_fixture");
    let db_path = dir.path("tasks.db");
    copy_db_with_sidecars(&fixture_path("tasks.db"), &db_path);

    let store = TasksStore::open(&db_path).expect("open tasks fixture");
    let rows = store.all().expect("read tasks");
    assert_eq!(
        rows,
        vec![
            timed(1, "Morning briefing", "07:00", "daily", true),
            timed(2, "Evening news", "20:00", "weekdays", false),
        ]
    );

    let id3 = store
        .insert(&timed(0, "Afternoon stretch", "15:00", "daily", true))
        .expect("insert");
    assert_eq!(id3, 3);
    store.set_enabled(2, true).expect("set_enabled");
    assert!(store.get(2).expect("get").expect("exists").enabled);
    store
        .update(&timed(1, "Updated briefing", "06:30", "daily", false))
        .expect("update");
    assert_eq!(store.delete(3).expect("delete"), 1);
    assert_eq!(store.delete(999).expect("delete missing"), 0);

    let after = store.all().expect("re-read");
    assert_eq!(
        after,
        vec![
            timed(1, "Updated briefing", "06:30", "daily", false),
            timed(2, "Evening news", "20:00", "weekdays", true),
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
    assert_eq!(hash, "5204d4ced84f643136acb58c41d986b2");
    let user_version: i32 = conn
        .pragma_query_value(None, "user_version", |r| r.get(0))
        .expect("user_version");
    assert_eq!(user_version, 5);
}

#[test]
fn tasks_v1_fixture_upgrades_to_v3_and_preserves_rows() {
    let dir = TempDir::new("tasks_v1_fixture");
    let db_path = dir.path("tasks_v1.db");
    copy_db_with_sidecars(&fixture_path("tasks_v1.db"), &db_path);

    let store = TasksStore::open(&db_path).expect("upgrade tasks v1");
    let rows = store.all().expect("read upgraded tasks");
    assert_eq!(
        rows,
        vec![
            timed(1, "Take vitamins", "08:30", "daily", true),
            timed(2, "Weekly review", "18:00", "friday", true),
        ]
    );

    store.set_enabled(2, false).expect("disable");
    assert!(!store.get(2).expect("get").expect("exists").enabled);
    drop(store);

    let conn = Connection::open(&db_path).expect("reopen");
    let user_version: i32 = conn
        .pragma_query_value(None, "user_version", |r| r.get(0))
        .expect("user_version");
    assert_eq!(user_version, 5);
    let hash: String = conn
        .query_row(
            "SELECT identity_hash FROM room_master_table WHERE id = 42",
            [],
            |r| r.get(0),
        )
        .expect("room_master_table");
    assert_eq!(hash, "v1_hash");
}

#[test]
fn chats_fixture_reads_writes_cascades_and_searches() {
    let dir = TempDir::new("chats_fixture");
    let db_path = dir.path("chats.db");
    copy_db_with_sidecars(&fixture_path("chats.db"), &db_path);

    let store = ChatsStore::open(&db_path).expect("open chats fixture");
    let chats = store.all_chats().expect("all chats");
    assert_eq!(
        chats,
        vec![
            ChatRecord {
                id: "chat-2".to_string(),
                title: "Weather tomorrow".to_string(),
                updated_at: 1_700_000_100_000,
                brain: "phone".to_string(),
                skill: None,
            },
            ChatRecord {
                id: "chat-1".to_string(),
                title: "Grocery list".to_string(),
                updated_at: 1_700_000_000_000,
                brain: "phone".to_string(),
                skill: None,
            },
        ]
    );

    let msgs1 = store.messages("chat-1").expect("messages");
    assert_eq!(
        msgs1,
        vec![
            MessageRecord {
                chat_id: "chat-1".to_string(),
                position: 0,
                from_user: true,
                text: "Add milk".to_string(),
                attachment: None,
                from_file: false,
                tainted: false,
                thinking: None,
                stats: None,
                skill_id: None,
            },
            MessageRecord {
                chat_id: "chat-1".to_string(),
                position: 1,
                from_user: false,
                text: "Added milk to your list.".to_string(),
                attachment: Some("/tmp/list.txt".to_string()),
                from_file: true,
                tainted: true,
                thinking: None,
                stats: None,
                skill_id: None,
            },
        ]
    );

    // Search matches title or message text case-insensitively.
    assert_eq!(store.search("MILK").expect("search msg").len(), 1);
    assert_eq!(store.search("weather").expect("search title").len(), 1);

    // Update chat-1 with new messages; old messages are replaced.
    store
        .save_chat(
            &ChatRecord {
                id: "chat-1".to_string(),
                title: "Updated list".to_string(),
                updated_at: 1_700_000_200_000,
                brain: "phone".to_string(),
                skill: None,
            },
            &[MessageRecord {
                chat_id: "chat-1".to_string(),
                position: 0,
                from_user: true,
                text: "Buy bread".to_string(),
                attachment: None,
                from_file: false,
                tainted: false,
                thinking: None,
                stats: None,
                skill_id: None,
            }],
        )
        .expect("save chat");
    assert_eq!(store.messages("chat-1").expect("after save").len(), 1);

    // Delete cascades to messages.
    assert_eq!(store.delete_chat("chat-1").expect("delete"), 1);
    assert!(store.messages("chat-1").expect("cascaded").is_empty());

    drop(store);
    let conn = Connection::open(&db_path).expect("reopen");
    let hash: String = conn
        .query_row(
            "SELECT identity_hash FROM room_master_table WHERE id = 42",
            [],
            |r| r.get(0),
        )
        .expect("room_master_table");
    assert_eq!(hash, "7a7bfa0731c666f4b0cda0bbc6447671");
}

#[test]
fn chats_wal_fixture_reads_uncheckpointed_rows_and_writes() {
    let dir = TempDir::new("chats_wal_fixture");
    let db_path = dir.path("chats_wal.db");
    copy_db_with_sidecars(&fixture_path("chats_wal.db"), &db_path);

    let store = ChatsStore::open(&db_path).expect("open wal chats fixture");
    let chats = store.all_chats().expect("read wal chats");
    assert_eq!(
        chats.iter().map(|c| c.id.as_str()).collect::<Vec<_>>(),
        vec!["c2", "c1"]
    );
    assert_eq!(
        store.messages("c2").expect("wal messages")[0].text,
        "Uncheckpointed message"
    );

    store
        .save_chat(
            &ChatRecord {
                id: "c3".to_string(),
                title: "After WAL".to_string(),
                updated_at: 1_700_000_300_000,
                brain: "phone".to_string(),
                skill: None,
            },
            &[],
        )
        .expect("save c3");
    assert_eq!(store.all_chats().expect("re-read").len(), 3);
}

#[test]
fn tasks_and_chats_migration_safety_refuses_bad_files() {
    let dir = TempDir::new("tasks_chats_safety");

    let bad_v1 = dir.path("bad_tasks_v1.db");
    {
        let conn = Connection::open(&bad_v1).expect("create");
        conn.execute_batch("CREATE TABLE tasks (id INTEGER PRIMARY KEY); PRAGMA user_version = 1;")
            .expect("setup");
    }
    let before = fs::read(&bad_v1).expect("read");
    let err = TasksStore::open(&bad_v1).err().expect("must fail");
    assert!(matches!(err, StoreError::SchemaMismatch { .. }));
    assert_eq!(fs::read(&bad_v1).expect("after"), before);

    let bad_chats = dir.path("bad_chats.db");
    {
        let conn = Connection::open(&bad_chats).expect("create");
        conn.execute_batch(
            "CREATE TABLE chats (id TEXT PRIMARY KEY, title TEXT NOT NULL, updatedAt INTEGER NOT NULL); \
             PRAGMA user_version = 1;",
        )
        .expect("setup");
    }
    let before_chats = fs::read(&bad_chats).expect("read");
    let err = ChatsStore::open(&bad_chats).err().expect("must fail");
    assert!(matches!(err, StoreError::SchemaMismatch { .. }));
    assert_eq!(fs::read(&bad_chats).expect("after"), before_chats);
}

#[test]
fn chats_v1_to_v2_migration_and_brain_updates() {
    let dir = TempDir::new("chats_v2");
    let db_path = dir.path("chats_v1.db");
    {
        let conn = Connection::open(&db_path).expect("create v1");
        conn.execute_batch(
            "CREATE TABLE chats (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, updatedAt INTEGER NOT NULL); \
             CREATE TABLE messages (chatId TEXT NOT NULL, position INTEGER NOT NULL, fromUser INTEGER NOT NULL, text TEXT NOT NULL, attachment TEXT, fromFile INTEGER NOT NULL, PRIMARY KEY(chatId, position)); \
             INSERT INTO chats (id, title, updatedAt) VALUES ('c1', 'Old chat', 100); \
             INSERT INTO chats (id, title, updatedAt) VALUES ('c2', 'Second chat', 200); \
             PRAGMA user_version = 1;",
        )
        .expect("seed v1");
    }

    let store = ChatsStore::open(&db_path).expect("migrate to v2");
    let chats = store.all_chats().expect("all chats");
    assert_eq!(chats.len(), 2);
    assert!(chats.iter().all(|c| c.brain == "phone"));

    store.set_chat_brain("c1", "hosted").expect("set hosted");
    let after_set = store.all_chats().expect("after set");
    assert_eq!(
        after_set.iter().find(|c| c.id == "c1").unwrap().brain,
        "hosted"
    );
    assert_eq!(
        after_set.iter().find(|c| c.id == "c2").unwrap().brain,
        "phone"
    );

    // Updating chat title/messages preserves brain.
    store
        .save_chat(
            &ChatRecord {
                id: "c1".to_string(),
                title: "Renamed".to_string(),
                updated_at: 300,
                brain: "phone".to_string(),
                skill: None,
            },
            &[],
        )
        .expect("save chat");
    assert_eq!(
        store
            .all_chats()
            .expect("after save")
            .iter()
            .find(|c| c.id == "c1")
            .unwrap()
            .brain,
        "hosted"
    );

    store.reset_hosted_chats().expect("reset hosted");
    assert!(store
        .all_chats()
        .expect("after reset")
        .iter()
        .all(|c| c.brain == "phone"));
}

#[test]
fn chats_v2_to_v3_migration_and_tainted_round_trip() {
    let dir = TempDir::new("chats_v3");
    let db_path = dir.path("chats_v2.db");
    {
        let conn = Connection::open(&db_path).expect("create v2");
        conn.execute_batch(
            "CREATE TABLE chats (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, updatedAt INTEGER NOT NULL, brain TEXT NOT NULL DEFAULT 'phone'); \
             CREATE TABLE messages (chatId TEXT NOT NULL, position INTEGER NOT NULL, fromUser INTEGER NOT NULL, text TEXT NOT NULL, attachment TEXT, fromFile INTEGER NOT NULL, PRIMARY KEY(chatId, position), FOREIGN KEY(chatId) REFERENCES chats(id) ON UPDATE NO ACTION ON DELETE CASCADE); \
             CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT); \
             INSERT INTO room_master_table (id,identity_hash) VALUES(42, '7a7bfa0731c666f4b0cda0bbc6447671'); \
             INSERT INTO chats (id, title, updatedAt, brain) VALUES ('c1', 'Old chat', 100, 'phone'); \
             INSERT INTO messages (chatId, position, fromUser, text, attachment, fromFile) VALUES ('c1', 0, 1, 'Hello', NULL, 0); \
             INSERT INTO messages (chatId, position, fromUser, text, attachment, fromFile) VALUES ('c1', 1, 0, 'Hi there', NULL, 0); \
             INSERT INTO messages (chatId, position, fromUser, text, attachment, fromFile) VALUES ('c1', 2, 1, 'Read doc', 'doc.pdf', 0); \
             INSERT INTO messages (chatId, position, fromUser, text, attachment, fromFile) VALUES ('c1', 3, 0, 'Summary', NULL, 1); \
             PRAGMA user_version = 2;",
        )
        .expect("seed v2");
    }

    let store = ChatsStore::open(&db_path).expect("migrate v2 to v3");
    let msgs = store.messages("c1").expect("messages after migrate");
    assert_eq!(
        msgs,
        vec![
            MessageRecord {
                chat_id: "c1".to_string(),
                position: 0,
                from_user: true,
                text: "Hello".to_string(),
                attachment: None,
                from_file: false,
                tainted: false,
                thinking: None,
                stats: None,
                skill_id: None,
            },
            MessageRecord {
                chat_id: "c1".to_string(),
                position: 1,
                from_user: false,
                text: "Hi there".to_string(),
                attachment: None,
                from_file: false,
                tainted: true,
                thinking: None,
                stats: None,
                skill_id: None,
            },
            MessageRecord {
                chat_id: "c1".to_string(),
                position: 2,
                from_user: true,
                text: "Read doc".to_string(),
                attachment: Some("doc.pdf".to_string()),
                from_file: false,
                tainted: false,
                thinking: None,
                stats: None,
                skill_id: None,
            },
            MessageRecord {
                chat_id: "c1".to_string(),
                position: 3,
                from_user: false,
                text: "Summary".to_string(),
                attachment: None,
                from_file: true,
                tainted: true,
                thinking: None,
                stats: None,
                skill_id: None,
            },
        ]
    );

    // Round-trip saving both tainted and untainted agent messages.
    store
        .save_chat(
            &ChatRecord {
                id: "c2".to_string(),
                title: "New chat".to_string(),
                updated_at: 200,
                brain: "phone".to_string(),
                skill: None,
            },
            &[
                MessageRecord {
                    chat_id: "c2".to_string(),
                    position: 0,
                    from_user: true,
                    text: "battery".to_string(),
                    attachment: None,
                    from_file: false,
                    tainted: false,
                    thinking: None,
                    stats: None,
                    skill_id: None,
                },
                MessageRecord {
                    chat_id: "c2".to_string(),
                    position: 1,
                    from_user: false,
                    text: "80%".to_string(),
                    attachment: None,
                    from_file: false,
                    tainted: false,
                    thinking: None,
                    stats: None,
                    skill_id: None,
                },
                MessageRecord {
                    chat_id: "c2".to_string(),
                    position: 2,
                    from_user: true,
                    text: "read notes".to_string(),
                    attachment: None,
                    from_file: false,
                    tainted: false,
                    thinking: None,
                    stats: None,
                    skill_id: None,
                },
                MessageRecord {
                    chat_id: "c2".to_string(),
                    position: 3,
                    from_user: false,
                    text: "Buy milk".to_string(),
                    attachment: None,
                    from_file: false,
                    tainted: true,
                    thinking: None,
                    stats: None,
                    skill_id: None,
                },
            ],
        )
        .expect("save c2");
    drop(store);

    let conn = Connection::open(&db_path).expect("reopen sqlite");
    let user_version: i32 = conn
        .pragma_query_value(None, "user_version", |r| r.get(0))
        .expect("user_version");
    assert_eq!(user_version, 7);
    let rows: Vec<(i32, i32)> = {
        let mut stmt = conn
            .prepare("SELECT fromUser, tainted FROM messages WHERE chatId = 'c1' ORDER BY position")
            .expect("query raw");
        stmt.query_map([], |r| Ok((r.get(0)?, r.get(1)?)))
            .expect("map")
            .collect::<Result<Vec<_>, _>>()
            .expect("collect")
    };
    assert_eq!(rows, vec![(1, 0), (0, 1), (1, 0), (0, 1)]);
    drop(conn);

    let reopened = ChatsStore::open(&db_path).expect("reopen store");
    let c2_msgs = reopened.messages("c2").expect("read c2");
    assert_eq!(c2_msgs.len(), 4);
    assert!(!c2_msgs[1].tainted);
    assert!(c2_msgs[3].tainted);
}

#[test]
fn thinking_round_trips() {
    let store = ChatsStore::open_in_memory().expect("open");
    store
        .save_chat(
            &ChatRecord {
                id: "c1".to_string(),
                title: "Web search".to_string(),
                updated_at: 100,
                brain: "phone".to_string(),
                skill: None,
            },
            &[MessageRecord {
                chat_id: "c1".to_string(),
                position: 0,
                from_user: true,
                text: "weather".to_string(),
                attachment: None,
                from_file: false,
                tainted: false,
                thinking: Some("route: web".to_string()),
                stats: None,
                skill_id: None,
            }],
        )
        .expect("save");
    let msgs = store.messages("c1").expect("read");
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0].thinking.as_deref(), Some("route: web"));
}

#[test]
fn migrates_v3_to_v4_keeps_rows() {
    let dir = TempDir::new("chats_v4");
    let db_path = dir.path("chats_v3.db");
    {
        let conn = Connection::open(&db_path).expect("create v3");
        conn.execute_batch(
            "CREATE TABLE chats (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, updatedAt INTEGER NOT NULL, brain TEXT NOT NULL DEFAULT 'phone'); \
             CREATE TABLE messages (chatId TEXT NOT NULL, position INTEGER NOT NULL, fromUser INTEGER NOT NULL, text TEXT NOT NULL, attachment TEXT, fromFile INTEGER NOT NULL, tainted INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(chatId, position), FOREIGN KEY(chatId) REFERENCES chats(id) ON UPDATE NO ACTION ON DELETE CASCADE); \
             CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT); \
             INSERT INTO room_master_table (id,identity_hash) VALUES(42, '7a7bfa0731c666f4b0cda0bbc6447671'); \
             INSERT INTO chats (id, title, updatedAt, brain) VALUES ('c1', 'Old chat', 100, 'phone'); \
             INSERT INTO messages (chatId, position, fromUser, text, attachment, fromFile, tainted) VALUES ('c1', 0, 1, 'Hello', NULL, 0, 0); \
             PRAGMA user_version = 3;",
        )
        .expect("seed v3");
    }

    let store = ChatsStore::open(&db_path).expect("migrate v3 to v4");
    let msgs = store.messages("c1").expect("read");
    assert_eq!(
        msgs,
        vec![MessageRecord {
            chat_id: "c1".to_string(),
            position: 0,
            from_user: true,
            text: "Hello".to_string(),
            attachment: None,
            from_file: false,
            tainted: false,
            thinking: None,
            stats: None,
            skill_id: None,
        }]
    );
    drop(store);

    let conn = Connection::open(&db_path).expect("reopen sqlite");
    let user_version: i32 = conn
        .pragma_query_value(None, "user_version", |r| r.get(0))
        .expect("user_version");
    assert_eq!(user_version, 7);
}

#[test]
fn migration_adds_stats_column() {
    let dir = TempDir::new("chats_v5");
    let db_path = dir.path("chats_v4.db");
    {
        let conn = Connection::open(&db_path).expect("create v4");
        conn.execute_batch(
            "CREATE TABLE chats (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, updatedAt INTEGER NOT NULL, brain TEXT NOT NULL DEFAULT 'phone'); \
             CREATE TABLE messages (chatId TEXT NOT NULL, position INTEGER NOT NULL, fromUser INTEGER NOT NULL, text TEXT NOT NULL, attachment TEXT, fromFile INTEGER NOT NULL, tainted INTEGER NOT NULL DEFAULT 0, thinking TEXT, PRIMARY KEY(chatId, position), FOREIGN KEY(chatId) REFERENCES chats(id) ON UPDATE NO ACTION ON DELETE CASCADE); \
             CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT); \
             INSERT INTO room_master_table (id,identity_hash) VALUES(42, '7a7bfa0731c666f4b0cda0bbc6447671'); \
             INSERT INTO chats (id, title, updatedAt, brain) VALUES ('c1', 'Old chat', 100, 'phone'); \
             INSERT INTO messages (chatId, position, fromUser, text, attachment, fromFile, tainted, thinking) VALUES ('c1', 0, 0, 'Hi', NULL, 0, 0, NULL); \
             PRAGMA user_version = 4;",
        )
        .expect("seed v4");
    }

    let store = ChatsStore::open(&db_path).expect("migrate v4 to v5");
    let msgs = store.messages("c1").expect("read");
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0].stats, None);
    drop(store);

    let conn = Connection::open(&db_path).expect("reopen sqlite");
    let user_version: i32 = conn
        .pragma_query_value(None, "user_version", |r| r.get(0))
        .expect("user_version");
    assert_eq!(user_version, 7);
}

#[test]
fn stats_round_trip() {
    let store = ChatsStore::open_in_memory().expect("open");
    let stats = nova_types::ReplyStats {
        rounds: 3,
        prompt_tokens: 300,
        reused_tokens: 200,
        out_tokens: 62,
        prefill_ms: 8_300,
        decode_ms: 4_100,
    };
    store
        .save_chat(
            &ChatRecord {
                id: "c1".to_string(),
                title: "Stats".to_string(),
                updated_at: 100,
                brain: "phone".to_string(),
                skill: None,
            },
            &[MessageRecord {
                chat_id: "c1".to_string(),
                position: 0,
                from_user: false,
                text: "Hello".to_string(),
                attachment: None,
                from_file: false,
                tainted: false,
                thinking: None,
                stats: Some(stats),
                skill_id: None,
            }],
        )
        .expect("save");
    let msgs = store.messages("c1").expect("read");
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0].stats, Some(stats));
}

#[test]
fn bad_stats_json_reads_as_none() {
    let dir = TempDir::new("chats_bad_stats");
    let db_path = dir.path("chats.db");
    let store = ChatsStore::open(&db_path).expect("open");
    store
        .save_chat(
            &ChatRecord {
                id: "c1".to_string(),
                title: "Bad".to_string(),
                updated_at: 100,
                brain: "phone".to_string(),
                skill: None,
            },
            &[MessageRecord {
                chat_id: "c1".to_string(),
                position: 0,
                from_user: false,
                text: "Hello".to_string(),
                attachment: None,
                from_file: false,
                tainted: false,
                thinking: None,
                stats: None,
                skill_id: None,
            }],
        )
        .expect("save");
    drop(store);

    let conn = Connection::open(&db_path).expect("raw sqlite");
    conn.execute(
        "UPDATE messages SET stats = '{not valid json' WHERE chatId = 'c1'",
        [],
    )
    .expect("corrupt stats");
    drop(conn);

    let reopened = ChatsStore::open(&db_path).expect("reopen");
    let msgs = reopened.messages("c1").expect("read");
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0].stats, None);
}

fn timed(id: i64, request: &str, time: &str, days: &str, enabled: bool) -> TaskRecord {
    TaskRecord {
        id,
        request: request.to_string(),
        time: time.to_string(),
        days: days.to_string(),
        enabled,
        ..TaskRecord::default()
    }
}

#[test]
fn v2_rows_migrate_to_time_agent_notify() {
    let dir = TempDir::new("tasks_v2_to_v3");
    let db_path = dir.path("tasks.db");
    copy_db_with_sidecars(&fixture_path("tasks.db"), &db_path);
    let store = TasksStore::open(&db_path).expect("migrate v2");
    let rows = store.all().expect("rows");
    assert_eq!(rows.len(), 2);
    for r in &rows {
        assert_eq!(r.trigger, "time");
        assert_eq!(r.action, "agent");
        assert_eq!(r.deliver, "notify");
        assert_eq!(r.mode, "auto");
        assert_eq!(r.last_run_ms, 0);
        assert_eq!(r.last_result, "");
    }
    drop(store);
    let conn = Connection::open(&db_path).expect("reopen");
    let v: i32 = conn
        .pragma_query_value(None, "user_version", |r| r.get(0))
        .expect("user_version");
    assert_eq!(v, 5);
}

#[test]
fn insert_and_get_message_rule_roundtrip() {
    let store = TasksStore::open_in_memory().expect("open");
    let rule = TaskRecord {
        id: 0,
        enabled: true,
        trigger: "message".into(),
        contact: "Mom".into(),
        app: "whatsapp".into(),
        window_from: "22:00".into(),
        window_to: "08:00".into(),
        action: "write_reply".into(),
        note: "tell her I'm asleep".into(),
        deliver: "notify".into(),
        mode: "auto".into(),
        name: "Night replies".into(),
        ..TaskRecord::default()
    };
    let id = store.insert(&rule).expect("insert");
    let got = store.get(id).expect("get").expect("exists");
    assert_eq!(got, TaskRecord { id, ..rule.clone() });
    store
        .update(&TaskRecord {
            id,
            name: "Quiet hours".into(),
            ..rule
        })
        .expect("update");
    assert_eq!(
        store.get(id).expect("get").expect("exists").name,
        "Quiet hours"
    );
}

#[test]
fn record_run_updates_last_run() {
    let store = TasksStore::open_in_memory().expect("open");
    let id = store
        .insert(&timed(0, "brief", "07:00", "daily", true))
        .expect("insert");
    store
        .record_run(id, 1234, "sent", "Sent to Mom")
        .expect("record");
    let got = store.get(id).expect("get").expect("exists");
    assert_eq!(got.last_run_ms, 1234);
    assert_eq!(got.last_result, "sent");
}

#[test]
fn runs_keep_the_last_30_newest_last() {
    let store = TasksStore::open_in_memory().expect("open");
    let id = store
        .insert(&timed(0, "brief", "07:00", "daily", true))
        .expect("insert");
    let other = store
        .insert(&timed(0, "news", "08:00", "daily", true))
        .expect("insert");
    for i in 0..35 {
        store
            .record_run(id, i, "sent", &format!("run {i}"))
            .expect("record");
    }
    store
        .record_run(other, 99, "failed: x", "why")
        .expect("record");
    let runs = store.runs(id).expect("runs");
    assert_eq!(runs.len(), 30);
    assert_eq!(runs.first().unwrap().text, "run 5");
    assert_eq!(runs.last().unwrap().text, "run 34");
    assert_eq!(runs.last().unwrap().at_ms, 34);
    assert_eq!(runs.last().unwrap().result, "sent");
    assert_eq!(store.runs(other).expect("runs").len(), 1);
    store.delete(id).expect("delete");
    assert!(store.runs(id).expect("runs").is_empty());
}

fn msg(chat: &str, position: i32, from_user: bool, text: &str) -> MessageRecord {
    MessageRecord {
        chat_id: chat.to_string(),
        position,
        from_user,
        text: text.to_string(),
        attachment: None,
        from_file: false,
        tainted: false,
        thinking: None,
        stats: None,
        skill_id: None,
    }
}

fn chat(id: &str, title: &str, at: i64) -> ChatRecord {
    ChatRecord {
        id: id.to_string(),
        title: title.to_string(),
        updated_at: at,
        brain: "phone".to_string(),
        skill: None,
    }
}

#[test]
fn renamed_chat_keeps_its_title_when_saved_again() {
    let store = ChatsStore::open_in_memory().expect("open");
    store
        .save_chat(
            &chat("c1", "set a timer", 1),
            &[msg("c1", 0, true, "set a timer")],
        )
        .expect("save");
    assert!(store.rename_chat("c1", "Kitchen").expect("rename"));
    assert!(!store.rename_chat("nope", "x").expect("rename missing"));
    store
        .save_chat(
            &chat("c1", "set a timer", 2),
            &[
                msg("c1", 0, true, "set a timer"),
                msg("c1", 1, false, "Done"),
            ],
        )
        .expect("save again");
    let all = store.all_chats().expect("all");
    assert_eq!(all[0].title, "Kitchen");
    assert_eq!(all[0].updated_at, 2);
}

#[test]
fn search_hits_carry_the_newest_matching_message() {
    let store = ChatsStore::open_in_memory().expect("open");
    store
        .save_chat(
            &chat("c1", "Pasta night", 1),
            &[
                msg("c1", 0, true, "Set a TIMER for 12 minutes"),
                msg("c1", 1, false, "Your timer is running"),
                msg("c1", 2, true, "thanks"),
            ],
        )
        .expect("save");
    store
        .save_chat(&chat("c2", "Timer talk", 2), &[msg("c2", 0, true, "hi")])
        .expect("save");
    let hits = store.search_hits("timer").expect("search");
    assert_eq!(hits.len(), 2);
    assert_eq!(hits[0].chat.id, "c2");
    assert_eq!(hits[0].snippet, None);
    assert_eq!(hits[1].chat.id, "c1");
    assert_eq!(hits[1].snippet.as_deref(), Some("Your timer is running"));
}

#[test]
fn chats_v5_migrates_to_v6_with_custom_title() {
    let dir = TempDir::new("chats_v5_to_v6");
    let db_path = dir.path("chats.db");
    {
        let conn = Connection::open(&db_path).expect("create");
        conn.execute_batch(
            "CREATE TABLE `chats` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, `brain` TEXT NOT NULL DEFAULT 'phone', PRIMARY KEY(`id`));\
             CREATE TABLE `messages` (`chatId` TEXT NOT NULL, `position` INTEGER NOT NULL, `fromUser` INTEGER NOT NULL, `text` TEXT NOT NULL, `attachment` TEXT, `fromFile` INTEGER NOT NULL, `tainted` INTEGER NOT NULL DEFAULT 0, `thinking` TEXT, `stats` TEXT, PRIMARY KEY(`chatId`, `position`), FOREIGN KEY(`chatId`) REFERENCES `chats`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE );\
             INSERT INTO chats VALUES ('c1', 'Old', 5, 'phone');\
             PRAGMA user_version = 5;",
        )
        .expect("v5 schema");
    }
    let store = ChatsStore::open(&db_path).expect("migrate");
    assert_eq!(store.all_chats().expect("all")[0].title, "Old");
    assert!(store.rename_chat("c1", "New").expect("rename"));
    drop(store);
    let conn = Connection::open(&db_path).expect("reopen");
    let v: i32 = conn
        .pragma_query_value(None, "user_version", |r| r.get(0))
        .expect("user_version");
    assert_eq!(v, 7);
}

#[test]
fn set_and_clear_chat_skill() {
    let store = ChatsStore::open_in_memory().expect("open");
    store
        .save_chat(&chat("c1", "Writing", 10), &[msg("c1", 0, true, "hi")])
        .expect("save");
    assert_eq!(store.all_chats().expect("all")[0].skill, None);

    store
        .set_chat_skill("c1", Some("rewrite"))
        .expect("set skill");
    assert_eq!(
        store.all_chats().expect("all")[0].skill.as_deref(),
        Some("rewrite")
    );

    // Updating messages preserves the saved skill.
    store
        .save_chat(&chat("c1", "Writing", 20), &[msg("c1", 0, true, "hi2")])
        .expect("save again");
    assert_eq!(
        store.all_chats().expect("all")[0].skill.as_deref(),
        Some("rewrite")
    );

    store.set_chat_skill("c1", None).expect("clear skill");
    assert_eq!(store.all_chats().expect("all")[0].skill, None);
}

#[test]
fn migrates_v6_to_v7() {
    let dir = TempDir::new("chats_v6_to_v7");
    let db_path = dir.path("chats.db");
    {
        let conn = Connection::open(&db_path).expect("create");
        conn.execute_batch(
            "CREATE TABLE `chats` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, `brain` TEXT NOT NULL DEFAULT 'phone', `customTitle` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`));\
             CREATE TABLE `messages` (`chatId` TEXT NOT NULL, `position` INTEGER NOT NULL, `fromUser` INTEGER NOT NULL, `text` TEXT NOT NULL, `attachment` TEXT, `fromFile` INTEGER NOT NULL, `tainted` INTEGER NOT NULL DEFAULT 0, `thinking` TEXT, `stats` TEXT, PRIMARY KEY(`chatId`, `position`), FOREIGN KEY(`chatId`) REFERENCES `chats`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE );\
             INSERT INTO chats VALUES ('c1', 'Old', 5, 'phone', 0);\
             INSERT INTO messages VALUES ('c1', 0, 0, 'Hi', NULL, 0, 0, NULL, NULL);\
             PRAGMA user_version = 6;",
        )
        .expect("v6 schema");
    }
    let store = ChatsStore::open(&db_path).expect("migrate");
    assert_eq!(store.all_chats().expect("all")[0].skill, None);
    assert_eq!(store.messages("c1").expect("messages")[0].skill_id, None);
    drop(store);
    let conn = Connection::open(&db_path).expect("reopen");
    let v: i32 = conn
        .pragma_query_value(None, "user_version", |r| r.get(0))
        .expect("user_version");
    assert_eq!(v, 7);
}

#[test]
fn message_keeps_skill_id() {
    let store = ChatsStore::open_in_memory().expect("open");
    let mut reply = msg("c1", 1, false, "Question 1");
    reply.skill_id = Some("quiz_me".to_string());
    store
        .save_chat(
            &chat("c1", "Quiz", 10),
            &[msg("c1", 0, true, "planets"), reply],
        )
        .expect("save");
    let msgs = store.messages("c1").expect("messages");
    assert_eq!(msgs[0].skill_id, None);
    assert_eq!(msgs[1].skill_id.as_deref(), Some("quiz_me"));
}
