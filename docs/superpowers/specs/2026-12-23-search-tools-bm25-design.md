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
