# Feature 24: Move memory between phones, and refine it on the Mac

Status: planned (owner, 2026-12-16). Not built. Builds on the memory in `app/src/main/java/com/prajanova/agent/memory/`.

## Summary
1. Export NovaAgent's memories to one file and import it on another phone.
2. Let a large model on the owner's Mac tidy the same file: merge duplicates, fix keys, spot contradictions. The owner approves the changes on the phone.

One file format serves both, so the export comes first.

## Today
- Memories are rows `key, text, updatedAt` in `memory.db` (Room). The chat summary is in RAM only and is not exported.
- `android:allowBackup="false"`, so a new phone starts empty. Uninstalling deletes everything.

## Step 1: export and import
- Settings > Memory: "Export" and "Import", through Android's file picker (no storage permission needed).
- JSON: `{"format":"draco-memory","version":1,"exportedAt":...,"memories":[{"key","text","updatedAt"}]}`.
- The file holds health, family and location facts: encrypt it with a passphrase the owner types (AES-GCM, key derived with PBKDF2). There is no way back if the passphrase is lost; say so.
- Import merges. Same text: skip. Same key and same subject: the newer `updatedAt` wins. Same key, different subject: keep both (the rule `ChatMemory.slot` uses now). Show what will change before writing.
- Treat the file as untrusted: check the format and version, cap the size and count, and neutralise prompt markup as for other text.

## Step 2: refine on the Mac
- A small script on the Mac reads the export and asks a local large model (Ollama, LM Studio or MLX; nothing leaves the Mac) for a list of proposed changes: merge, rename key, reword, mark as outdated. It never returns a replacement file.
- Code checks each proposal: a reworded or merged fact may only use words from the facts it came from (the check `FactFinder.parse` uses now). Health facts are never dropped by the model.
- The phone shows old and new for each change; the owner accepts or rejects. Nothing is deleted without a tap.

## Later
- Sync over home Wi-Fi instead of moving a file. Deletions then need a record, or a deleted memory comes back from the other device.
- Vector search: the Mac could compute embeddings, but the phone must embed each question with the same model, so it needs that model anyway. Start with plain Kotlin comparison over a few hundred vectors; sqlite-vec only for thousands of items (past chats, files). It needs a bundled SQLite, since Android's own can't load extensions.

## Open questions
- Which Mac model, and how much memory does the Mac have?
- Should the original message be kept beside each fact, so the Mac has more to work with? It improves refining but stores more private text on the phone.
