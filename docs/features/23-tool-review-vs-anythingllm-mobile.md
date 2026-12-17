# Feature 23: Built-in tool review against AnythingLLM Mobile

Status: done (2026-12-16): all four new tools are built. Phone checks pending for `create_file` and `fetch_page`.
Reference: `Mintplex-Labs/anythingllm-mobile`, **GPL-3.0 and TypeScript/React Native**, so nothing here can be pasted into our Kotlin app; we copy the idea and write our own. Their registry (`ToolsManager/tools/index.ts`) lists 14 tools. **I read only 2 of the 14 implementations** (`webSearch`, `openInApp`); the rest are judged from their names and the README, so check before building.

## Verdict
We already cover 8 of their 14. We should not copy their tools; we should add the 4 we lack and improve 3 of ours with their tricks.

## Tool by tool

| Their tool | Our tool | Gap or improvement |
|---|---|---|
| `webSearch` (read): calls a search API, keeps top 4 results, returns them to the model with citations, errors become a plain "no results" string | `web_search` returns the top 4 Brave results | **Built 2026-12-16.** Owner accepted a search service (Brave). `web_search` no longer opens the browser: it calls the Brave API (`BraveSearch.kt`), returns the top 4 (title, snippet, citation URL) to the model, and any error/empty/missing-key collapses to "No results" / "Web search isn't set up". The token lives in the git-ignored `.env` (`brave_token`), read into `BuildConfig.BRAVE_TOKEN` by `app/build.gradle.kts`; never hardcoded. The query does leave the phone. Pairs with [14 evidence](14-answer-evidence-sources.md) via the citation URLs. |
| `webScraping` (not read) | `fetch_page` | **Built 2026-12-16.** `fetch_page(url)`: okhttp GET, HTML→text, cap 8000, tag untrusted; refuses non-http(s), localhost and private addresses (`urlBlockReason`) plus a redirect-hop guard. |
| `getLocation` (not read) | none | **Skip.** Owner rule: no location permission. |
| `getCurrentTime` (not read) | `now` is passed to every tool | Check the system prompt in `Prompts.kt` states date and time, so no tool is needed. |
| `summarize` (not read) | skill `summarize_content` | Covered. |
| `createScheduledJob` (not read) | none | Feature [09](09-scheduled-and-triggered-tasks.md). |
| `createTextFile`, `createPdfFile`, `createDocxFile`, `createPptxPresentation` (not read) | `create_file` | **Built 2026-12-16** (Feature [22](22-create-files.md)): `create_file(name, kind: txt\|md\|pdf, content)` into `Documents/NovaAgent/`. docx/pptx still skipped (library cost). |
| `draftEmail` (not read) | `send_email` | Covered (opens mail app, owner taps send). |
| `draftText` (not read) | `message` | Covered. |
| `calendarEventCreation` (not read) | `add_event` | Covered. |
| `calendarEventReading` (not read) | `read_calendar` | **Built 2026-12-16, phone-verified.** `read_calendar(today\|tomorrow\|week)`. Needs `READ_CALENDAR`. Output capped at 20 and tagged untrusted (event titles come from other people). Makes "what's on today" and the morning briefing real. |
| `setReminder` (not read) | `remind` | Covered. Theirs is added on Android only. |
| `openInApp` (read): enum action (navigate, find_place, play_music, call, watch_video, open_app) + query; shows a card the user taps; model cannot supply a URL; checks the target app exists; returns early in unattended runs | `navigate`, `media`, `open_link`, `open_app`, `call` | Ours is the same idea split into several tools. Keep ours. **Take two things:** the app-exists check before showing a card (we have `resolves` in `intentStep`, so already done), and "hidden from scheduled runs" for [09](09-scheduled-and-triggered-tasks.md). |

## Our tools they do not have
Notes (4), file find/read/open/delete, device info, toggles, notification read/reply, the 5 accessibility screen tools, alarm, timer, flashlight, settings, skill_read. Their app is a chat agent; ours operates the phone.

## New tools to build, in order
1. ~~`read_calendar`: smallest, unlocks the briefing.~~ **Done 2026-12-16, phone-verified.** `read_calendar(range: today|tomorrow|week)`; needs `READ_CALENDAR`; output capped at 20 events and wrapped `<untrusted source="calendar">`; read-only + tainting in `PhoneBrain`. (`CalendarRead.kt`, `ReadCalendarTool.kt`.)
2. ~~`create_file` ([22](22-create-files.md)).~~ **Done 2026-12-16** (unit-tested; phone check pending). `create_file(name, kind: txt|md|pdf, content)` → MediaStore into `Documents/NovaAgent/`, name sanitised, no overwrite (`-2` suffix), content capped, PDF via built-in `PdfDocument`. (`CreateFile.kt`, `CreateFileTool.kt`.)
3. ~~`fetch_page`: needs the untrusted-text rules first ([11](11-risk-gate-and-untrusted-tags.md)).~~ **Done 2026-12-16** (unit-tested; phone check pending). `fetch_page(url)` → okhttp GET, HTML→text, capped 8000 chars, wrapped `<untrusted source="url">`, read-only + tainting. SSRF: `urlBlockReason` refuses non-http(s), localhost, private/link-local IPs and bare/`.local` hosts; a redirect-hop interceptor re-blocks internal hosts. Interim untrusted handling (feature 11 still pending), as with web_search. (`PageFetch.kt`, `FetchPageTool.kt`.)
4. ~~In-app web search results: only if the owner accepts a search service.~~ **Done 2026-12-16** (Brave). Since [11](11-risk-gate-and-untrusted-tags.md) is not built yet, the interim untrusted handling is: results are wrapped `<untrusted source="web">…</untrusted>` with a one-line prompt note, and `web_search` joined `READ_ONLY_TOOLS` (runs card-free, no tap) and `TAINTING_TOOLS` (its web text taints later outward actions in the turn) in `PhoneBrain`, leaving `OUTWARD_TOOLS` as just `navigate`. Feature 11 should fold this into the structural gate.

## Tests
Each new tool follows the repo rule: one file in `agent/tools/`, added to `ALL_TOOLS`, built test-first, checked on the phone.
