use std::path::Path;
use std::sync::Mutex;

use nova_types::ReplyStats;
use rusqlite::{params, Connection};

use crate::sqlite::{
    open_and_init, open_in_memory_and_init, verify_columns, SchemaSpec, StoreError, TableSpec,
};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChatRecord {
    pub id: String,
    pub title: String,
    pub updated_at: i64,
    pub brain: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MessageRecord {
    pub chat_id: String,
    pub position: i32,
    pub from_user: bool,
    pub text: String,
    pub attachment: Option<String>,
    pub from_file: bool,
    pub tainted: bool,
    pub thinking: Option<String>,
    pub stats: Option<ReplyStats>,
}

const CHATS_V1_TABLE: TableSpec = TableSpec {
    name: "chats",
    create_sql: "",
    expected_columns: &[
        ("id", "TEXT", 1, 1),
        ("title", "TEXT", 1, 0),
        ("updatedAt", "INTEGER", 1, 0),
    ],
};

const CHATS_TABLE: TableSpec = TableSpec {
    name: "chats",
    create_sql: "CREATE TABLE IF NOT EXISTS `chats` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, `brain` TEXT NOT NULL DEFAULT 'phone', PRIMARY KEY(`id`))",
    expected_columns: &[
        ("id", "TEXT", 1, 1),
        ("title", "TEXT", 1, 0),
        ("updatedAt", "INTEGER", 1, 0),
        ("brain", "TEXT", 1, 0),
    ],
};

const MESSAGES_V2_TABLE: TableSpec = TableSpec {
    name: "messages",
    create_sql: "",
    expected_columns: &[
        ("chatId", "TEXT", 1, 1),
        ("position", "INTEGER", 1, 2),
        ("fromUser", "INTEGER", 1, 0),
        ("text", "TEXT", 1, 0),
        ("attachment", "TEXT", 0, 0),
        ("fromFile", "INTEGER", 1, 0),
    ],
};

const MESSAGES_V3_TABLE: TableSpec = TableSpec {
    name: "messages",
    create_sql: "",
    expected_columns: &[
        ("chatId", "TEXT", 1, 1),
        ("position", "INTEGER", 1, 2),
        ("fromUser", "INTEGER", 1, 0),
        ("text", "TEXT", 1, 0),
        ("attachment", "TEXT", 0, 0),
        ("fromFile", "INTEGER", 1, 0),
        ("tainted", "INTEGER", 1, 0),
    ],
};

const MESSAGES_V4_TABLE: TableSpec = TableSpec {
    name: "messages",
    create_sql: "",
    expected_columns: &[
        ("chatId", "TEXT", 1, 1),
        ("position", "INTEGER", 1, 2),
        ("fromUser", "INTEGER", 1, 0),
        ("text", "TEXT", 1, 0),
        ("attachment", "TEXT", 0, 0),
        ("fromFile", "INTEGER", 1, 0),
        ("tainted", "INTEGER", 1, 0),
        ("thinking", "TEXT", 0, 0),
    ],
};

const MESSAGES_TABLE: TableSpec = TableSpec {
    name: "messages",
    create_sql: "CREATE TABLE IF NOT EXISTS `messages` (`chatId` TEXT NOT NULL, `position` INTEGER NOT NULL, `fromUser` INTEGER NOT NULL, `text` TEXT NOT NULL, `attachment` TEXT, `fromFile` INTEGER NOT NULL, `tainted` INTEGER NOT NULL DEFAULT 0, `thinking` TEXT, `stats` TEXT, PRIMARY KEY(`chatId`, `position`), FOREIGN KEY(`chatId`) REFERENCES `chats`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
    expected_columns: &[
        ("chatId", "TEXT", 1, 1),
        ("position", "INTEGER", 1, 2),
        ("fromUser", "INTEGER", 1, 0),
        ("text", "TEXT", 1, 0),
        ("attachment", "TEXT", 0, 0),
        ("fromFile", "INTEGER", 1, 0),
        ("tainted", "INTEGER", 1, 0),
        ("thinking", "TEXT", 0, 0),
        ("stats", "TEXT", 0, 0),
    ],
};

const CHATS_SCHEMA: SchemaSpec = SchemaSpec {
    version: 5,
    identity_hash: "7a7bfa0731c666f4b0cda0bbc6447671",
    tables: &[CHATS_TABLE, MESSAGES_TABLE],
    migrate: Some(migrate_chats),
};

fn migrate_chats(conn: &Connection, from_version: i32) -> Result<bool, StoreError> {
    if !matches!(from_version, 1..=4) {
        return Ok(false);
    }
    if from_version == 1 {
        verify_columns(conn, &CHATS_V1_TABLE)?;
    } else {
        verify_columns(conn, &CHATS_TABLE)?;
    }
    if from_version < 3 {
        verify_columns(conn, &MESSAGES_V2_TABLE)?;
    } else if from_version == 3 {
        verify_columns(conn, &MESSAGES_V3_TABLE)?;
    } else {
        verify_columns(conn, &MESSAGES_V4_TABLE)?;
    }
    let tx = conn.unchecked_transaction()?;
    if from_version == 1 {
        tx.execute_batch("ALTER TABLE chats ADD COLUMN brain TEXT NOT NULL DEFAULT 'phone'")?;
    }
    if from_version < 3 {
        tx.execute_batch(
            "ALTER TABLE messages ADD COLUMN tainted INTEGER NOT NULL DEFAULT 0;\n\
             UPDATE messages SET tainted = 1 WHERE fromUser = 0;",
        )?;
    }
    if from_version < 4 {
        tx.execute_batch("ALTER TABLE messages ADD COLUMN thinking TEXT")?;
    }
    if from_version < 5 {
        tx.execute_batch("ALTER TABLE messages ADD COLUMN stats TEXT")?;
    }
    tx.pragma_update(None, "user_version", 5)?;
    tx.commit()?;
    Ok(true)
}

pub struct ChatsStore {
    conn: Mutex<Connection>,
}

impl ChatsStore {
    pub fn open(path: impl AsRef<Path>) -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_and_init(path.as_ref(), &CHATS_SCHEMA)?,
        })
    }

    pub fn open_in_memory() -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_in_memory_and_init(&CHATS_SCHEMA)?,
        })
    }

    pub fn all_chats(&self) -> Result<Vec<ChatRecord>, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let mut stmt = conn
            .prepare("SELECT id, title, updatedAt, brain FROM chats ORDER BY updatedAt DESC, id")?;
        let rows = stmt.query_map([], row_to_chat)?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    pub fn messages(&self, chat_id: &str) -> Result<Vec<MessageRecord>, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let mut stmt = conn.prepare(
            "SELECT chatId, position, fromUser, text, attachment, fromFile, tainted, thinking, stats \
             FROM messages WHERE chatId = ?1 ORDER BY position ASC",
        )?;
        let rows = stmt.query_map(params![chat_id], |row| {
            let stats_json: Option<String> = row.get(8)?;
            let stats = stats_json.and_then(|s| serde_json::from_str::<ReplyStats>(&s).ok());
            Ok(MessageRecord {
                chat_id: row.get(0)?,
                position: row.get(1)?,
                from_user: row.get::<_, i32>(2)? != 0,
                text: row.get(3)?,
                attachment: row.get(4)?,
                from_file: row.get::<_, i32>(5)? != 0,
                tainted: row.get::<_, i32>(6)? != 0,
                thinking: row.get(7)?,
                stats,
            })
        })?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    pub fn save_chat(
        &self,
        chat: &ChatRecord,
        messages: &[MessageRecord],
    ) -> Result<(), StoreError> {
        let mut conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let tx = conn.transaction()?;
        tx.execute(
            "INSERT INTO chats (id, title, updatedAt, brain) VALUES (?1, ?2, ?3, ?4) \
             ON CONFLICT(id) DO UPDATE SET title = excluded.title, updatedAt = excluded.updatedAt",
            params![chat.id, chat.title, chat.updated_at, chat.brain],
        )?;
        tx.execute("DELETE FROM messages WHERE chatId = ?1", params![chat.id])?;
        {
            let mut stmt = tx.prepare(
                "INSERT INTO messages (chatId, position, fromUser, text, attachment, fromFile, tainted, thinking, stats) \
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
            )?;
            for m in messages {
                let stats_json = m.stats.as_ref().and_then(|s| serde_json::to_string(s).ok());
                stmt.execute(params![
                    m.chat_id,
                    m.position,
                    i32::from(m.from_user),
                    m.text,
                    m.attachment,
                    i32::from(m.from_file),
                    i32::from(m.tainted),
                    m.thinking,
                    stats_json,
                ])?;
            }
        }
        tx.commit()?;
        Ok(())
    }

    pub fn delete_chat(&self, id: &str) -> Result<u64, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let changed = conn.execute("DELETE FROM chats WHERE id = ?1", params![id])?;
        Ok(changed as u64)
    }

    pub fn set_chat_brain(&self, id: &str, brain: &str) -> Result<(), StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        conn.execute(
            "UPDATE chats SET brain = ?1 WHERE id = ?2",
            params![brain, id],
        )?;
        Ok(())
    }

    pub fn reset_hosted_chats(&self) -> Result<(), StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        conn.execute("UPDATE chats SET brain = 'phone'", [])?;
        Ok(())
    }

    pub fn search(&self, q: &str) -> Result<Vec<ChatRecord>, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let mut stmt = conn.prepare(
            "SELECT id, title, updatedAt, brain FROM chats \
             WHERE instr(lower(title), lower(?1)) > 0 \
             OR EXISTS (SELECT 1 FROM messages WHERE messages.chatId = chats.id AND instr(lower(messages.text), lower(?1)) > 0) \
             ORDER BY updatedAt DESC, id",
        )?;
        let rows = stmt.query_map(params![q], row_to_chat)?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }
}

fn row_to_chat(row: &rusqlite::Row<'_>) -> rusqlite::Result<ChatRecord> {
    Ok(ChatRecord {
        id: row.get(0)?,
        title: row.get(1)?,
        updated_at: row.get(2)?,
        brain: row.get(3)?,
    })
}
