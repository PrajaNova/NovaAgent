# Draco Stage 2: the phone as an agent (voice, ACP agents, rich chat)

Date: 2026-12-15
Status: Draft, awaiting owner approval
Builds on: `2026-12-14-agent-launcher-stage1-design.md` (glass launcher, agent chat, tools, Nano/cloud backends)

## 1. Intent and why

The owner wants the **Galaxy S26 Ultra itself to be the agent**: "do all things for me over voice or text". They tried an agy-in-Termux setup (commit `810dd36`) and aren't happy with it:
- the voice is poor
- it feels slow
- the chat can't show images or files

Draco should feel like a real mobile agent:
- you talk or type
- it streams its answer and speaks it back
- it shows files, images and links properly
- it can act on the phone
- you choose which brain does the work

## 2. Owner decisions (from conversation)

- **Agents run on the phone** (option A), in Termux. They don't run on a Mac or server.
- **Brain picker** with:
  - **agy (Antigravity CLI via ACP)**
  - **Claude Code (via ACP)**
  - **On-device (S26 Gemini Nano)**
  - **Auto**
- **Voice option 1 (on-device):** on-phone voice-activity detection, a Whisper-class speech-to-text model with live words, and a natural neural text-to-speech voice. All of it runs locally, sentence-by-sentence speaking, barge-in, and spoken confirmations.
- Stage 1 rules still stand:
  - calls and messages never go out without the owner's yes
  - the home bar is the agent chat only, with no app suggestions
  - drawer search is for apps only
  - the glass look

## 3. What review of the current agy/Termux work found

These findings come from commit `810dd36`:
1. **Slow:** the bridge collects the whole ACP reply before answering HTTP (up to 90 s), so the UI shows only "Thinking…".
2. **Text only:** only `agent_message_chunk` text is forwarded. Tool-call progress, images and resources are dropped, and the cards render plain text only.
3. **Weak voice:** Android `SpeechRecognizer` and system TTS.
4. **Security, Important:** the bridge listens on `127.0.0.1:8765` with **no authentication**. Any app on the phone can send prompts to an agent with shell and Shizuku access.
5. **Fragile tool bridging:** launcher actions come back as a JSON "calls" hack inside the reply text.

Stage 2 replaces the bridge design. It reuses whatever is sound: the voice/settings scaffolding, the Termux setup script, and the phone-agent skill file.

## 4. Goals

1. **One ACP client inside Draco** (Kotlin) that drives any ACP agent running in Termux. It supports:
   - `initialize`, `session/new` (reused and kept warm)
   - `session/prompt`
   - streaming `session/update` notifications: message chunks, thought chunks, tool calls and their updates, plans
   - `session/request_permission`
   - `session/cancel`
   - image, resource and resource-link content blocks
2. **A small Termux relay (`draco-relay`)** that:
   - starts the chosen agent (agy or Claude Code) as a stdio process and keeps it running
   - pipes ACP messages between that process and Draco over a **token-authenticated** local socket
   - Draco starts it automatically through Termux's `RUN_COMMAND` intent, passing a fresh random token
3. **Draco's own phone tools for agents:** Draco runs a **token-protected local MCP server** that offers its tool registry (call, text, alarm, timer, calendar, notes, reminders, open app, settings pages, media, flashlight, …) and passes it to the agent in `session/new`. When an agent calls a tool, Draco shows its normal confirm card. This replaces the JSON "calls" hack.
4. **Agent permission requests become Draco cards:** "agy wants to run `rm …`". The options are **Allow once / Always allow this tool / Deny**, and they are spoken when voice is active. Nothing is approved silently except tools on the owner's "always allow" list. The regex "danger" filter goes away.
5. **Streaming, rich chat.**
   - Words appear as they stream.
   - Progress steps show as compact rows ("⚙ searching Downloads…", with expandable details).
   - **Markdown**: bold, lists, code blocks with copy, links.
   - **Images** inline, tap for full screen.
   - **File cards**: name, size and type icon, with **Open / Share** buttons through a FileProvider.
   - Thinking text is hidden by default, behind a "show thinking" toggle.
6. **On-device voice**, described in §7.
7. **Brain picker:** a chip at the top of the chat thread, also in Settings. The choices are:
   - agy
   - Claude Code
   - On-device
   - Auto: agy if the relay is healthy, else on-device, else the fallback card
   The local command parser still runs first for instant commands, with every brain.
8. **Speed targets** (S26 Ultra):
   - local commands under 100 ms
   - first streamed word from agy under 2.5 s on a warm session
   - voice end-of-speech to text under 0.8 s
   - first spoken audio under 1 s after the first sentence arrives
   - home transition and drawer targets from Stage 1 unchanged

## 5. Non-goals (Stage 2)

- Agents running off the phone (Mac or server).
- Cloud voice (Gemini Live), and wake words ("Hey Draco"). A wake word can come later.
- Notification reading/summary, screen time, focus mode. These remain a later stage.
- Driving other apps' UIs via accessibility. Agents may use Shizuku (`rish`) shell commands that the owner allows.
- Play Store distribution.

## 6. Anti-goals

- An agent doing something destructive or contacting someone **without a visible, approvable card**.
- **Any other app** being able to drive the agents or Draco's tools. Every local socket and server needs a per-launch random token.
- The launcher itself getting slower: voice models and the ACP client load lazily, and home stays instant.
- Speaking long walls of text. Speech reads a short spoken version, and the screen shows the rest.

## 7. Voice design (on-device)

- **Engine:** sherpa-onnx (Android/Kotlin API). Models are downloaded once from Settings into app storage, never bundled in the APK. Download progress and sizes are shown.
- **Voice-activity detection:** Silero VAD. It detects the start and end of speech, so there's no stop button.
- **Speech-to-text:** multilingual Whisper-class model (English, Hindi and Hinglish; owner may narrow this later). Live partial text comes from re-decoding the rolling audio about every 0.7 s, and the final text comes from end-of-speech.
- **Text-to-speech:** a natural neural voice (Kokoro-class multilingual, Piper-class as a lighter option). It speaks **sentence by sentence** as the reply streams. Markdown, code and long lists are skipped when speaking.
- **Interaction:**
  - Tap the mic to talk. Hold to talk while held.
  - **Hands-free mode** (setting) listens again for about 6 s after each spoken reply.
  - **Barge-in**: tapping, or voice detected while speaking, stops TTS immediately and listens.
  - **Spoken confirm**: "Send this to Mom? Say yes or tap Do it." A recognised "yes", "haan" or "confirm" counts as approval, but only for the card being asked about.
- **Fallback:** if the models aren't downloaded, use Android `SpeechRecognizer` and system TTS, and show a hint to download better voice.

## 8. Agents in Termux

- **agy:** `agy acp` (already installed by `termux/setup_termux.sh`). The phone-agent skill file is kept.
- **Claude Code:** Anthropic ships no Android build, and plain-Termux installs break on recent versions. Install it inside **Ubuntu via proot-distro** and run Claude Code's ACP adapter from there. The relay launches it with `proot-distro login ubuntu -- <claude acp command>`.
  - **Phase-1 spike:** confirm the adapter's current package name and that it runs under proot on the S26. If it can't run, the picker hides Claude Code and says why.
- **The relay keeps one warm process per agent** and restarts it if it dies.
- `termux-wake-lock` is held only while agy is replying: from `session/prompt` until its final response, and while a permission request is waiting for an answer. It is released about 10 s after the last reply (owner decision, battery). The idle relay holds no lock. On exit the relay unlocks (only if it holds the lock) before it closes its ports.
- `{"token","control":"ping","agent"}` is a health check that never attaches: it replies `{"ok":true,"warm":<bool>,"signedIn":<bool|null>}` and closes, so probes can't evict a running turn. Draco's warm-up adds `"start":true`, which also pre-starts the agent process (still without attaching).
- Relay and agy output goes to `~/.draco-relay.log` (rotated at 1 MB, one `.1` copy), not to Termux's command-result buffer.
- **Setup:** an updated `termux/setup_termux.sh` installs:
  - the relay
  - optionally proot Ubuntu and Claude Code
  - `allow-external-apps=true` in `~/.termux/termux.properties`, so Draco can start the relay
  Draco's Settings has a **"Agent setup" checklist**:
  - Termux installed
  - external apps allowed
  - relay reachable
  - agy signed in
  - Claude Code available
  Each item has a fix button where possible.

## 9. Files and storage

- Agents work in `/sdcard` (shared storage) so their files are reachable by Draco and other apps.
- Draco requests **"All files access"** (`MANAGE_EXTERNAL_STORAGE`) the first time a file card needs it, so it can thumbnail, open and share files that agents mention. This is a personal sideloaded app.
- Images in ACP content (base64) render directly. File paths in resource links get a file card.

## 10. Approaches considered

1. **Patch the existing HTTP bridge:** add streaming via SSE, a token and rich content. *Rejected:* it keeps two protocol translations (ACP→custom HTTP→Draco), so every ACP feature has to be re-mapped by hand. Tool bridging stays a text hack.
2. **Native ACP client in Draco plus a thin token-auth relay** (**chosen**). There is one protocol end to end, and streaming, permissions, images and tool calls come for free from ACP. Draco's tools are exposed through MCP. The trade-off is more Kotlin work now.
3. **Draco embeds the agents directly:** run agy or Claude as an Android library. *Not possible:* both are CLI programs that need a Linux userland, which Termux provides.

## 11. Constraints and builder's calls

- Kotlin + Compose, existing architecture (`AppGraph`, `CommandRouter`, `ToolExecutor`, glass components).
- The ACP client is plain Kotlin over a socket with kotlinx.serialization. No vendor SDK needed.
- The relay is a single file with no dependencies beyond Termux's Python (stdlib only, like today's bridge). The protocol:
  - first line `{"token":"…","agent":"agy|claude"}`
  - then raw NDJSON in both directions
- MCP server in Draco: streamable HTTP on `127.0.0.1` with a random port and a bearer token, started only while an agent session is open.
- Images use Coil (Compose).
- Markdown uses a small Compose markdown renderer (builder picks a lightweight, maintained one).
- Voice uses the sherpa-onnx Android AAR.
- `810dd36` items carried forward or replaced:
  - `TermuxAcpBackend` is replaced by the ACP client.
  - `VoiceController` is replaced by the sherpa engine, keeping its interface where it fits.
  - `SettingsScreen` is kept and extended.
  - The open Stage 1 Task 14 finding is folded into the chat rework: "Cancel" on one card must not strand another turn's running request.

## 12. Order of work (suggested phases)

1. **Agent core:**
   - relay with token, RUN_COMMAND start, ACP client, streaming chat with progress rows
   - permission cards and cancel
   - the agy brain and the brain picker
   - removal of the old bridge's no-auth server
2. **Rich chat:** markdown, images, file cards (Open/Share), and the Draco MCP tool server with confirm cards.
3. **On-device voice:** model download, VAD, speech-to-text with live words, streaming TTS, barge-in, spoken confirm, hands-free.
4. **Claude Code:** proot install script, ACP adapter, picker entry and setup checklist. The phase-1 spike decides whether it's feasible.
5. **Speed and polish:** warm sessions, latency measurements against §4.8, baseline profile, release build.

## 13. Testing

- **Unit tests:**
  - the ACP client against a fake agent: scripted NDJSON for streaming, permissions, cancel, images and resource links
  - relay token handling: a wrong token is refused
  - the MCP tool server: auth, tool listing, tool call leading to a confirm card
  - the chat thread state machine
  - sentence splitting for TTS
  - voice state machine: listening, thinking, speaking, barge-in
- **On the S26:** real agy session, real voice models, latency numbers, and a file and image round trip. The owner checks Claude Code under proot.

## 13A. Ownership note

The owner asked that **agy (Antigravity CLI) implements and reviews** the remaining work. Claude coordinates.

## 13B. Decisions from the builder check (Claude's calls; owner may override)

1. **How agents reach Draco's tools:**
   - Draco offers its tools as an HTTP MCP server with a bearer token.
   - If agy's or Claude's ACP adapter accepts only stdio MCP servers, or drops custom headers, the relay provides a tiny stdio shim (`draco-mcp-shim`) that forwards to Draco's HTTP server with the token.
   - Phase 1 spikes this first.
2. **"Always allow" and shell commands** (safety rule; the owner should check this one):
   - **Shell/exec tools never get a blanket "Always allow".**
   - "Always allow" for shell is keyed on the **exact program** (for example `termux-battery-status`, `fd`, `rg`, `pdftotext`).
   - Commands that delete, change system settings, or call `rish`/`am`/`pm`/`settings`/`svc`/`cmd`, or send SMS/calls, **always ask**.
   - Read-only file tools (read, list, search) can be always-allowed per tool.
   - The allow list is viewable and clearable in Settings.
3. **Switching brains mid-chat:**
   - Each brain keeps its own session.
   - When you switch, the last 6 turns of the visible chat go to the new brain's first prompt as context.
   - Auto's fallback to on-device works the same way.
4. **Auto and a cold relay:**
   - Draco starts the relay in the background when the launcher starts, if agy or Claude is configured.
   - In Auto, a relay that isn't ready **within 300 ms** counts as unavailable for that turn: Auto uses on-device and shows "agy is starting…". No turn waits on a cold Termux start unless the owner picked agy or Claude explicitly. Then it waits, showing "Starting agy…".
5. **Spoken length:**
   - Speech starts with the first sentence as it streams, and stops after about **2 sentences or 20 seconds**, whichever comes first. Code blocks, lists and tables are never spoken.
   - The rest shows on screen ("more on screen").
   - The phone-agent skill and system prompt tell agents to **open every reply with a one- or two-sentence spoken summary**.
6. **Restarts and backgrounding:**
   - The relay token is generated once and stored in Draco's encrypted key store, then handed to the relay at each start, so a restarted Draco reconnects to the warm agent. "Reset agent connection" in Settings rotates it.
   - While a turn is running or voice is active, Draco runs a **foreground service** with a small "Draco is working" notification. Turns and voice survive when an agent opens another app, or when you leave the launcher.
7. **New message while one is still answering:** like chat apps, sending a new message (typed or spoken) **cancels** the running turn (`session/cancel`). That turn's card shows "Stopped", and the new one starts. Barge-in by voice first stops speech. If you then say something, it becomes the new message and cancels the old turn.

## 14. Left to the builder

Exact sherpa-onnx model files and quantisation, the markdown library, relay internals, card layouts within the glass style, and the voice UI animation.
