# NovaAgent features

What the app does today, what is only a screen so far, and what comes next. Plans are in [docs/features](docs/features/README.md); checks still to do on the phone are in [phone-checks](docs/features/phone-checks.md).

## Done

### Chat and models
- Chat with a model that runs on the phone through llama.cpp in the Rust core. Default: LFM3-Omni-2B (Q4_0, with its projector), which also hears, speaks and sees; LFM3-1.7B and Qwen3.5 2B and 4B are built in as text-only options. Nothing downloads until you tap Download; other `.gguf` models can be added by link. Replies are in English.
- Native tool calling: llama.cpp renders the prompt from the model's own template and parses its tool calls.
- Faster turns: a stable system prompt (today's date; the exact time comes from `get_time`), the prompt cache kept on disk, the model kept loaded while the bubble is on, and a short round after `search_tools`.
- Reply stats under each on-device reply: tokens, tok/s and llama.cpp time.
- One hosted model, off by default: Claude with your own key, or an OpenAI-compatible server. Picked chat by chat, typed chat only, same tools and rules.
- Model settings, a model picker, and a memory check before a model loads. First-run setup.
- Chats are saved on the phone: reopen, continue, search, share or delete them.
- Memory of facts you tell it, which you can view and delete.
- Attach files and ask about them. Photos and scans are read by LFM3-Omni; other models say to switch in Model settings.

### Voice
- LFM3-Omni hears your words and speaks the reply itself (female or male voice). Any other model, or Voice engine set to Voice pack, uses the voice pack (≈ 240 MB: Moonshine listens, Supertonic speaks, 10 voices and a speed setting); the model then loads text-only. English only. Voice detection and "Hey Nova" serve both.
- Short spoken replies; the rest stays on screen.
- Talk mode for a hands-free conversation.
- The voice bubble shows over every other app whenever NovaAgent is not in front, with the same assistant and history as the chat.

### Phone actions

"Asks first" means nothing happens until you approve it.

| Area | Actions | Asks first |
|---|---|---|
| Apps | Open an app, a link or a settings page; control media | |
| Apps | Carry out a task inside another app (screen control) | Yes |
| YouTube | Search, list what's on screen, play by number, pause, resume, go back | |
| WhatsApp | Read, summarize, list unread | |
| WhatsApp | Send and reply | Not for now |
| People | Open the dialler; prepare a text message or an email | Yes |
| People | Reply to a notification | Yes |
| Time | Alarms, timers, reminders, the time; add and read calendar events | |
| Time | Scheduled tasks at set times, answered as a notification | Yes, to add |
| Notes | Save and list notes | |
| Notes | Delete a note; forget a remembered fact | Yes |
| Files | Find, open, read and create files (txt, md, pdf) | |
| Files | Delete files | Yes |
| Web and maps | Web search, read a page, compare routes | |
| Web and maps | Open directions or a map search | Yes |
| Device | Battery, storage and Android version; flashlight; brightness; media and alarm volume | |
| Device | System toggles (some need [Shizuku](https://shizuku.rikka.app/)) | Yes |
| Notifications | Read recent notifications | |

Other actions also ask first once the assistant has read outside text in that turn.

### Skills
Text files that teach the assistant a routine, found with `search_tools`: Alarms and timers, Bedtime, Calendar, Calls, Device, Documents, Files, Find my file, Gmail, Maps, Media, Messaging, Morning briefing, Notes, Phone settings, Research, Summarize content, Web, WhatsApp and YouTube.

### Mac app
NovaAgent for macOS in SwiftUI on the same Rust core, policy and stores (`apps/apple/`, built with `scripts/build-mac-app.sh`).

### For development
Run traces saved on the phone (`traces.db`), with a live view on the Mac in debug builds (`apps/nova-dash`).

## Screen only, not working yet

These screens exist so the design can be checked. They don't do their job yet.

- Make a widget, Create video, Create music and Deep research in the + menu
- Library, Assistants and Notebook
- Connectors for email, music and smart home
- Account, Usage and cost, Notifications, Chat history and Delete my data in Settings

## Next

The build order is in [docs/features](docs/features/README.md): hide OTPs and banking in notifications, the due phone checks, an answer at the round limit, hand back for logins and payments, then send safety for WhatsApp.
