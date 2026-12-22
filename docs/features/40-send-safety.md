# 40. Send safety (stub)

Status: planned. For now, `whatsapp.send` and `whatsapp.reply` run without a confirm card in all builds, including tainted turns (owner decision 2026-12-22, see [39-app-tools.md](39-app-tools.md) Fix round 5 and `RUN_WITHOUT_ASKING_FOR_NOW` in `packages/nova-policy/src/lib.rs`). Every other Outward tool still asks.

## Why safety comes back

- **Wrong contact from saved facts:** on a phone test, the 2B model once filled `whatsapp(send, contact="Mahi", ...)` from the saved fact "User will be called mahi on any message" instead of the chat being continued.
- **Prompt injection from read data:** once a turn has read messages, notifications, files, the screen, the calendar or the web, untrusted text could steer the model into sending a message the user did not ask for.

## Ideas to choose from later

- **Undo window:** wait a few seconds before sending, with a cancel button shown in both the chat and the voice bubble.
- **Card only for unnamed contacts:** skip the confirm card when the contact was named in the user's words; ask when it came from memory, the open screen, or nowhere.
- **Per-contact always-allow:** remember trusted contacts separately so frequent chats stay fast while new ones ask.
- **Ask in a tainted turn:** allow card-free sends only in clean turns, and require confirmation after reading external/user data.
- **Daily limit:** cap how many card-free sends can run per day before asking again.
