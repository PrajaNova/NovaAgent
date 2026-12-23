# One `youtube` tool (search, list, play, pause, back)

Date: 2026-12-23. Status: approved approach (A), design awaiting owner approval.

## Why
Using YouTube through NovaAgent should be fast and reliable, by voice in the bubble as much as in chat. Today YouTube is two tools (`search_youtube`, `play_youtube`) plus the general `media` tool for pause and resume, and there is no way to read what is on screen or step back. The small on-device model picks better from one tool with an action table than from four tools, which is how `whatsapp` already works. Code navigates YouTube and words the reply; the model only fills in `action`, `query` or `index`.

## Goals
One tool, `youtube`, with five actions, all of which run without a confirm card:

| Action | Args | What it does | Reply (spoken and shown) |
|---|---|---|---|
| `search` | `query` | Today's `search_youtube`: open the results, collect up to 5 videos (scroll up to 3 times, then scroll back), remember them as the numbered list. | "Top two: A, and B. Which one should I play?" then `1. title \| channel` lines. One result: "I found A. Should I play it?" |
| `list` | none | Read the videos on the YouTube screen showing now (home, results, channel, the up-next list), same collecting and scroll-back as `search`, and remember them as the numbered list. | Same wording as `search`. |
| `play` | `index` (optional) | With `index`: today's `play_youtube` (find the card by title, scroll up then down, tap, wait for the player). Without `index`: resume with the media Play key. | "Playing A" / "Playing." |
| `pause` | none | Media Pause key (same as `media` pause). | "Paused." |
| `back` | none | Press Back once, only if YouTube is the app in front. Then read the screen: if it shows videos, do what `list` does and speak that list; otherwise say "Went back." | List wording, or "Went back." |

## Non-goals
- No like, subscribe, comment, share, playlist, captions, speed, skip ad or seek. Not asked for; add later as rows if wanted.
- No "play X" in one call (search and play the top hit). The search-and-pick flow stays.
- No YouTube server API, no links beyond what `open_link` already allows.

## Anti-goals
- Never tap Subscribe, Join, Buy, sign-in prompts or ads.
- `back` must never press Back when YouTube is not in front (it would act on NovaAgent or another app). It replies "YouTube isn't open." instead.
- No second YouTube path: `search_youtube` and `play_youtube` are removed, not kept beside the new tool.

## Constraints
- Policy only in `nova-policy` (AGENTS.md). Code: `NovaColors`/`NovaType`/`GlassIcons` unaffected; no new dependencies.
- Rust: `cargo fmt`, `cargo clippy -D warnings`, `cargo test` pass before review.
- Night rule (22:00–08:00 phone time): no media playing in phone tests. `search`, `list` and `back` may be tested at night with the volume down; `play` and resume only by day.
- `agy` writes the code; Claude writes the brief, reviews, builds and tests on the phone.

## Approaches considered
- **A. One `youtube` tool with an action table (picked by the owner).** Matches `whatsapp`; one tool for the model to find; one place for the rules. Costs a rename across policy, specs, turn loop, skills and Android.
- B. Keep `search_youtube`/`play_youtube`, add `youtube_list`/`youtube_back`, leave pause and resume in `media`. Less change, but four YouTube tools plus `media`, and "play" is ambiguous between resume and pick.
- C. Let `use_app` screen control do back and list. No new code, but slow and model-driven: the opposite of fast.

## Design

### Policy (`packages/nova-policy/src/lib.rs`)
- `ACTION_TOOLS` becomes `["whatsapp", "youtube"]`.
- `TOOL_TABLE`: remove `search_youtube` and `play_youtube`. Add `youtube.search` and `youtube.list` as `ReadsUserData` (they read the screen and taint the turn, as `search_youtube` does today); `youtube.play`, `youtube.pause`, `youtube.back` as `Harmless`; base `youtube` as `Outward` (an unknown action falls back to it, like `whatsapp`).
- The `play_youtube` exception in `decide` becomes a named list, `YOUTUBE_ALWAYS_RUN = ["youtube.play", "youtube.pause", "youtube.back"]`: these run even in a tainted turn, because `play` can only play from NovaAgent's own list and pause/back only press a key in YouTube. This carries the 2026-12-21 owner decision forward; doc comment updated.
- Tests: move the existing `play_youtube` and `search_youtube` tests to the new keys; add `policy_key("youtube", Some("list")) == "youtube.list"`, tainted-turn runs for all three always-run keys, `youtube.search`/`youtube.list` taint, unknown `youtube.foo` asks.

### Brain (`packages/nova-brain`)
- `tool_specs.rs`: replace the two specs with one `youtube` spec: `action` enum `[search, list, play, pause, back]` (required), `query` ("Search words for search"), `index` ("Number from the list, for play. Leave empty to resume").
- `search_tools.rs`: one row, `("youtube", &["youtube", "video", "watch", "pause", "back"])`.
- `turn/tools.rs`: the `search_youtube | play_youtube` branch becomes `call.tool == "youtube"`: the tool's text is the reply, turn done (errors included, as today).
- `turn/mod.rs` tests: rename to the `youtube` tool with `action`.
- Grep for any other `search_youtube`/`play_youtube` mention (prompts, local parser, history, claims) and update it.

### Skills
- `packages/skills/youtube/SKILL.md`: `tools: youtube, open_link`. Steps: search with 2–5 words (drop "play" and "on YouTube"); "what's on screen" / "read the list" → `list`; a picked number → `play` with `index`; bare "play"/"resume" → `play` without `index`; "pause" → `pause`; "go back" → `back`; reply with the tool's text exactly; links → `open_link`. Keep the "never tap" line.
- `packages/skills/media/SKILL.md` unchanged (it still covers music in other apps and links).

### Android (`apps/android/.../host/apptools/youtube/`)
Same layout as `apptools/whatsapp/`:
- `YouTubeTool.kt`: `object YouTubeTool : AgentTool`, `spec = CoreHolder.spec("youtube")`, `prepare` switches on `action` like `WhatsAppTool`; unknown → `ToolTexts.invalid("unknown action")`.
- `YouTubeFlows.kt`: the search, collect-and-scroll-back, find-card-and-tap code moved out of `host/phone/YouTubeTools.kt`, with one shared `collectVideos(env, first)` used by `search`, `list` and `back`, and one shared `speakList(entries)` for the wording. `YouTubeResults` moves here; `list`/`back` store `query = null` (so `play` finds the card on the current screen and does not reopen a search).
- `YouTubeScreen.kt`: moved from `host/phone/`; `AppScreens` import updated.
- `pause` and resume reuse the media-key code in `SystemActions.kt` (extract a small shared function rather than copying).
- `list`/`back` need the accessibility service (`needAccessibility()`) and YouTube in front (`env.screen.frontPackage() == YouTubeScreen.PKG`), else "YouTube isn't open."; `back` uses `env.screen.press("back")`.
- Remove `host/phone/YouTubeTools.kt`; `AllTools.kt` lists `YouTubeTool` instead of `SearchYouTube, PlayYouTube`.
- New texts in `ToolTexts`: `YOUTUBE_NOT_OPEN`, `YOUTUBE_PAUSED`, `YOUTUBE_RESUMED`, `YOUTUBE_WENT_BACK`, `YOUTUBE_NOTHING_LISTED` ("I can't see any videos on this YouTube screen.").
- Existing Kotlin tests that name the old tools are renamed; no new unit tests unless the owner asks (AGENTS.md).

### Docs
`docs/features/operate-apps.md` (App tools line), `FEATURES.md` YouTube row ("Search, list what's on screen, pick, play, pause, go back"), and the `play_youtube` wording in `AGENTS.md` if any.

### Phone check (Galaxy S22 Ultra, tell the owner before and after)
In the bubble over YouTube and in chat: "search lofi on YouTube" → list spoken; "play 2" → plays; "pause"; "play" → resumes; "go back" → results list spoken; "what's on screen" on the home feed → list; "play 1". Night: only search, list and back, volume down.

## Left to the builder
Exact helper names and file split inside `apptools/youtube/`; how `back` waits for the screen to settle (reuse `readWhenReady`); debug-log tags (keep `NovaYouTube`).

## Calls I made (owner to check)
- `play` without a number resumes; there is no separate `resume` action.
- `play`, `pause`, `back` run even after a search in the same turn (extends the 2026-12-21 `play_youtube` rule).
- `back` reads out the list when it lands on videos, so "play 2" works right after.
- Pause and resume use media keys, so they work even when YouTube's controls are hidden or the bubble is over it.
