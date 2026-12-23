# search_tools: stopwords, BM25 and better stemming

Owner decision 2026-12-23: improve the keyword search first and keep the result text as it is (format A). JSON results, usage learning and embeddings are later steps, each measured on its own.

## Problem

`search_tools::search` scores +10 for every query word found in a tool's name, keywords or description, +2 more for a name/keyword hit, and breaks ties by registry order.

- No stopwords: "set an alarm" returns `open_app` second only because its description says "open an app".
- Every word counts the same: `torch` (one tool) weighs as much as `reply` (several).
- `stem` only drops a trailing `s`: "calling", "played", "reminded", "batteries" miss.

## Design

All in `packages/nova-brain/src/search_tools.rs`. Output text, `SearchHit`, `MAX_HITS`, `MAX_TOOL_HITS`, the app matching, the skill/tool line rules and `put_recalled_first` stay as they are. Only the ranking changes.

### Stopwords
`STOP_WORDS`, removed from the query and from the indexed text of tools and skills:
`a an the to for of in on off at by my me i you your please can could would will is are be it this that with and or from up down about some any what how do does`.
Never in the list: `call`, `time`, `back`, `play`, `open`, `send`, `set`, `turn`. `APP_STOP_WORDS` is separate and unchanged.
A query left with no tokens returns `NO_MATCH`.

### Stemming
`stem` becomes a small suffix stripper, the same for query and index, never leaving fewer than 3 letters:
1. `ies` → `y` (batteries → battery)
2. `ing` → "" (calling → call)
3. `ed` → "" (reminded → remind)
4. `es` → "" only after s, x, z, ch, sh (boxes → box)
5. `s` → "" not after `ss` (timers → timer, address stays)
6. after 2–3, a doubled final consonant becomes one (stopped → stop, playing → play)

Words never stemmed: `news`, `bus`, `this`, `morning`, `evening`, `during`. Hyphenated words are also indexed joined (`wi-fi` → `wifi` as well as `wi`, `fi`).

### BM25F scoring
Each tool and each skill is one entry with two fields:
- **name**: deduplicated tool name tokens + its `KEYWORDS` (skill: id + name), weight 3, `b_name = 0` (no length penalty for keyword lists)
- **desc**: description tokens, weight 1, `b_desc = 0.75` (normalized by average desc length)

Each token in the name field is counted at most once per entry (`tf_name` is 0 or 1), so a word appearing in both the tool name and its `KEYWORDS` (such as `screen` in `read_screen`) does not get double weight.

For each entry, per query token t:
- `norm_name = 1 − b_name + b_name·len_name/avg_len_name` (= 1 when `b_name = 0`)
- `norm_desc = 1 − b_desc + b_desc·len_desc/avg_len_desc`
- `tf = max(3·tf_name/norm_name, 1·tf_desc/norm_desc)` (each query token counts once per entry, taking the stronger field so a word present in both name/keywords and description is not double-counted)
- `score = Σ IDF(t) · tf·(k1+1) / (tf + k1)`

with `IDF(t) = ln(1 + (df_N − df_t + 0.5)/(df_t + 0.5))`, `k1 = 1.2`, `b_name = 0`, `b_desc = 0.75`. When a token appears in at least one tool entry, `(df_N, df_t)` is counted over tool entries only (excluding skills) so skill descriptions that happen to mention a tool word (e.g. `device` and `gmail` mentioning `notifications` vs only `whatsapp` mentioning `whatsapp`) cannot lower that tool's specificity relative to another tool; skill-only tokens fall back to all entries (tools except `search_tools`, plus skills).
Computed inside `search` from the specs and skills it is given (about 42 short entries: no cache). Score is `f64`; an entry scores only when > 0. Ties keep registry order (stable sort).

## Checks
1. `search_quality_table` test: the queries below → expected first tool hit. It prints "top-1: X/Y" and lists misses. Run it on the old scorer first and write the baseline number into this file, then on the new one. The new score must be higher and have no new miss.
2. All existing tests in `search_tools.rs` pass. A test may change only when its expectation was the old noise (say which, and why, in the commit).
3. `cargo fmt`, `cargo clippy --workspace -- -D warnings`, `cargo test --workspace` pass.
4. Round-2 gate (`round2_quality.rs`) where a model file is available: no drop. Then phone: silent requests only at night.

### Query table (query → first tool)
| query | tool |
|---|---|
| timer | clock |
| set a timer for 5 minutes | clock |
| set an alarm | clock |
| wake me up at 7 | clock |
| remind me to call mom later | clock |
| turn on the torch | phone_settings |
| flashlight | phone_settings |
| make the screen brighter | phone_settings |
| turn the volume up | phone_settings |
| turn off bluetooth | phone_settings |
| how much battery is left | phone_settings |
| what time is it | get_time |
| what is the date today | get_time |
| what day is it | get_time |
| save a note | notes |
| add milk to my shopping list | notes |
| show my notes | notes |
| what's on my calendar | calendar |
| book a meeting tomorrow | calendar |
| any appointments today | calendar |
| call mom | phone_call |
| dial 911 | phone_call |
| calling dad | phone_call |
| text john | message |
| send an sms to sara | message |
| send a whatsapp message to mom | whatsapp |
| summarize my whatsapp chat | whatsapp |
| send an email to my boss | send_email |
| compose a mail | send_email |
| what did I miss | notifications |
| read my unread notifications | notifications |
| any missed alerts | notifications |
| play some music | media |
| pause the song | media |
| play a youtube video | youtube |
| watch cat videos | youtube |
| directions to the airport | maps |
| navigate home | maps |
| restaurants nearby | maps |
| how is the traffic | maps |
| weather today | web |
| search the web for rust | web |
| latest news | web |
| open this link | open_link |
| open the browser url | open_link |
| find my pdf | files |
| show my downloads | files |
| find the screenshot from yesterday | files |
| what's on my screen | read_screen |
| tap the send button | use_app |
| scroll down | use_app |
| launch the camera | open_app |
| forget my address | forget |
| run my morning routine every day | schedule_task |

Baseline (old scorer): 46/54 top-1. Misses: "make the screen brighter" → `read_screen` (expected `phone_settings`), "what time is it" → `maps` (expected `get_time`), "what is the date today" → `read_screen` (expected `get_time`), "what day is it" → `read_screen` (expected `get_time`), "what's on my calendar" → `notifications` (expected `calendar`), "calling dad" → none (expected `phone_call`), "how is the traffic" → `read_screen` (expected `maps`), "tap the send button" → `read_screen` (expected `use_app`). New scorer: 53/54 top-1 (with `"button"` added to `use_app` `KEYWORDS`; without that keyword it was 52/54 with `"tap the send button"` → `read_screen`). Remaining miss: "make the screen brighter" → `read_screen` (expected `phone_settings`). No regression from baseline.

### Model-style queries
Short keyword queries matching what the model actually sends to `search_tools` (checked by `model_style_queries`; expected first tool hit):

| query | tool |
|---|---|
| screen brightness | phone_settings |
| brightness | phone_settings |
| torch | phone_settings |
| save note | notes |
| downloads | files |
| calendar | calendar |
| calendar today | calendar |
| volume | phone_settings |
| screen | read_screen |
| send message | message |
| whatsapp message | whatsapp |
| call | phone_call |
| timer | clock |
| alarm | clock |
| weather | web |
| note | notes |
| open app | open_app |
| missed notifications | notifications |
| play music | media |
| directions | maps |
| brightness_up | phone_settings |
| flashlight on | phone_settings |
| read screen | read_screen |
| youtube video | youtube |
| reply | notifications |
| whatsapp notifications | notifications |
| suggest reply | notifications |
| unread messages | notifications |
| reply whatsapp | whatsapp |
| send whatsapp | whatsapp |
| summarize chat | whatsapp |
| text mom | message |
| message mom | message |

With deduped name tokens, per-field length normalization (`b_name = 0`, `b_desc = 0.75`), `tf = max(3·tf_name/norm_name, 1·tf_desc/norm_desc)`, tool-only IDF when a token matches any tool, and `reply` moved from `message` (send-only SMS) to `notifications` (which has a `reply` action), `model_style_queries` scores 33/33 top-1 and `search_quality_table` stays at 53/54 top-1 (same remaining miss: "make the screen brighter" → `read_screen`).

### A named tool stands alone

Phone test evidence: for "send a whatsapp message to mahendra baghel ..." and "reply to mahendra baghel on whatsapp ...", the model searched `"WhatsApp send message"`. `search_tools` returned `whatsapp` first and `message` (SMS) second, and the model called `message` 3 times out of 3. The second tool hit is what let it go wrong.

Rule in `search_tools::search`:
- After tokenizing the query (so stemming and stopwords apply), find model tools (excluding `search_tools`) whose tokenized name is a single token present in the query tokens (e.g. `whatsapp`, `youtube`, `calendar`, `notes`, `maps`, `web`, `files`, `media`, `clock`, `notifications`, `forget`). Multi-token tool names (`read_screen`, `open_app`, `phone_call`, …) do not trigger the rule.
- `GENERIC_TOOL_NAMES = ["message"]`: `"message"` is also an everyday word (and `"messages"` stems to `"message"`). Generic tool names never trigger the stand-alone rule on their own and yield when paired with a non-generic single-token tool, so `"WhatsApp send message"` and `"whatsapp messages"` both select `whatsapp` alone, while `"send message"` and `"unread messages"` keep normal ranking (`message` first and `notifications` first respectively).
- When exactly one non-generic single-token tool is named and the `open_app` installed-app rule did not match, drop all other tool hits and return only that tool hit (skill hits remain unchanged).
- When two or more non-generic single-token tools are named (e.g. `"whatsapp notifications"`), or when the `open_app` installed-app rule applies, keep normal ranking.

## Best match: data

Raw BM25F top-2 tool hits and `top_score / second_score` ratio (before the named-tool rule) from `cargo test -p nova-brain print_score_ratios -- --nocapture`:

| table | query | top | top_score | second | second_score | ratio | named_rule |
|---|---|---|---|---|---|---|---|
| search_quality | timer | clock | 4.290 | - | 0.000 | inf | - |
| search_quality | set a timer for 5 minutes | clock | 8.580 | phone_settings | 2.132 | 4.024 | - |
| search_quality | set an alarm | clock | 4.290 | phone_settings | 2.132 | 2.012 | - |
| search_quality | wake me up at 7 | clock | 4.290 | - | 0.000 | inf | - |
| search_quality | remind me to call mom later | clock | 8.580 | phone_call | 4.290 | 2.000 | - |
| search_quality | turn on the torch | phone_settings | 6.913 | - | 0.000 | inf | - |
| search_quality | flashlight | phone_settings | 4.290 | - | 0.000 | inf | - |
| search_quality | make the screen brighter | read_screen | 2.959 | youtube | 1.809 | 1.635 | - |
| search_quality | turn the volume up | phone_settings | 6.913 | - | 0.000 | inf | - |
| search_quality | turn off bluetooth | phone_settings | 6.913 | - | 0.000 | inf | - |
| search_quality | how much battery is left | phone_settings | 4.290 | - | 0.000 | inf | - |
| search_quality | what time is it | get_time | 2.564 | clock | 2.250 | 1.139 | - |
| search_quality | what is the date today | get_time | 3.487 | calendar | 2.742 | 1.272 | - |
| search_quality | what day is it | get_time | 3.487 | clock | 2.229 | 1.565 | - |
| search_quality | save a note | notes | 7.041 | - | 0.000 | inf | notes |
| search_quality | add milk to my shopping list | notes | 2.959 | calendar | 2.742 | 1.079 | - |
| search_quality | show my notes | notes | 4.300 | read_screen | 3.487 | 1.233 | notes |
| search_quality | what's on my calendar | calendar | 4.290 | skill_read | 2.334 | 1.838 | calendar |
| search_quality | book a meeting tomorrow | calendar | 11.322 | - | 0.000 | inf | - |
| search_quality | any appointments today | calendar | 7.032 | - | 0.000 | inf | - |
| search_quality | call mom | phone_call | 4.290 | - | 0.000 | inf | - |
| search_quality | dial 911 | phone_call | 4.290 | - | 0.000 | inf | - |
| search_quality | calling dad | phone_call | 4.290 | - | 0.000 | inf | - |
| search_quality | text john | message | 2.564 | read_screen | 1.801 | 1.423 | - |
| search_quality | send an sms to sara | message | 6.185 | send_email | 2.564 | 2.413 | - |
| search_quality | send a whatsapp message to mom | whatsapp | 8.981 | message | 5.383 | 1.669 | whatsapp |
| search_quality | summarize my whatsapp chat | whatsapp | 12.870 | - | 0.000 | inf | whatsapp |
| search_quality | send an email to my boss | send_email | 6.854 | message | 1.895 | 3.616 | - |
| search_quality | compose a mail | send_email | 8.580 | - | 0.000 | inf | - |
| search_quality | what did I miss | notifications | 4.290 | - | 0.000 | inf | - |
| search_quality | read my unread notifications | notifications | 9.407 | read_screen | 1.761 | 5.342 | notifications |
| search_quality | any missed alerts | notifications | 8.580 | - | 0.000 | inf | - |
| search_quality | play some music | media | 4.290 | youtube | 2.623 | 1.635 | - |
| search_quality | pause the song | media | 4.290 | youtube | 4.290 | 1.000 | - |
| search_quality | play a youtube video | youtube | 11.203 | - | 0.000 | inf | youtube |
| search_quality | watch cat videos | youtube | 8.580 | - | 0.000 | inf | - |
| search_quality | directions to the airport | maps | 4.290 | - | 0.000 | inf | - |
| search_quality | navigate home | maps | 4.290 | - | 0.000 | inf | - |
| search_quality | restaurants nearby | maps | 4.290 | - | 0.000 | inf | - |
| search_quality | how is the traffic | maps | 4.290 | - | 0.000 | inf | - |
| search_quality | weather today | web | 4.290 | calendar | 2.742 | 1.565 | - |
| search_quality | search the web for rust | web | 7.249 | skill_read | 1.980 | 3.660 | web |
| search_quality | latest news | web | 4.290 | - | 0.000 | inf | - |
| search_quality | open this link | open_link | 6.854 | open_app | 2.564 | 2.673 | - |
| search_quality | open the browser url | open_link | 9.538 | open_app | 4.792 | 1.990 | - |
| search_quality | find my pdf | files | 6.527 | - | 0.000 | inf | - |
| search_quality | show my downloads | files | 4.290 | read_screen | 3.487 | 1.230 | - |
| search_quality | find the screenshot from yesterday | files | 6.527 | - | 0.000 | inf | - |
| search_quality | what's on my screen | read_screen | 2.959 | skill_read | 2.334 | 1.267 | - |
| search_quality | tap the send button | use_app | 7.777 | read_screen | 3.487 | 2.230 | - |
| search_quality | scroll down | use_app | 4.290 | - | 0.000 | inf | - |
| search_quality | launch the camera | open_app | 7.032 | - | 0.000 | inf | - |
| search_quality | forget my address | forget | 4.290 | send_email | 3.542 | 1.211 | forget |
| search_quality | run my morning routine every day | schedule_task | 6.253 | open_app | 3.487 | 1.793 | - |
| model_style | screen brightness | phone_settings | 4.290 | read_screen | 2.959 | 1.450 | - |
| model_style | brightness | phone_settings | 4.290 | - | 0.000 | inf | - |
| model_style | torch | phone_settings | 4.290 | - | 0.000 | inf | - |
| model_style | save note | notes | 7.041 | - | 0.000 | inf | notes |
| model_style | downloads | files | 4.290 | - | 0.000 | inf | - |
| model_style | calendar | calendar | 4.290 | - | 0.000 | inf | calendar |
| model_style | calendar today | calendar | 7.032 | - | 0.000 | inf | calendar |
| model_style | volume | phone_settings | 4.290 | - | 0.000 | inf | - |
| model_style | screen | read_screen | 2.959 | youtube | 1.809 | 1.635 | - |
| model_style | send message | message | 5.383 | whatsapp | 4.691 | 1.147 | - |
| model_style | whatsapp message | whatsapp | 7.777 | message | 3.487 | 2.230 | whatsapp |
| model_style | call | phone_call | 4.290 | - | 0.000 | inf | - |
| model_style | timer | clock | 4.290 | - | 0.000 | inf | - |
| model_style | alarm | clock | 4.290 | - | 0.000 | inf | - |
| model_style | weather | web | 4.290 | - | 0.000 | inf | - |
| model_style | note | notes | 4.300 | - | 0.000 | inf | notes |
| model_style | open app | open_app | 5.127 | open_link | 4.622 | 1.109 | - |
| model_style | missed notifications | notifications | 8.580 | - | 0.000 | inf | notifications |
| model_style | play music | media | 4.290 | youtube | 2.623 | 1.635 | - |
| model_style | directions | maps | 4.290 | - | 0.000 | inf | - |
| model_style | brightness_up | phone_settings | 4.290 | - | 0.000 | inf | - |
| model_style | flashlight on | phone_settings | 4.290 | - | 0.000 | inf | - |
| model_style | read screen | read_screen | 4.720 | files | 2.461 | 1.918 | - |
| model_style | youtube video | youtube | 8.580 | - | 0.000 | inf | youtube |
| model_style | reply | notifications | 3.487 | whatsapp | 3.487 | 1.000 | - |
| model_style | whatsapp notifications | notifications | 4.290 | whatsapp | 4.290 | 1.000 | - |
| model_style | suggest reply | notifications | 7.777 | whatsapp | 3.487 | 2.230 | - |
| model_style | unread messages | notifications | 4.290 | message | 3.487 | 1.230 | - |
| model_style | reply whatsapp | whatsapp | 7.777 | notifications | 3.487 | 2.230 | whatsapp |
| model_style | send whatsapp | whatsapp | 5.494 | send_email | 2.564 | 2.143 | whatsapp |
| model_style | summarize chat | whatsapp | 8.580 | - | 0.000 | inf | - |
| model_style | text mom | message | 2.564 | read_screen | 1.801 | 1.423 | - |
| model_style | message mom | message | 3.487 | whatsapp | 3.487 | 1.000 | - |

### Threshold and coverage

Rule in `search_tools::search`: when the `open_app` installed-app rule and the single named-tool rule do not apply, if `top_score >= T * second_score` (over the top two non-skill tool hits), drop all other tool hits and return only the top tool. Skill hits, the `open_app` installed-app rule, the named-tool rule and `put_recalled_first` are unchanged. When 2 or more tool lines are shown, prefix only the first line with `"Best match: "`.

Phone test of `T = 1.7` showed the `"Best match: "` label alone does not stop the model from picking the wrong second tool: for `"make the screen brighter"`, the model searched `"screen brightness"` (ratio `1.450`), got `phone_settings` (`"Best match:"`) and `read_screen`, and still called `read_screen` first.

The previous keep-both set forced `T = 1.7` because of queries that did not belong in it:
- `"make the screen brighter"`: the right tool (`phone_settings`) is not in the top two at all (`read_screen`, `youtube`), so keeping both protects nothing; dropped.
- `"text mom"` / `"text john"`: the second tool is `read_screen`, which is noise; dropped.
- `"play music"`: a user who wants YouTube says `"youtube"` (covered by the named-tool rule); dropped.

New keep-both set (exact BM25F ratios):

| query | top | top_score | second | second_score | ratio | named_rule |
|---|---|---|---|---|---|---|
| unread messages | notifications | 4.290046 | message | 3.487320 | 1.230184 | - |
| send message | message | 5.382596 | whatsapp | 4.690833 | 1.147471 | - |
| open app | open_app | 5.127310 | open_link | 4.621969 | 1.109335 | - |
| whatsapp notifications | notifications | 4.290046 | whatsapp | 4.290046 | 1.000000 | notifications, whatsapp |
| reply | notifications | 3.487320 | whatsapp | 3.487320 | 1.000000 | - |
| latest messages | message | 3.487320 | whatsapp | 3.487320 | 1.000000 | - |
| pause the song | media | 4.290046 | youtube | 4.290046 | 1.000000 | - |

Chosen threshold: **`T = 1.3`** (`BEST_MATCH_RATIO`), the lowest 1-decimal-place value strictly above the largest keep-both ratio (`1.230184` for `"unread messages"`).

Coverage on the remaining queries at `T = 1.3` (excluding the 7 keep-both queries; `"latest messages"` is not in either table):
- `search_quality` (53 non-keep-both queries): **48/53 (90.6%)** return a single tool overall (`inf`, `named_rule`, or ratio ≥ 1.3). Among the 19 queries with 2+ raw tool hits not handled by `named_rule`, **14/19 (73.7%)** become single-tool (up from 9/19 at `T = 1.7`).
- `model_style` (28 non-keep-both queries): **27/28 (96.4%)** return a single tool overall. Among the 7 queries with 2+ raw tool hits not handled by `named_rule`, **6/7 (85.7%)** become single-tool (only `"message mom"` at `1.000` stays 2-tool).
- Combined unique queries (80 non-keep-both queries, deduplicating `"timer"`): **74/80 (92.5%)** return a single tool overall (75/87 = 86.2% across all 87 rows). Among the 26 queries with 2+ raw tool hits not handled by `named_rule`, **20/26 (76.9%)** become single-tool (up from 11/24 = 45.8% at `T = 1.7`).

Side note from existing tests: `"summarize this chat on screen"` (in `typical_queries_find_merged_tools`, not in the two tables above) scores `whatsapp` 8.580 (`summarize` + `chat`) vs `read_screen` 2.959 (`screen`), ratio `2.90 >= 1.3`, so it returns only `whatsapp` instead of `[whatsapp, read_screen]`.
