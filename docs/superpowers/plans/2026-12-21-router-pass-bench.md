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
