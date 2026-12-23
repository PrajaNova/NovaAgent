# One `youtube` Tool Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. In this repo `agy` writes the code (AGENTS.md); Claude reviews, builds and tests on the phone.

**Goal:** Replace `search_youtube` and `play_youtube` with one `youtube` tool whose `action` is `search`, `list`, `play`, `pause` or `back`.

**Architecture:** Same pattern as `whatsapp`: one spec in `nova-brain`, per-action policy keys (`youtube.<action>`) in `nova-policy`, one Android `AgentTool` in `host/apptools/youtube/` that switches on `action`. Code navigates YouTube and writes the reply; the turn loop speaks the tool's text as the reply.

**Tech Stack:** Rust (nova-policy, nova-brain), Kotlin (Android host), Markdown skills.

**Spec:** `docs/superpowers/specs/2026-12-23-youtube-tool-design.md`

## Global Constraints
- Policy lives only in `nova-policy`. No new dependencies.
- Rust from the repo root: `cargo fmt`, `cargo clippy --all-targets -- -D warnings`, `cargo test` pass before review.
- No `search_youtube`/`play_youtube` left anywhere in code, skills or tests (grep must be empty outside `docs/superpowers/` and git history).
- Reply wording kept verbatim from today: `"Top two: A, and B. Which one should I play?"`, `"I found A. Should I play it?"`, `"Playing A"`, `"I couldn't start A."`.
- New texts verbatim: `YOUTUBE_NOT_OPEN = "YouTube isn't open."`, `YOUTUBE_PAUSED = "Paused."`, `YOUTUBE_RESUMED = "Playing."`, `YOUTUBE_WENT_BACK = "Went back."`, `YOUTUBE_NOTHING_LISTED = "I can't see any videos on this YouTube screen."`.
- Kotlin unit tests: port the existing ones to the new tool; new Android behaviour is proven on the phone (AGENTS.md: phone first).
- Night rule (22:00–08:00 phone time): no playing media in phone tests.

## Review Focus
1. `back` when YouTube is not in front must not press Back: reply `"YouTube isn't open."` (Task 3 test `backRefusedWhenYouTubeNotInFront`).
2. `play` with an `index` after `list` (no query stored) must find the card on the current screen and never reopen a search with a null query (Task 3 test `playAfterListUsesScreenNotSearch`).
3. `play` with no `index` and no earlier list must resume, not refuse with "Search YouTube first" (Task 3 test `playWithoutIndexResumes`).
4. `list` on a YouTube screen with no video cards (settings, a playing video with no up-next) must say `YOUTUBE_NOTHING_LISTED` and clear the stored list so a stale "play 2" can't hit an old title (Task 3 test `listWithNoVideosClearsList`).
5. Model passes `index` as a string ("2") or an unknown action ("resume"): `"2"` must still play item 2; unknown action → `invalid("unknown action")`, and policy for `youtube.resume` falls back to base `youtube` (Outward, asks) (Task 1 test `unknown_youtube_action_asks`, Task 3 test `unknownActionIsInvalid`).

---

### Task 1: Policy keys for `youtube`

**Files:**
- Modify: `packages/nova-policy/src/lib.rs`

**Interfaces:**
- Produces: `ACTION_TOOLS = ["whatsapp", "youtube"]`; `pub const YOUTUBE_ALWAYS_RUN: &[&str] = &["youtube.play", "youtube.pause", "youtube.back"];` `TOOL_TABLE` rows `youtube.search`, `youtube.list` (ReadsUserData), `youtube.play`, `youtube.pause`, `youtube.back` (Harmless), `youtube` (Outward). Rows `search_youtube`, `play_youtube` removed.

- [ ] **Step 1: Rewrite the tests.** Replace `play_youtube_runs_even_when_tainted` with `youtube_play_pause_back_run_even_when_tainted` (for each key in `YOUTUBE_ALWAYS_RUN`, each of the four tainted/attachment × Brain/Bubble contexts → `Decision::Run`). In the taint test replace `search_youtube`/`play_youtube` asserts with: `taints_turn("youtube.search")`, `taints_turn("youtube.list")`, `!taints_turn("youtube.play")`, `!taints_turn("youtube.back")`. Add `policy_key("youtube", Some(" List "))  == "youtube.list"`. Add `unknown_youtube_action_asks`: `decide("youtube.resume", ctx(false,false,TurnSource::Brain)) == Decision::AskFirst`. Add `"youtube"` to any test that lists every Outward/ACTION tool (line ~362, ~629) the way `"whatsapp"` is.
- [ ] **Step 2:** `cargo test -p nova-policy` → FAIL (unknown keys).
- [ ] **Step 3:** Make the table/const changes above; in `decide`, replace `if tool == "play_youtube"` with `if YOUTUBE_ALWAYS_RUN.contains(&tool)`; update the doc comment (owner decision 2026-12-21 carried to the three keys, 2026-12-23).
- [ ] **Step 4:** `cargo test -p nova-policy` → PASS.
- [ ] **Step 5:** Commit `Policy: youtube.<action> keys replace search_youtube and play_youtube`.

### Task 2: Brain spec, tool search, turn loop, skill

**Files:**
- Modify: `packages/nova-brain/src/tool_specs.rs`, `packages/nova-brain/src/search_tools.rs`, `packages/nova-brain/src/turn/tools.rs`, `packages/nova-brain/src/turn/mod.rs` (tests), `packages/nova-brain/tests/round2_fixtures.rs`, `packages/runtime-llamacpp/tests/round2_quality.rs`, `packages/skills/youtube/SKILL.md`

**Interfaces:**
- Consumes: Task 1 keys.
- Produces: spec `youtube` with `enum_p("action", "What to do", &["search","list","play","pause","back"], true)`, `str_p("query", "Search words, for search", false)`, `int_p("index", "Number from the list, for play. Leave empty to resume", false)`. Description: `"YouTube: search videos, list the videos on screen, play one by its number (or resume), pause, or go back. Reply with the tool's text."`

- [ ] **Step 1: Tests.** In `turn/mod.rs` rename the two tests to `youtube_search_returns_tool_result_directly_and_taints_turn` (call `tc("youtube", r#"{"action":"search","query":"lofi"}"#)`) and `youtube_play_error_returns_tool_result_directly_without_taint` (`{"action":"play","index":1}`); same assertions. Add `youtube_list_returns_tool_result_directly_and_taints_turn` (`{"action":"list"}`, one LLM request, text == tool text, `ReplyTainted` present). Fixture `h2_youtube`: `expected_tool: "youtube"`; quality check: `tool_name == "youtube"` and action is `search` with query containing `lofi`, or `play` with an index.
- [ ] **Step 2:** `cargo test -p nova-brain` → FAIL.
- [ ] **Step 3:** Replace the two specs with the `youtube` spec; replace the two `search_tools` rows with `("youtube", &["youtube", "video", "watch", "pause", "back"])`; in `turn/tools.rs` change `matches!(call.tool.as_str(), "search_youtube" | "play_youtube")` to `call.tool == "youtube"`. Rewrite `SKILL.md`: `tools: youtube, open_link`, steps exactly as the spec's Skills section, keeping the "Never tap Subscribe, Join, Buy or a sign-in prompt." line.
- [ ] **Step 4:** `cargo fmt && cargo clippy --all-targets -- -D warnings && cargo test` → all PASS; `grep -rn "search_youtube\|play_youtube" packages` → empty.
- [ ] **Step 5:** Commit `Brain: one youtube tool spec and skill`.

### Task 3: Android `apptools/youtube/`

**Files:**
- Create: `apps/android/app/src/main/java/com/prajanova/agent/host/apptools/youtube/YouTubeTool.kt`, `.../youtube/YouTubeFlows.kt`
- Move: `host/phone/YouTubeScreen.kt` → `host/apptools/youtube/YouTubeScreen.kt` (package `com.prajanova.agent.host.apptools.youtube`)
- Delete: `host/phone/YouTubeTools.kt`
- Modify: `host/phone/AllTools.kt` (`SearchYouTube, PlayYouTube` → `YouTubeTool`), `host/phone/AppScreens.kt` (import), `host/phone/ToolExecutor.kt` (`ToolTexts` new constants)
- Move tests: `src/test/.../host/phone/YouTubeToolsTest.kt` → `src/test/.../host/apptools/youtube/YouTubeToolTest.kt`; `YouTubeScreenTest.kt` likewise; fix import in `ScreenReaderTest.kt`

**Interfaces:**
- Consumes: spec `youtube` (Task 2), `env.screen` (`ScreenControl`: `enabled`, `read`, `readWhenReady`, `scroll`, `tap`, `press("back")`, `frontPackage`), `env.system.mediaKey("play"|"pause")`.
- Produces: `object YouTubeTool : AgentTool` with `spec = CoreHolder.spec("youtube")`; `object YouTubeResults { query: String?; titles: List<String> }` (moved); in `YouTubeFlows`: `suspend fun collectVideos(env: ToolEnv, first: ScreenReading.Outline): LinkedHashMap<String, OutlineLine>` (collect ≤5, ≤3 scrolls, scroll back), `fun speakList(entries: List<Map.Entry<String, OutlineLine>>): String` (today's opening + numbered lines), `suspend fun playTitle(env: ToolEnv, title: String, query: String?): String` (today's find-scroll-tap-wait; reopens a search only when `query != null`).

Actions in `prepare` (every one except `pause`/resume first checks `env.screen.enabled()` → `needAccessibility()`):
- `search`: today's `SearchYouTube` via `collectVideos` + `speakList`; stores `query`, `titles`.
- `list`: `frontPackage() != YouTubeScreen.PKG` → `Unavailable(YOUTUBE_NOT_OPEN)`. Else Ready (desc `"Read the YouTube screen"`): read, `collectVideos`; empty → clear `titles`, set `query = null`, return `YOUTUBE_NOTHING_LISTED`; else store `query = null`, `titles`, return `speakList`.
- `play`: `index` absent or blank → Ready(desc `"Resume YouTube"`) { `mediaKey("play")`; `YOUTUBE_RESUMED` }. Present → today's `PlayYouTube` checks (`toIntOrNull`, range, `YOUTUBE_NO_LIST`) then `playTitle(env, title, YouTubeResults.query)`.
- `pause`: Ready(desc `"Pause YouTube"`) { `mediaKey("pause")`; `YOUTUBE_PAUSED` }.
- `back`: not in front → `Unavailable(YOUTUBE_NOT_OPEN)`. Else Ready(desc `"Go back in YouTube"`) { `press("back")`; `readWhenReady(YouTubeScreen.PKG)`; if it has videos do what `list` does, else `YOUTUBE_WENT_BACK` }.
- anything else → `Unavailable(ToolTexts.invalid("unknown action"))`.

- [ ] **Step 1: Port tests.** Move both test files; every `ToolCall("search_youtube", mapOf("query" to q))` becomes `ToolCall("youtube", mapOf("action" to "search", "query" to q))`, `play_youtube` → `"action" to "play"`. Add to `FakeYouTubeScreen` a `presses: MutableList<String>` and a settable `front`. Add the five Review Focus tests: `backRefusedWhenYouTubeNotInFront` (front = other pkg → Unavailable, `presses` empty), `playAfterListUsesScreenNotSearch` (list then play 2 → taps the 2nd card, no search intent started), `playWithoutIndexResumes` (no list, `{action: play}` → `"Playing."`, media key `play` recorded), `listWithNoVideosClearsList` (titles preset → after list, `"I can't see any videos on this YouTube screen."` and `titles` empty), `unknownActionIsInvalid` (`{action: resume}` → Unavailable). Also `playAcceptsStringIndex` (`"index" to "2"` plays item 2).
- [ ] **Step 2:** `cd apps/android && ./gradlew :app:testDebugUnitTest --offline -q` → FAIL (no `YouTubeTool`).
- [ ] **Step 3:** Implement the files above by moving today's code; no copy of the search/play logic left behind.
- [ ] **Step 4:** Same gradle command → PASS; `./gradlew :app:assembleDebug` → BUILD SUCCESSFUL; `grep -rn "SearchYouTube\|PlayYouTube\|search_youtube\|play_youtube" apps` → empty.
- [ ] **Step 5:** Commit `Android: youtube app tool (search, list, play, pause, back)`.

### Task 4: Docs and phone check

**Files:**
- Modify: `docs/features/operate-apps.md` (App tools line: `youtube` (search, list, play, pause, back)), `FEATURES.md` YouTube row → `Search, list what's on screen, pick, play, pause, go back`.

- [ ] **Step 1:** Edit the two docs; commit `Docs: youtube tool`.
- [ ] **Step 2: Phone check** (tell the owner before and after; check NovaAgent/YouTube is in front before every tap; Deny/Cancel only). In chat and in the bubble over YouTube: "search lofi on YouTube" → two titles spoken, list shown; "what's on screen" on the home feed → list; "go back" from results → list or "Went back."; by day only: "play 2" → plays, "pause" → "Paused.", "play" → resumes. At night only search, list and back, volume down. Record results in `docs/features/phone-checks.md` if anything fails.
