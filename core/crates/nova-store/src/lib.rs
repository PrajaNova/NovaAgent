mod memory;
mod notes;
mod sqlite;

pub use memory::{MemoryRecord, MemoryStore};
pub use notes::{NoteRecord, NotesStore};
pub use sqlite::StoreError;
