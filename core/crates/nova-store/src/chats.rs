use std::path::Path;
use std::sync::Mutex;

use rusqlite::{params, Connection};

use crate::sqlite::{open_and_init, open_in_memory_and_init, SchemaSpec, StoreError, TableSpec};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChatRecord {
    pub id: String,
    pub title: String,
    pub updated_at: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MessageRecord {
    pub chat_id: String,
    pub position: i32,
    pub from_user: bool,
    pub text: String,
    pub attachment: Option<String>,
    pub from_file: bool,
}

const CHATS_SCHEMA: SchemaSpec = SchemaSpec {
    version: 1,
    identity_hash: "7a7bfa0731c666f4b0cda0bbc6447671",
    tables: &[
        TableSpec {
            name: "chats",
            create_sql: "CREATE TABLE IF NOT EXISTS `chats` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            expected_columns: &[
                ("id", "TEXT", 1, 1),
                ("title", "TEXT", 1, 0),
                ("updatedAt", "INTEGER", 1, 0),
            ],
        },
        TableSpec {
            name: "messages",
            create_sql: "CREATE TABLE IF NOT EXISTS `messages` (`chatId` TEXT NOT NULL, `position` INTEGER NOT NULL, `fromUser` INTEGER NOT NULL, `text` TEXT NOT NULL, `attachment` TEXT, `fromFile` INTEGER NOT NULL, PRIMARY KEY(`chatId`, `position`), FOREIGN KEY(`chatId`) REFERENCES `chats`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            expected_columns: &[
                ("chatId", "TEXT", 1, 1),
                ("position", "INTEGER", 1, 2),
                ("fromUser", "INTEGER", 1, 0),
                ("text", "TEXT", 1, 0),
                ("attachment", "TEXT", 0, 0),
                ("fromFile", "INTEGER", 1, 0),
            ],
        },
    ],
    migrate: None,
};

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
        let mut stmt =
            conn.prepare("SELECT id, title, updatedAt FROM chats ORDER BY updatedAt DESC, id")?;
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
            "SELECT chatId, position, fromUser, text, attachment, fromFile \
             FROM messages WHERE chatId = ?1 ORDER BY position ASC",
        )?;
        let rows = stmt.query_map(params![chat_id], |row| {
            Ok(MessageRecord {
                chat_id: row.get(0)?,
                position: row.get(1)?,
                from_user: row.get::<_, i32>(2)? != 0,
                text: row.get(3)?,
                attachment: row.get(4)?,
                from_file: row.get::<_, i32>(5)? != 0,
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
            "INSERT INTO chats (id, title, updatedAt) VALUES (?1, ?2, ?3) \
             ON CONFLICT(id) DO UPDATE SET title = excluded.title, updatedAt = excluded.updatedAt",
            params![chat.id, chat.title, chat.updated_at],
        )?;
        tx.execute("DELETE FROM messages WHERE chatId = ?1", params![chat.id])?;
        {
            let mut stmt = tx.prepare(
                "INSERT INTO messages (chatId, position, fromUser, text, attachment, fromFile) \
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            )?;
            for m in messages {
                stmt.execute(params![
                    m.chat_id,
                    m.position,
                    i32::from(m.from_user),
                    m.text,
                    m.attachment,
                    i32::from(m.from_file),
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

    pub fn search(&self, q: &str) -> Result<Vec<ChatRecord>, StoreError> {
        let conn = self
            .conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))?;
        let mut stmt = conn.prepare(
            "SELECT id, title, updatedAt FROM chats \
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
    })
}
