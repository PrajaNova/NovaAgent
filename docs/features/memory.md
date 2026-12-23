# Memory

## Built
- `fact_finder.rs` saves facts from the user's own words only, and drops facts with words the user didn't say. Passwords, PINs, OTPs and card numbers are never stored.
- Facts are kept in `nova-store` (`memory.rs`). All go into the system prompt while they fit (1,500 characters; a third of that on a 2,048-token window), health facts first.
- Long chats send the newest messages; older ones become short notes in RAM.
- Settings > Memory views and deletes facts; "forget ..." asks first. `allowBackup` is off.

## To build

### 1. Keep prompt reuse when facts don't fit
Past 1,500 characters, the facts picked depend on each question, so the system prompt changes every turn and the saved prompt can't be reused. When facts don't fit, pick a fixed set instead (health first, then newest), sorted by key as today.

### 2. Export and import
Settings > Memory: Export and Import through Android's file picker, so a new phone doesn't start empty.
- JSON (`format`, `version`, `memories: key, text, updatedAt`), encrypted with a passphrase the user types. A lost passphrase can't be recovered; say so.
- Import merges by the same rule as saving (same key and subject: newer wins) and shows what will change first. The file is untrusted: check format, size and count.

## Not doing
BM25 or embedding search, memory kinds and pins, `remember` and `list_memories` tools, refining memory with a Mac model, Wi-Fi sync.
