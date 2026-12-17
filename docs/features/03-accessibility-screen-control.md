# Feature 3: Screen control through Accessibility (later stage)

Status: **in progress** (2026-12-16). The service, the screen tools and the Maps skill are built and tested on the phone. The task loop is built and works for short tasks; see "Still to do". Originally an idea for a later stage (2026-12-15). Matches the original Stage 3
("accessibility automation, optional"). Reference: PokeClaw (`agents-io/PokeClaw`, Apache-2.0), which runs a
phone agent over Android Accessibility.

## Summary

An optional mode where the phone brain can read what's on screen and tap, type and scroll in other apps, for
tasks NovaAgent's direct tools can't do ("reply to Mom on WhatsApp", "turn on Do Not Disturb in Settings",
"search YouTube for lofi"). Off by default, behind Android's Accessibility permission and explicit consent.

## Why later, not now

- NovaAgent's direct tools (intents: call, message, alarm, open app, files, toggles) are fast and safe. Qwen
  answers in about 1.8 s once loaded.
- Screen control is slow on a small local model: PokeClaw reports 2–3 minutes per task for Gemma 4 E2B on a
  Pixel 8 Pro, because the model reads the screen and acts step by step (5–15 rounds).
- It needs a capable model. Gemma 4 E2B/E4B must first prove itself in plan Task 1 and the model registry.
- It is the riskiest permission on Android: an accessibility service can read and act on everything.

## What it would add

| Tool | Does | Confirm card |
|---|---|---|
| `read_screen` | Text outline of the current screen (Accessibility node tree, trimmed) | no |
| `tap` | Tap a node by id from `read_screen` | yes, unless inside an approved task |
| `type_text` | Type into the focused field | yes |
| `scroll` | Scroll a node or the screen | no |
| `back` / `home` | Global actions | no |
| `finish` | End the task with a short result | no |

Higher-level skills (written as short step lists the model follows, as PokeClaw does) sit on top:
"send a message in app X", "open a setting", "read the latest message from X".

## Safety rules (NovaAgent's, not PokeClaw's)

- Off by default; turning it on shows what it can do and links to Android's Accessibility settings. NovaAgent
  never turns it on itself.
- Every task shows a plan card first ("Open WhatsApp → find Mom → type 'running late' → send"), and nothing
  runs until the owner taps **Do it**. A spoken "yes" never approves it (same rule as other tap-only cards).
- Anything outward (send, post, pay, delete, install) needs its own tap at the moment it happens.
- Screen text is untrusted: it taints the turn (the existing taint rule), and the step limit applies.
- Never touches password fields, banking/payment apps or system security screens; a deny list in code.
- A persistent notification while a task runs, with Stop.

## Architecture sketch

- `NovaAccessibilityService` (manifest-declared, `canRetrieveWindowContent`), exposing `readScreen()`,
  `perform(action)` to the brain.
- A task loop in `PhoneBrain` with a separate step budget (e.g. 15 rounds) and the existing tool-call path.
- The foreground service kept from the phone-only plan (`TurnService`) holds the task alive while other apps
  are in front.
- Reference code to study: PokeClaw's `agent/` package (`StuckDetector`, `TaskBudget`, `PlaybookManager`,
  guards like `EmailComposeGuard`). Apache-2.0 allows reuse with attribution in `NOTICE`.

## Prerequisites

1. Phone-only plan done (Tasks 1–10), including the model registry.
2. A local model that passes a tool-calling bar on this phone (Feature 1's test, extended to 10 multi-step
   tasks).
3. The owner decides which apps/tasks matter most; build those skills first.

## Open questions

- Which 3–5 tasks would the owner actually use? (Decides the first skills.)
- Acceptable time per task on the phone (seconds vs minutes)?
- Local only, or allow a cloud model just for screen tasks? (The phone-only decision says local only.)

## Built so far (2026-12-16)

Re-scoped after listing what the owner actually wants to say: most of it needs no screen control, so the direct tools came first (all with tests):

- `delete_files`: moves matching files to the system trash after a tap-only card with the exact count and size; needs a kind or words.
- `send_email`: opens the mail composer with the draft; the owner taps send.
- `read_notifications` / `reply_notification`: `NovaNotificationListener` keeps the last 50 notifications in memory only; replies go through the notification's own Reply action after a tap-only card showing the exact words. Needs Settings → Notification access.
- Screen control foundation: `NovaAccessibilityService`, `ScreenOutline` (numbered, at most 40 lines of 60 chars; password fields marked, payment/security apps denied) and tools `read_screen`, `screen_tap`, `screen_type`, `screen_scroll`, `screen_press`. Tap and type need a tap on a card; `read_screen` taints the turn like other untrusted text, so later steps in that turn also need a card.

- `compare_routes` (first skill, tested on the S22 Ultra): opens Google Maps directions, reads the route cards through the service and returns the options as the reply itself (`ToolSpec.directText`, so the 2B model can't garble bus numbers). Driving gives "Selected: 14 minutes via ... has tolls (6.1 km)" plus alternatives; transit gives duration, times, the bus and MRT line numbers, and when the next one leaves from which stop. If Maps asks "Choose destination" (several terminals), NovaAgent asks the user which one and runs again with the answer. NovaAgent returns to the front with the Home action (it is the home screen; a background app can't start its own activity).

Still to do, in order (model: Gemma 4 E2B, decided 2026-12-16):

1. ~~Let the model see the whole screen.~~ **Built 2026-12-16** (unit-tested, tried on the phone): `read_screen` gets up to 2,000 characters instead of 600, cut at a whole line; labels are shortened to 60 for the model; only the newest screen stays in the prompt.
2. ~~Try E2B on screen tasks.~~ **Tried 2026-12-16 on the S22 Ultra:** 3.0 GB PSS, 19/20 on the tool prompts (the miss was the harness prompt exceeding 2,048 tokens, not a wrong choice). Open an app, read it and describe it: worked, 7 s. Tapping inside another app: failed. Why:
   - The confirm card is in NovaAgent, hidden behind the app being controlled, so it times out; going back to NovaAgent changes the screen.
   - Words like "read" also offer the file tools, which fill the prompt and push out the screen tools.
   - After reading a screen, later requests in that chat need a card even to open an app.
   - E2B once said it had tapped something when the tap had failed, so code must check each step.
3. ~~Task loop.~~ **Built 2026-12-16** as `use_app` + `brain/ScreenTask.kt` ([design](../superpowers/specs/2026-12-16-screen-task-mode-design.md)): one approval per task, own short prompt, 15-step limit, risky taps ask again. On the phone with Gemma 4 E2B:
   - Works: open Calculator and tap 5 (one approval, one tap, then it finishes).
   - Not reliable: tasks that need several right choices. "12 plus 7" never pressed +, and "open Settings, tap Display" tapped the wrong item.
   - Not tried on the phone: the second approval for send, pay or delete.
   - **Next (owner's idea):** a skill that opens the exact Settings page directly with the [`android.provider.Settings`](https://developer.android.com/reference/android/provider/Settings) actions, so settings need no tapping. `open_settings` (`agent/tools/OpenSettings.kt`) already does this for a few pages; extend it.
4. **Hand back** for logins, OTPs and payments ([18](18-hand-back-to-user.md)) and the shared action gate ([11](11-risk-gate-and-untrusted-tags.md)). Both are needed before the loop is used for real.
5. **Ready-made skills** for the most-used apps, in the style of `compare_routes`: faster and more reliable than the loop.

Open: which app task the loop should handle first.

Not planned: FunctionGemma as a separate tool-calling model. E2B already picked the right tool in 20 of 20 prompts, and FunctionGemma would need training on our tools and more memory.
