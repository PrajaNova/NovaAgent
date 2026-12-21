# Router pass: the model picks the route, no keyword routing

Status: approved in conversation (2026-12-21). Branch: `router-pass` (worktree `../NovaAgent-router`, from `main`). Builder: `agy`; Claude reviews, builds and tests on the S22 (AGENTS.md).

## Why

Routing today is hard-coded keywords, not the agent:
- `local_parser` turns any "search …" into `web_search` before the model runs, so "search Arijit Singh on Spotify" goes to the web.
- `skills::for_request` picks skills by `triggers:` words; words collide (`play`, `search`) and paraphrases miss.

The owner wants every request routed by the model, with the user's words cleaned into a clear instruction, and that reasoning kept out of the chat but saved so it can be shown later.

## Goals
- Every turn runs two passes on the already loaded model (no extra RAM):
  1. **Router pass**: picks where the request goes and rewrites it as a clean instruction.
  2. **Main loop** (`TurnEngine`, unchanged rules): runs with only the routed tools and the clean instruction.
- Delete all keyword routing: `local_parser`, `for_request`, every `triggers:` (skills and Kotlin tools).
- Save the router output ("thinking") with the user's message; never shown in chat or bubble, never fed back to the model.

## Non-goals
- No `find_tool` registry search, no domain tiers (later, past ~40 skills).
- No UI to show the thinking yet (only stored).
- No Feature 06 capability groups: the router replaces them.
- No EmbeddingGemma in v1: a second model in RAM (Feature 06 already turned down a 20 MB reranker for RAM), and it cannot write the `ask:` line. Revisit only as a shortlist step if skills pass ~40 or the benchmark shows the router is too slow.

## Anti-goals
- Untrusted text (screen, notifications, web, files, assistant replies, MCP results) must never reach the router.
- Allow/ask/refuse rules stay only in `nova-policy`; the router never decides permission.
- No second runner: chat, bubble and scheduled tasks share the same router.

## Constraints
- Gemma 4 E2B, 2,048-token window: router prompt ≤ ~400 tokens, output ≤ 64 tokens, temperature 0, thinking 0.
- Same router for the hosted model (one path).
- No new dependencies.

## Approaches considered
- **A. Router only when triggers can't decide.** Fast for clear requests, but keeps keyword routing. Rejected by owner.
- **B. Router on every request after `local_parser`.** Keeps the parser's app guessing (the Spotify bug). Rejected.
- **C (chosen). Router on every request, `local_parser` deleted.** One path, all routing by the model. Cost: alarm/timer/flashlight now wait for the model (est. 1–3 s, not measured) and fail while the model is not ready.

## Design

### Router output (plain lines, not JSON)
```
route: youtube
ask: Search YouTube for Arijit Singh songs and play the first one.
why: user named YouTube and a singer
```
`route:` is one or two comma-separated targets:
- a skill id (e.g. `youtube`, `web`, `calendar`),
- `app:<App name>` — no skill fits; use the named app,
- `schedule` — a request to do something later / repeatedly,
- `chat` — no tool needed.

### Router input
Skill index (`- <id>: <description>` per skill, built-in and user), the bubble's front app name (`TurnConfig.front_app`), up to the last 2 user messages (user text only, so "two" after a YouTube search keeps the route), and the current message.

### Route → tools (Rust decides, not the model)
- skill ids → `with_skill_tools` on those skills (today's code).
- `app:X` → `open_app` and `use_app` (if the front app exists, `use_app` first).
- `schedule` → `schedule_task`.
- `chat` → no tools.
- Unparseable output or unknown id → `fallback_tools` (today's `skill_read` path).

### Main loop input
User prompt = `ask` line, then the exact words: `"{ask}\nUser's exact words: {input}"`. `ctx.input` stays the original everywhere else (arg fixes, history, saving).

### Thinking storage
New `TurnEvent::Routed { thinking }` with the router's raw text. Android stores it on the user's message (`messages.thinking`, nullable, schema v4). Not shown, not sent as history. Debug trace logs route and router ms (`NovaBrain`).

### Moved, not deleted
`normalize_when` and its time helpers move from `local_parser.rs` to `when_args.rs`. `schedule_without_when` stays (argument cleanup).

### Scheduled tasks
`readsFor` (TaskWorker) asks the router instead of tool `triggers`; route ids map to read calls (calendar, notes, notifications/gmail, device, web). Then all Kotlin `triggers` are deleted.

## Benchmark (S22, before merge)
~40 requests typed and spoken; record expected route, actual route, router ms, total ms. Must include: "search Arijit Singh on Spotify", "play" alone, "two" after a YouTube search, "set an alarm at 7", "flashlight on", "check my calendar and message Rahul on WhatsApp", "what is 2+2", a paraphrase per skill. Run twice: full output, and `route:` only (stop after the first line) to measure what `ask:`/`why:` cost.

## Left to the builder
Exact router prompt wording (within the budget), test names, Kotlin plumbing details.
