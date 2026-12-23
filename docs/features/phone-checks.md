# Phone checks still to do

Built features that have not been checked on the phone (or the Mac) yet. Rules in `AGENTS.md`: NovaAgent in front before every tap, Deny or Cancel only, and at night (22:00–08:00) only silent requests.

| Area | Check | Night? |
|---|---|---|
| Skills | Morning briefing, "where is my file" run start to finish | yes |
| Skills | Bedtime run start to finish (sets an alarm) | day only |
| Memory | Long everyday use: no junk saved, real facts kept, "I moved to Pune" replaces the old fact, replies use the facts | yes |
| Scheduled tasks | A run after a night of deep Doze; tasks fire after a reboot; a run on the default model (the notification makes a sound) | day only |
| Files | `create_file` (txt, md, pdf), then open it | yes |
| Web | `fetch_page` on a real page | yes |
| WhatsApp | Group chats; "him", "this chat" mean the open chat; the reply says "sent" only after a real send | yes, Deny |
| YouTube | A bare "play" resumes | day only |
| Messages | The SMS path (`message`) shows its card | yes, Deny |
| Voice bubble | Tick and cross on a card; "which one?"; typing into a message; a command after the model unloads | yes, Deny |
| Reply stats | Under bubble replies and in the Mac app | yes |
| Mac app | The Mac test of feature 41 (tools, cards, chat) | Mac |
| Voice bubble | Bubble conversation with a real voice: "stop" ends it (the Mac `say` voice was heard as "Star") | yes |

## Checked

- **Bubble conversation, 2026-12-23 (S22, debug build on `feat/hands-free-voice`, speech played from the Mac with `say`):**
  - Three re-listens in a row after spoken replies heard the next request. The re-listen uses the echo-cancelling mic, and Samsung's noise suppression gives exact zeros in a quiet room; before the fix this ended every re-listen after about 2 s.
  - 12 s of silence ends the conversation (12.08 s measured), and the mic service stops.
  - The mic opens while a confirm card is shown; a spoken "no" cancelled it (`User cancelled`).
  - Opening NovaAgent mid-conversation stops the mic service and its notification.
  - The first tap after a fresh start no longer says "Voice needs a download".
