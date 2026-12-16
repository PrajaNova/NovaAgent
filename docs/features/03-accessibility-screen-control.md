# Feature 3: Screen control through Accessibility (later stage)

Status: done (2026-12-16): service, screen tools and the Maps skill are built and tested on the phone. The items under "Still to do" are deferred to later features. Originally an idea for a later stage (2026-12-15). Matches the original Stage 3
("accessibility automation, optional"). Reference: PokeClaw (`agents-io/PokeClaw`, Apache-2.0), which runs a
phone agent over Android Accessibility.

## Summary

An optional mode where the phone brain can read what's on screen and tap, type and scroll in other apps, for
tasks Draco's direct tools can't do ("reply to Mom on WhatsApp", "turn on Do Not Disturb in Settings",
"search YouTube for lofi"). Off by default, behind Android's Accessibility permission and explicit consent.

## Why later, not now

- Draco's direct tools (intents: call, message, alarm, open app, files, toggles) are fast and safe. Qwen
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

## Safety rules (Draco's, not PokeClaw's)

- Off by default; turning it on shows what it can do and links to Android's Accessibility settings. Draco
  never turns it on itself.
- Every task shows a plan card first ("Open WhatsApp → find Mom → type 'running late' → send"), and nothing
  runs until the owner taps **Do it**. A spoken "yes" never approves it (same rule as other tap-only cards).
- Anything outward (send, post, pay, delete, install) needs its own tap at the moment it happens.
- Screen text is untrusted: it taints the turn (the existing taint rule), and the step limit applies.
- Never touches password fields, banking/payment apps or system security screens; a deny list in code.
- A persistent notification while a task runs, with Stop.

## Architecture sketch

- `DracoAccessibilityService` (manifest-declared, `canRetrieveWindowContent`), exposing `readScreen()`,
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
- `read_notifications` / `reply_notification`: `DracoNotificationListener` keeps the last 50 notifications in memory only; replies go through the notification's own Reply action after a tap-only card showing the exact words. Needs Settings → Notification access.
- Screen control foundation: `DracoAccessibilityService`, `ScreenOutline` (numbered, at most 40 lines of 60 chars; password fields marked, payment/security apps denied) and tools `read_screen`, `screen_tap`, `screen_type`, `screen_scroll`, `screen_press`. Tap and type need a tap on a card; `read_screen` taints the turn like other untrusted text, so later steps in that turn also need a card.

- `compare_routes` (first skill, tested on the S22 Ultra): opens Google Maps directions, reads the route cards through the service and returns the options as the reply itself (`ToolSpec.directText`, so the 2B model can't garble bus numbers). Driving gives "Selected: 14 minutes via ... has tolls (6.1 km)" plus alternatives; transit gives duration, times, the bus and MRT line numbers, and when the next one leaves from which stop. If Maps asks "Choose destination" (several terminals), Draco asks the user which one and runs again with the answer. Draco returns to the front with the Home action (it is the home screen; a background app can't start its own activity).

Still to do:

1. Task loop with its own step budget (today `PhoneBrain.MAX_TOOL_ROUNDS` is 3), a plan card ("Open Maps → …") approved once, and a persistent Stop notification.
2. Hand-back card for logins, OTPs and payments (feature 18), and the shared action gate (feature 11).
3. More skills in the same style (one tool call that drives an app and returns a ready reply). A general multi-step loop is only needed if skills can't cover what the owner asks for.
4. Proactive WhatsApp monitoring (alert when a message arrives) needs scheduled/triggered tasks (feature 09).
5. Tool count is 29: feature 06 (capability groups) is due soon.
