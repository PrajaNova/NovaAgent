use std::fmt::Write;
use std::path::Path;
use std::sync::Mutex;

use rusqlite::{params, Connection, OptionalExtension};
use sha2::{Digest, Sha256};

use crate::sqlite::{open_and_init, open_in_memory_and_init, SchemaSpec, StoreError, TableSpec};

const EMBED_CACHE_SCHEMA: SchemaSpec = SchemaSpec {
    version: 1,
    identity_hash: "8c4e1a9d2f7b6e3c5a0d8f2e1b4c7a90",
    tables: &[TableSpec {
        name: "embed_cache",
        create_sql: "CREATE TABLE IF NOT EXISTS `embed_cache` (`key` TEXT NOT NULL, `vec` BLOB NOT NULL, PRIMARY KEY(`key`))",
        expected_columns: &[("key", "TEXT", 1, 1), ("vec", "BLOB", 1, 0)],
    }],
    migrate: None,
};

/// Returns `sha256(model_id + "\n" + text)` as lowercase hex.
pub fn cache_key(model_id: &str, text: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(model_id.as_bytes());
    hasher.update(b"\n");
    hasher.update(text.as_bytes());
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(digest.len() * 2);
    for b in digest {
        let _ = write!(&mut hex, "{b:02x}");
    }
    hex
}

fn encode_vec(vec: &[f32]) -> Vec<u8> {
    let mut bytes = Vec::with_capacity(vec.len() * 4);
    for &v in vec {
        bytes.extend_from_slice(&v.to_le_bytes());
    }
    bytes
}

fn decode_vec(bytes: &[u8]) -> Option<Vec<f32>> {
    if !bytes.len().is_multiple_of(4) {
        return None;
    }
    Some(
        bytes
            .as_chunks::<4>()
            .0
            .iter()
            .map(|&c| f32::from_le_bytes(c))
            .collect(),
    )
}

/// SQLite cache mapping `sha256(model_id + "\n" + text)` to little-endian `f32` vector bytes.
pub struct EmbedCacheStore {
    conn: Mutex<Connection>,
}

impl EmbedCacheStore {
    pub fn open(path: impl AsRef<Path>) -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_and_init(path.as_ref(), &EMBED_CACHE_SCHEMA)?,
        })
    }

    pub fn open_in_memory() -> Result<Self, StoreError> {
        Ok(Self {
            conn: open_in_memory_and_init(&EMBED_CACHE_SCHEMA)?,
        })
    }

    fn lock(&self) -> Result<std::sync::MutexGuard<'_, Connection>, StoreError> {
        self.conn
            .lock()
            .map_err(|e| StoreError::Sqlite(e.to_string()))
    }

    pub fn get(&self, model_id: &str, text: &str) -> Result<Option<Vec<f32>>, StoreError> {
        let key = cache_key(model_id, text);
        let conn = self.lock()?;
        let blob: Option<Vec<u8>> = conn
            .query_row(
                "SELECT `vec` FROM embed_cache WHERE `key` = ?1",
                params![key],
                |row| row.get(0),
            )
            .optional()?;
        Ok(blob.and_then(|b| decode_vec(&b)))
    }

    pub fn put(&self, model_id: &str, text: &str, vec: &[f32]) -> Result<(), StoreError> {
        let key = cache_key(model_id, text);
        let bytes = encode_vec(vec);
        self.lock()?.execute(
            "INSERT INTO embed_cache (`key`, `vec`) VALUES (?1, ?2) \
             ON CONFLICT(`key`) DO UPDATE SET `vec` = excluded.`vec`",
            params![key, bytes],
        )?;
        Ok(())
    }

    pub fn get_many(
        &self,
        model_id: &str,
        texts: &[String],
    ) -> Result<Vec<Option<Vec<f32>>>, StoreError> {
        let conn = self.lock()?;
        let mut stmt = conn.prepare("SELECT `vec` FROM embed_cache WHERE `key` = ?1")?;
        let mut out = Vec::with_capacity(texts.len());
        for text in texts {
            let key = cache_key(model_id, text);
            let blob: Option<Vec<u8>> =
                stmt.query_row(params![key], |row| row.get(0)).optional()?;
            out.push(blob.and_then(|b| decode_vec(&b)));
        }
        Ok(out)
    }

    pub fn put_many(&self, model_id: &str, items: &[(&str, &[f32])]) -> Result<(), StoreError> {
        if items.is_empty() {
            return Ok(());
        }
        let mut conn = self.lock()?;
        let tx = conn.transaction()?;
        {
            let mut stmt = tx.prepare(
                "INSERT INTO embed_cache (`key`, `vec`) VALUES (?1, ?2) \
                 ON CONFLICT(`key`) DO UPDATE SET `vec` = excluded.`vec`",
            )?;
            for &(text, vec) in items {
                let key = cache_key(model_id, text);
                let bytes = encode_vec(vec);
                stmt.execute(params![key, bytes])?;
            }
        }
        tx.commit()?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cache_round_trip_and_key_separation() {
        assert_ne!(cache_key("m1", "hello"), cache_key("m2", "hello"));
        assert_ne!(cache_key("m1", "hello"), cache_key("m1", "world"));

        let store = EmbedCacheStore::open_in_memory().unwrap();
        assert_eq!(store.get("bge", "flashlight").unwrap(), None);

        let v1 = vec![0.25_f32, -0.5, 0.75, 1.0];
        let v2 = vec![0.0_f32, 0.6, 0.8, -0.125];
        store.put("bge", "flashlight", &v1).unwrap();
        assert_eq!(store.get("bge", "flashlight").unwrap(), Some(v1.clone()));
        assert_eq!(store.get("other", "flashlight").unwrap(), None);

        store
            .put_many(
                "bge",
                &[("timer", v2.as_slice()), ("flashlight", v2.as_slice())],
            )
            .unwrap();
        let got = store
            .get_many(
                "bge",
                &[
                    "flashlight".to_string(),
                    "timer".to_string(),
                    "missing".to_string(),
                ],
            )
            .unwrap();
        assert_eq!(got, vec![Some(v2.clone()), Some(v2), None]);
    }
}
