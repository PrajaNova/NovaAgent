# Feature 33: ScreenReader — a clean screen list, YouTube search-and-pick, WhatsApp read-and-send

Status: **built, tested on the S22** (2026-12-21). Branch: `screen-reader`. Still to check on the phone: group chats, bare "play" to resume, SMS path. Builder: `agy`; Claude briefs, reviews, builds and tests on the phone (AGENTS.md).

- Design: [`docs/superpowers/specs/2026-12-21-screen-reader-design.md`](../superpowers/specs/2026-12-21-screen-reader-design.md)
- Plan: [`docs/superpowers/plans/2026-12-21-screen-reader.md`](../superpowers/plans/2026-12-21-screen-reader.md)

## Why

Gemma picks what to tap from a numbered outline of the screen. On busy apps (YouTube above all) that outline is full of icons, chips, avatars and ⋮ menus, and titles hide in nested descriptions, so "play the second one" taps the wrong thing. WhatsApp could only open a chat with a ready message through `wa.me`; the owner wants NovaAgent to read the chat, write a fitting message and send it, for people and groups.

## What the user gets

- **Every app:** the model sees a short typed list instead of the raw screen:
  ```
  [1] (BTN) Search
  [2] (CARD) Mom | 9:45 AM | Did you reach?
  [3] (CARD) Rahul | 9:12 AM | See you at 6
  ```
- **YouTube:** "play Arijit songs" → "I found these: 1. … 5. … Which one should I play?" → "two" → it plays, with no confirm card. A bare "play" still resumes.
- **WhatsApp:** "message Rahul on WhatsApp that I'll be late" → NovaAgent opens the chat through WhatsApp's own search (people and groups), reads the last messages, writes a message that fits, shows the confirm card, then types and sends. Several matching chats → it asks which one.
- **No app named:** "message Rahul" → "WhatsApp or text message?"

## Design in short

- `ScreenReader` (was `ScreenOutline`): merges each tappable item and its texts into one line, drops hidden and tiny items (24 × 18 dp), sorts by row then left, tags `INPUT` / `CARD` / `BTN`. Taps fall back to a gesture at the item's centre when a normal click fails.
- Per-app modules (`AppScreen`) clean the list for one app: `YouTubeScreen`, `WhatsAppScreen`. A new app is one new file.
- Tools: `search_youtube`, `play_youtube`, `read_whatsapp_chat`, `send_whatsapp`.
- No NewPipeExtractor and no YouTube or WhatsApp server API (GPL licence, a new dependency, only helps one app). An official YouTube API can go behind `search_youtube` later.

## Safety

- Policy lives in `nova-policy`: `search_youtube` and `read_whatsapp_chat` read the screen and taint the turn; `send_whatsapp` always asks (✓✓ never skips it here, because the chat was read); `play_youtube` always runs (owner, 2026-12-21) but only plays from the list it returned.
- Denied apps (payments, wallets, password managers, system screens) and password fields stay untouched.
- Automated phone tests tap ✗ only; real screen dumps are never committed.

## Prerequisites

- 03 Screen control (the accessibility service and `ScreenTask`).
- Accessibility service gets `canPerformGestures`; the user may have to switch NovaAgent's screen control off and on once after updating.
