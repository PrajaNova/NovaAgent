# Operate other apps

NovaAgent works inside other apps: through screen control, through app tools that do the work in code, and through Android calls.

## Built
- **Screen control:** the accessibility service, `read_screen` (a model tool: reads the screen, taints the turn), `use_app` (`ScreenTask`), `screen_confirm` for risky taps (host-only: the screen task calls it, the model never does). `ScreenReader` turns a screen into a short typed list (`[2] (CARD) Mom | 9:45 | Did you reach?`); per-app modules clean YouTube and WhatsApp screens. Denied apps (payments, wallets, password managers, system screens) and password fields are never touched.
- **App tools** (code navigates, reads and words the result; the model fills in a few parameters): `whatsapp` (send, read, summarize, reply, unread) and `youtube` (search, list, play, resume, pause, back). For 10 minutes after one of them runs, a follow-up ("pause", "play 2", "go back") gets that tool offered directly.
- **Android calls:** `open_settings` pages, `display_sound` (brightness, media and alarm volume, runs without asking), `toggle` (always asks), `open_link` for an allow-list of hosts, `media`, `flashlight`.
- **Voice bubble:** shows over every other app whenever NovaAgent is not in front; voice only; the same turn loop and history as the chat. A spoken command is permission for ordinary taps, typing and scrolling in the app in front; risky taps still get a card.

## To build

### 1. Hand back for logins, codes and payments
When a screen task reaches a password field, a code screen or a payment, NovaAgent stops and says "Your turn: enter it, then tap Continue". It waits for Continue or Stop (with a timeout), reads the screen again and goes on. Detection is code: `isPassword` fields, OTP and payment words on the screen, denied apps. It never reads or stores what the user typed. A safety requirement for screen control, not an extra.

### 2. Fixes from the WhatsApp bubble test (2026-12-21)
- The "message appeared" check passes when the same text was sent earlier in that chat, even if this send failed. Compare against the messages that were there before the send.
- Summarize asks "Would you like me to suggest a reply?" instead of giving one: change the WhatsApp tool's wording.

### 3. More kits, only when a request needs one
A kit is one tool with an action table, one `nova-policy` class per kit, at most ~25 actions. Candidates: `communicate` (dial, compose, share), `apps` (app info, Play Store page). Add a row, not a new tool.

## Not doing
Screenshots for apps without labels, a wake word, typed commands in the bubble, a YouTube or WhatsApp server API.
