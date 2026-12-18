# Feature 7: Memory from the user's own words

Status: built (2026-12-16) in `app/src/main/java/com/prajanova/agent/memory/`. The code differs from the idea below:
- `FactFinder` asks the model for `key: fact` lines after a turn, from the user's message only, and drops any fact with words the user didn't say.
- A fact replaces an older one only when both are about the same subject; facts that merely share a key are both kept.
- All facts go into the prompt while they fit (1,500 characters), else health facts first, then word overlap, then newest. No BM25, kinds or pins.
- Long chats: the newest 6 to 12 messages are sent, and older ones become short notes (the latest 4 are kept, in RAM only).
- View and delete in Settings > Memory; "forget ..." in the chat asks first. Passwords, PINs and card numbers are never stored.
- Measured on the S22 Ultra with Gemma 4 E2B: see `LongChatTest` (debug builds).

Original idea, copied from Mika (2026-12-16):
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; NovaAgent runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
NovaAgent remembers facts, preferences and procedures the user states ("my parking spot is B2", "I like short answers", "when I say gym mode, turn on DND and play my playlist") and brings the relevant ones back into the prompt.

## Mika reference
`core/learn/memory/`: `MemoryKind` fact / preference / procedure, `MemoryStore`, `MemoryExtractor`, `MemoryIndex` (BM25). Memories are extracted **only from the user's own words**, never from web or tool text. A small memory is injected whole; a large one only pinned and relevant items.

## Design
- Room table `memory(id, kind, text, createdAt, pinned)`; `remember` / `forget` / `list_memories` tools (explicit, with a confirm card for forget).
- Extraction: a short model pass after a turn that contains "remember", "my X is", "always", "never" (keyword gate first, so most turns pay nothing).
- Retrieval: a small BM25 over memory text (no embedding model needed to start); inject the top 3 (<= 150 tokens) when relevant.
- Source rule: only text typed or spoken by the user is stored; text from files, search or screens never is (taint rule).

## Safety
Memory view and delete in Settings; export excluded from backups by default; never stores secrets (a pattern filter for numbers that look like cards, OTPs, passwords).

## Prerequisites
None. Pairs well with the morning briefing (04).

## Open questions
Embeddings later (EmbeddingGemma on LiteRT) if BM25 misses paraphrases.
