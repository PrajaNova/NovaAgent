# NovaAgent features

What the app does today, what is only a screen so far, and what comes next. Designs and build order are in [docs/features](docs/features/README.md).

## Built

### Chat and models
- Chat with a model that runs on the phone. Replies are in English. Gemma 4 E2B is the default, and Qwen3 1.7B is also listed. Nothing downloads until you tap Download. Other `.litertlm` models can be added by link.
- Model settings, a model picker, and a memory check before a model loads.
- First-run setup: a welcome page, then choose a model to download (or choose later).
- Chats are saved on the phone: reopen, continue, search, share or delete them.
- [Memory](docs/features/07-memory-from-user-words.md) of facts you tell it, which you can view and delete.
- Attachments: ask about photos, files and scanned paper. Photos and scans need a model that can see, such as Gemma 4 E2B.

### Voice
- Speech recognition on the phone (Whisper), in English and Hindi.
- Spoken replies with Pocket TTS in English, and Android's own voice for Hindi.
- Talk mode for a hands-free conversation. You can't reliably talk over loud replies yet.

### Phone actions

"Asks first" means nothing happens until you approve it.

| Area | Actions | Asks first |
|---|---|---|
| Apps | Open an app, a link or a settings page; control media | |
| Apps | [Carry out a task inside another app](docs/features/03-accessibility-screen-control.md) (in progress) | Yes |
| People | Open the dialler with a number filled in | |
| People | Prepare a text message or an email, which you then send yourself | Yes |
| People | Reply to a notification | Yes |
| Time | Alarms, timers, reminders; add and read calendar events | |
| Time | [Scheduled tasks](docs/features/09-scheduled-and-triggered-tasks.md) at set times | Yes |
| Notes | Save and list notes | |
| Notes | Delete a note; forget a remembered fact | Yes |
| Files | Find, open, read and [create files](docs/features/22-create-files.md) | |
| Files | Delete files | Yes |
| Web and maps | Web search, read a page, compare routes | |
| Web and maps | Open directions or a map search | Yes |
| Device | Battery, storage and Android version; flashlight | |
| Device | System toggles (needs [Shizuku](https://shizuku.rikka.app/)) | Yes |
| Notifications | Read recent notifications | |

Some other actions can also ask first, for example after the assistant has read outside text.

### Skills

[Skills](docs/features/04-skills-as-text-files.md) are text files that teach the assistant a routine: Bedtime, Documents, Find my file, Gmail, Maps, Messaging, Morning briefing, Research, Summarize content, WhatsApp and YouTube.

## Screen only, not working yet

These screens exist so the design can be checked. They don't do their job yet.

- Make a widget, Create video, Create music and Deep research in the + menu
- Library, Assistants and Notebook
- Connectors for email, music and smart home
- Account, Usage and cost, Notifications, Chat history and Delete my data in Settings

## Next

1. Finish [screen control](docs/features/03-accessibility-screen-control.md), with the [action gate](docs/features/11-risk-gate-and-untrusted-tags.md), [handing back to you](docs/features/18-hand-back-to-user.md) for logins and payments, and [tool-loop limits](docs/features/21-tool-loop-limits.md)
2. [Run records](docs/features/17-run-records-and-replay-viewer.md) that show why a task failed
3. [Capability groups](docs/features/06-capability-groups.md)
4. [Moving memory between phones](docs/features/24-memory-transfer-and-mac-refine.md)
5. [Checking numbers and names](docs/features/14-answer-evidence-sources.md) in answers
6. ["What did I miss?"](docs/features/10-notification-triage.md), [correcting a running task](docs/features/12-steer-a-running-task.md) and [named routines](docs/features/08-route-replay-macros.md)
