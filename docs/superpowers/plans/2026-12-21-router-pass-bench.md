# Router pass: S22 benchmark, run 1 (2026-12-21)

Build: `router-pass` debug, Gemma 4 E2B, model warm except row 1. Sent through `BubbleSayReceiver` (bubble path, NovaAgent in front). Typed-chat UI not driven.

| Request | Route | OK? | Router ms | Total ms | Note |
|---|---|---|---|---|---|
| what is 2 plus 2 | fallback (`route: none, ask: …` one line) | parse ✗ | 11862 (cold) | 13342 | answered right via fallback |
| what is the capital of France | research | ~ | 1700 | 5168 | chat would do |
| search Arijit Singh on Spotify | youtube,app:Spotify | ✗ | 1986 | 5779 | searched YouTube |
| search arijit singh songs on youtube | youtube | ✓ | 1776 | 5636 | |
| play arijit singh | youtube | ✓ | 1531 | 5114 | |
| search the news about India | web | ✓ | 1738 | 8487 | search found nothing |
| what is the weather in Delhi | web | ✓ | 1784 | 6883 | search found nothing |
| set a timer for 10 seconds | alarms_timers | ✓ | 1598 | 6889 | was instant before |
| turn on the flashlight | phone_settings | ✓ | 2769 | 7465 | was instant before |
| turn off the flashlight | phone_settings | ✓ | 1496 | 7012 | |
| open camera | device | ✓ | 1850 | 8686 | odd `ask:` line |
| how much battery do I have | device | ✓ | 3247 | 7829 | |
| what is on my calendar today | calendar | ✓ | 1485 | 7407 | |
| show my notes | notes | ✓ | 1638 | 4616 | |
| save a note buy milk | notes | ✓ | 1567 | 8514 | |
| what are my unread notifications | device,gmail | ~ | 2235 | 8312 | |
| find my latest screenshot | find_my_file | ✓ | 2473 | 5406 | |
| pause the music | media | ✓ | 1433 | 5952 | |
| tell me a joke | youtube | ✗ | 1827 | 9926 | should be chat |
| what time is it | device | ✗ | 3884 | 8026 | said it can't tell the time |
| remind me to drink water in 1 hour | alarms_timers | ✓ | 1677 | 5505 | |
| every day at 8 am tell me the weather | youtube,schedule | ~ | 1954 | 10166 | extra youtube; task was scheduled |
| directions to the nearest coffee shop | maps | ✓ | 1730–3280 | 9212 | confirm card shown; Cancel works |

Right 16, partly 4, wrong 4 (of 24). Warm router: median ~1.75 s, range 1.43–3.88 s.

## Findings
1. Prompt examples bias the route: the examples are literally `youtube` and `app:Spotify`.
2. The model says `none` for plain chat and may put all three fields on one line; the parser rejects both.
3. "Chat" is not explained (jokes, maths, time, known facts) → jokes go to YouTube, time to device.
4. Router alone costs ~1.5–2 s; simple commands (timer, flashlight) went from instant to ~7 s.
5. Unrelated to the router: twice the directions confirm card was approved within ~5 s with no tap. Cause not found; confirm code unchanged from main.

Not run yet: route-only output (no `ask:`/`why:`), "two" follow-up, two-skill request with a message (needs a Cancel tap), typed chat.

# Run 3: route-only router (commit 0c9e819)

| Request | Route | Outcome | Router ms |
|---|---|---|---|
| hello | notes | ✓ greeting | 15086 (cold) |
| what is 2 plus 2 | research | ✓ 4 | 705 |
| what is the capital of France | research | ✓ | 752 |
| search Arijit Singh on Spotify | youtube | ✗ searched YouTube | 758 |
| search arijit singh songs on youtube | youtube | ✓ | 1796 |
| two | youtube (`youtube, search`, `search` dropped) | ✓ played item 2 | 777 |
| play arijit singh | youtube | ✓ | 943 |
| search the news about India | research | route ✓, search found nothing | 1133 |
| what is the weather in Delhi | web | route ✓, search found nothing | 746 |
| set a timer for 10 seconds | alarms_timers | ✓ | 1083 |
| turn on the flashlight | device | ✗ (flashlight is in phone_settings) | 1798 |
| turn off the flashlight | device | ✗ | 1008 |
| open camera | device | ✓ | 999 |
| how much battery do I have | device | ✓ | 1652 |
| what is on my calendar today | calendar | ✓ | 1135 |
| show my notes | notes | ✓ | 986 |
| what are my unread notifications | device,gmail | ~ no notification access | 978 |
| find my latest screenshot | find_my_file | ✓ | 1930 |
| pause the music | media | ✓ | 823 |
| tell me a joke | notes | ✓ told a joke anyway | 859 |
| what time is it | alarms_timers | ✓ told the time | 823 |
| remind me to stretch in 2 hours | alarms_timers | ✓ | 830 |
| every day at 8 am tell me the weather | `route: 1 targets` → chat | ✗ not scheduled | 950 |

Outcome right 18 of 23, route exactly right ~14 of 23. Warm router median ~0.95 s (run 2: ~2 s).

## Findings
1. Route-only halves router time and stops bad rewrites; "two" now works.
2. Still copies the placeholder (`route: 1 targets` from `<1-2 targets>`).
3. A named app with no skill (Spotify) still goes to the nearest skill.
4. Overlapping skill descriptions confuse a 2B model: device vs phone_settings (flashlight), research vs web.

# Runs 4–6

- Run 4 (13493b4..e6416b6): model wrote `Write route: …`; parser needed `route:` at line start → every turn fell back. Fixed in f933706.
- Run 5 (f933706): model writes `phone_settings: Flashlight`, `device: battery`; unknown → chat. Spotify → `app:Spotify` ✓. Fixed in 22f53c3 (first word of each target).
- Run 6 (22f53c3): routes right ~18 of 23, warm router median ~0.85 s (0.68–2.0).
  - Wrong: hello → morning_briefing, tell me a joke → notes, what time is it → web, 2+2 → research (answer still right), notifications → morning_briefing.
  - "hello" → morning_briefing read phone data, which tainted the chat history, so every later harmless action (timer, flashlight, open app, pause) asked first and timed out. The history taint carrying into later turns is existing behaviour, not new; the wrong route triggered it.
  - "two" routed right but YouTube results could not be read that time ("couldn't read the search results").

# Run 7 (f6d42c7, chat first in the skills list)

Routes right ~20 of 23, warm router median ~0.85 s (0.72–1.83), cold 11.6 s.
- Fixed: hello, 2 plus 2, tell me a joke, what time is it → chat, all answered right.
- Wrong: remind me to stretch in 2 hours → calendar,schedule (made a daily task instead of a reminder; it asked first); every day at 8 am → web,calendar (no schedule target, but schedule_task still offered via calendar? it asked first).
- From turn 4 on, harmless actions (open Spotify, timer, flashlight on, open camera, pause) asked first and timed out: an earlier web/YouTube read tainted the chat history, and tainted history taints later turns (`run_turn`: `unsummarised … t.tainted`). Existing behaviour on main, not caused by the router.
- YouTube results could not be read in this run, so "two" had no list to pick from.
