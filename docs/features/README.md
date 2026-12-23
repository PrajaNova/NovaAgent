# Draco feature docs

Each file is one feature: why, how Mika (or another reference) does it, our design, safety, prerequisites. We build them one at a time, in the order below. Mika's documents were read, not its code; verify before copying. AnythingLLM Mobile (features 21 to 23) is GPL-3.0: copy ideas only, never code.

## To build, in order

Goal: Gemma 4 E2B operating the apps on the phone.

| # | Feature | Status | Why this position |
|---|---|---|---|
| 03 | [Screen control](03-accessibility-screen-control.md) | **in progress** | the task loop is the core of the goal |
| 27 | [Voice bubble over other apps](27-voice-bubble.md) | **in progress** | quick spoken commands in any app |
| 32 | [Voice quality: short spoken replies, Moonshine, Supertonic, one voice pack](32-voice-quality.md) | **plan** | voice should feel like talking to a person |
| 33 | [ScreenReader: clean screen list, YouTube search-and-pick, WhatsApp read-and-send](33-screen-reader.md) | **built** (known issues listed) | the model can't pick the right item on busy screens |
| 34 | [Skills: built-in skills (was 04), app skills (was 05), skill builder, hero routing, edge-case learning](34-skill-builder-and-learning.md) | **draft** (built-in skills built; user skills and phone check open) | user-authored playbooks, 2-tier routing, learn from corrections, prepare-and-ask triage |
| 35 | [Native tool calling with llama.cpp](35-native-tool-calling.md) | **built** | the model's tool calls were dropped; llama.cpp parses them natively |
| 36 | [Prompt reuse, stable system prompt, tool keywords](36-prompt-reuse.md) | **built** | stop re-reading the whole prompt on every model call |
| 37 | [Today's date in the system prompt, `get_time` tool](37-date-and-get-time.md) | **built** | stop the model answering the `Now:` line instead of the user |
| 38 | [WhatsApp that remembers the chat](38-whatsapp-context.md) | **built** | follow-ups without repeating the chat, newest-first reads, no fake send claims, 60 s confirm |
| 39 | [App tools: one WhatsApp tool, the code does the work](39-app-tools.md) | **built** | send, read, summarize, reply and unread; the model only fills in parameters; WhatsApp send and reply run without asking for now |
| 40 | [Send safety](40-send-safety.md) | planned | bring back a safe check for WhatsApp sends (undo window, per-contact allow, ...) |
| 41 | [NovaAgent for macOS (SwiftUI on the Rust core)](41-mac-app.md) | **built** (Mac test pending) | native Mac app sharing the Rust core, policy, and stores |
| 42 | [Faster turns (stable tool list, saved prompt memory, model stays loaded)](42-faster-turns.md) | **built, phone-tested** (round 2 still slow) | cut prefill waits; keep prompt cache on disk and model loaded while bubble is on |
| 43 | [Reply stats in chat](43-reply-stats.md) | **built, phone-tested** | shows tokens, tok/s, and llama.cpp time under each on-device reply |
| 44 | [A fast round after `search_tools`](44-fast-round-two.md) | **built, phone-tested** (fast mode off) | result-line fixes and `skill_read` scoping; callable modes failed held-out gate so `Shown` is kept |
| 45 | [A shorter round after `search_tools`](45-short-round-two.md) | **built, phone-tested** | skill tools wait for `skill_read`, 2 tool hits, app names find `open_app`; torch round 2 1404 → 983 tokens |
| 09 | [Scheduled tasks: times, named routines (was 08), conditions](09-scheduled-tasks.md) | **time tasks built**; routines and conditions planned | phone checks first: a night of Doze, a reboot |
| 11 | [Action gate and untrusted tags](11-risk-gate-and-untrusted-tags.md) | partly built | before the loop is used for real |
| 18 | [Hand back to the user](18-hand-back-to-user.md) | with 03 | logins, OTPs, payments |
| 21 | [Tool-loop limits](21-tool-loop-limits.md) | one item, with 03 | end with an answer |
| 17 | [Run records](17-run-records-and-replay-viewer.md) | small | shows why a task failed |
| 24 | [Move memory between phones, refine it on the Mac](24-memory-transfer-and-mac-refine.md) | planned | after 07 has real memories in it |
| 14 | [Check numbers and names](14-answer-evidence-sources.md) | small | fewer wrong answers |
| 10 | ["What did I miss?"](10-notification-triage.md) | partly built (plan 2026-12-23) | reading and replying work; next: hide OTPs and banking, grouped summary in code |
| 12 | [Correct a running task](12-steer-a-running-task.md) | after 03 | long tasks only |
| 26 | [Widgets made by Claude](26-widgets-made-by-claude.md) | replaced | now a separate app, not part of Draco |

## Done

| # | Feature | Still to check on the phone |
|---|---|---|
| 01 | [LiteRT-LM native tool calling](01-litertlm-native-tool-calling.md) | |
| 02 | [Model memory requirements](02-model-memory-requirements.md) | |
| 07 | Memory: facts from the user's own words (`fact_finder.rs`, `nova-store` memory, `ChatMemory.kt`, Settings > Memory); doc removed 2026-12-23, in git history | long everyday use; prompt reuse once facts pass 1,500 characters |
| 22 | [Create files](22-create-files.md) | `create_file` |
| 23 | [Tool review vs AnythingLLM Mobile](23-tool-review-vs-anythingllm-mobile.md) | `fetch_page` |
| 25 | Attach photos, files and scans | Scan paper (camera), real paper and handwriting, scans of several pages |

## Dropped (2026-12-16)

Numbers are not reused; the old docs are in git history.

- 13 Front desk and workers: one task loop is enough with one model.
- 15 Mini apps: unrelated to the goal.
- 16 Plugins and MCP: more risk, no clear use yet.
- 19 Background virtual screen: unproven on Android 16.
- 20 Model browser and fit badge: the plan is E2B, and adding by link works.
- 06 Capability groups (2026-12-23): replaced by `search_tools` (owner decision: no router); the prompt starts with 6 core tools and a search adds at most 2.

Merged (2026-12-23): 04 Skills as text files and 05 App knowledge files are now part of 34; 08 Named routines is part of 09.

Rules for every feature: tools stay one file each (`agent/tools/`), outward actions keep their confirm card, text from outside the phone is untrusted, and each change is built test-first and checked on the phone with real, variable requests (not fixed prompts).
