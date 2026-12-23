# Phone checks still to do

Built features that have not been checked on the phone (or the Mac) yet. Rules in `AGENTS.md`: NovaAgent in front before every tap, Deny or Cancel only, and at night (22:00–08:00) only silent requests.

| Area | Check | Night? |
|---|---|---|
| Skills | Morning briefing, "where is my file" run start to finish | yes |
| Skills | Bedtime run start to finish (sets an alarm) | day only |
| Memory | Long everyday use: no junk saved, real facts kept, "I moved to Pune" replaces the old fact, replies use the facts | yes |
| Scheduled tasks | A run after a night of deep Doze; tasks fire after a reboot; a run on Qwen3.5-2B (the notification makes a sound) | day only |
| Files | `create_file` (txt, md, pdf), then open it | yes |
| Web | `fetch_page` on a real page | yes |
| WhatsApp | Group chats; "him", "this chat" mean the open chat; the reply says "sent" only after a real send | yes, Deny |
| YouTube | A bare "play" resumes | day only |
| Messages | The SMS path (`message`) shows its card | yes, Deny |
| Voice bubble | Tick and cross on a card; "which one?"; typing into a message; a command after the model unloads | yes, Deny |
| Reply stats | Under bubble replies and in the Mac app | yes |
| Mac app | The Mac test of feature 41 (tools, cards, chat) | Mac |
