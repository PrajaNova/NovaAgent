# Agent Launcher — Stage 1 Design

Date: 2026-12-14
Status: Approved 2026-12-14; §6A (glass look) added 2026-12-14 by owner choice
Working title: **Draco Launcher** (placeholder name — builder's call until the owner picks one)

## 1. Intent and why

The owner wants their own Android home-screen app (launcher) for their **Samsung Galaxy S26 Ultra** that:

- feels as **fast and clean** as the LineageOS launcher (near-stock, nothing extra),
- looks **calm and text-only** like Minimalist Phone (no icon grid, only the apps you need),
- is **agent-native**: the main way to get things done is to type or say what you want, and an AI agent does it.

The owner already has the Gemini and Claude apps installed and wants to use that kind of AI. Those apps are closed and can't be used as the agent's brain, so the launcher uses **Gemini Nano on the phone** (through Google's ML Kit GenAI Prompt API; the S26 Ultra is listed as supported). It can also use an **optional cloud API key** (Gemini or Claude) for harder requests, and **hand off** to the installed Gemini and Claude apps.

This is a personal project, built for the owner's own phone.

## 2. Staged roadmap (context; only Stage 1 is in scope)

- **Stage 1 (this doc):** minimal text launcher + agent that does everyday tasks through standard Android intents.
- **Stage 2 (later):** notification summary, screen-time questions, focus mode / app blocking / launch delay.
- **Stage 3 (later, optional):** in-app automation through accessibility access, sideloaded only.
- **Later:** expose launcher actions through Android **AppFunctions** so the Gemini app can drive the launcher ("Hey Gemini, start focus mode"). Currently Google only allows this for preview partners.

## 3. Goals (Stage 1)

1. The phone's default home screen, and a complete replacement for One UI Home for daily use.
2. Text-only home screen: clock, date, favourite apps as text, and an agent bar.
3. All-apps list: A–Z text list, instant search, hide apps.
4. Agent bar that works as **search and agent in one**: typing filters apps live, and submitting a sentence runs the agent.
5. Simple commands run **instantly on the phone without any AI** (local command parser).
6. Other requests go to **Gemini Nano on the phone**. When a cloud key is set, the owner can send a request to Gemini or Claude in the cloud with one tap (the "Ask Claude" / "Ask Gemini" button on the result card), and the cloud is also the automatic backup when Nano fails.
7. Agent can act through a fixed set of tools (see §7).
8. Hand off to the installed Gemini and Claude apps.
9. Fast: see the performance targets in §9.

## 4. Non-goals (Stage 1)

- Notification reading or summaries, screen-time stats, focus mode, app blocking, launch delay (Stage 2).
- Acting inside other apps through accessibility (Stage 3).
- AppFunctions integration (later). The tool registry is designed so it can be exposed later.
- Home-screen widgets, icon packs, icon grids, folders, multiple home pages.
- Play Store release. The owner installs it with Android Studio or adb.
- Tablet or foldable layouts. Phone portrait only; landscape just has to not break.
- Multiple languages. The UI is English only; voice and agent input are English first.

## 5. Anti-goals (failure even if it "works")

- **Slower than One UI Home** at going home, opening the app list, or searching. Speed beats features.
- **Contacting someone without the owner seeing it first.** Calls and messages always need a visible confirm step.
- **Clutter creeping back:** no badges, no suggestions feed, no ads, no tracking or analytics.
- **Sending data to the cloud silently.** The UI shows when a request is about to go to a cloud model, and cloud is off unless a key is set.

## 6. What the owner sees

### 6.1 Home screen

```
┌─────────────────────────┐
│                         │
│  09:41                  │   large clock (tap → Clock app)
│  Mon, 14 Dec            │   date (tap → Calendar app)
│                         │
│  Phone                  │   favourites: up to 7, text only,
│  Messages               │   owner-ordered; tap opens app,
│  Camera                 │   long-press → app menu
│  Spotify                │
│  Maps                   │
│                         │
│ ┌─────────────────────┐ │
│ │ ✦ Ask or search…  🎤│ │   agent bar
│ └─────────────────────┘ │
└─────────────────────────┘
```

- **Swipe up** anywhere to open the **all-apps drawer**. This is the only way to open it.
- **Tap the agent bar** to open the **agent chat** right there on home, with the keyboard up. *(Owner change 2026-12-14; replaces the earlier "live app matches" idea.)*
  - The home bar is **only for talking to the agent**, like the Gemini or Claude chat apps. It never suggests apps while you type.
  - Each message you send appears as your bubble. The agent replies in glass cards below it: answers, "done" results, confirm cards, contact choices, and fallback cards. These form a scrolling chat thread above the bar.
  - The thread lasts until you close it (Home press, or the ✕ on the thread). Nothing is saved after that.
  - **Context:** for the cloud and Nano models, the last 6 messages of the open thread are sent along, so follow-ups like "make it 10 minutes instead" work. The instant command reader only sees the latest message.
  - Back or tapping outside hides the keyboard. A second Back closes the chat.
- **Drawer search is only for app search.** The drawer's search pill filters apps and has no agent or spark button. Enter opens the top match.
- Swipe down to open the notification shade. *(Uses the hidden `StatusBarManager.expandNotificationsPanel` method, called by reflection, with the `EXPAND_STATUS_BAR` permission. Test this early on the S26 Ultra. If it doesn't work, drop the gesture. Stage 1 never adds an accessibility service for it. Settled by the builder check.)*
- Double-tap the empty area to lock the screen. *(Builder's call: on Android 9+ a launcher can only lock the screen through an accessibility service. If that would force accessibility access in Stage 1, drop this gesture. Owner decision: optional, fine to drop.)*
- Long-press the empty area to open launcher settings.
- Press Home while already on home to close any open list or result card.
- **Next calendar event under the date:** not in Stage 1, because it needs calendar permission. It can come later.

### 6.2 All-apps list

- A–Z list of app names. One text style. A letter index on the right edge for fast scrolling.
- Typing in the bar filters the list. Matches are fuzzy, prefix matches rank first, and if exactly one app matches, pressing Enter opens it.
- Hidden apps don't appear in the list. They do appear in search results, marked "hidden", so the owner can still reach them.
- Long-press an app to get: Add to / remove from favourites · Hide / unhide · App info · Uninstall.
- Work-profile and Secure Folder apps are listed if Android reports them (LauncherApps covers all profiles), with a small "work" tag.

### 6.3 Agent bar and result card

- **While typing:** live app matches appear above the bar.
- **On submit** (Enter or the send button) the request goes to the command router (§8). A **result card** appears above the bar. It shows the request's state, then a short answer or what was done ("Timer set for 10 min"). It closes on tap-away, Home, or after a few seconds once an action has been done.
- **Mic:** voice input through Android's built-in SpeechRecognizer (prefer on-device recognition when available). The transcript fills the bar, then submits automatically.
- **Long-press the bar:** a small menu with **Ask Gemini** (opens the Gemini app as the assistant) and **Send to Claude** (shares the current text with the Claude app, or opens Claude if the bar is empty).
- **Confirm card:** actions that contact a person, or that can't be undone, show a card ("Call Mom — +91 98…") with **Do it / Cancel**. The action only runs after the owner taps.
- **"Ask cloud" button:** when a cloud key is set and the toggle is on, every Nano `answer` card shows a small **Ask Claude** / **Ask Gemini** button (named after the configured provider). Tapping it re-sends the same request to the cloud model and replaces the card's content with the cloud answer. Action results (tool calls) don't show this button. *(Owner decision: Nano always answers first; the cloud is one tap away.)*
- **Cloud indicator:** when a request is about to go to a cloud model, the card says "Asking Claude…" or "Asking Gemini (cloud)…" so it's never silent.

### 6.4 Settings (long-press home or the bar menu)

- Theme: pure black (default) / dark / light. Font size: small / medium / large.
- Favourites: add, remove, reorder (max 7).
- Hidden apps list.
- AI:
  - Gemini Nano status (available / downloading / not supported)
  - cloud provider (None / Gemini / Claude)
  - API key field, stored encrypted
  - "Use cloud for hard requests" toggle
- "Set as default home app" shortcut (opens the system's default-home setting).

## 6A. Visual design: Stitch "glass" look (owner decision 2026-12-14, replaces the text-only look)

The owner chose the glass design from their Stitch project "Clean Native Agent Launcher". Reference images are in `docs/design/stitch/` (`home.png`, `agent-command.png`, `app-drawer.png`). Where §6.1–6.3 say "text only" or "no icons", this section wins. The behaviour in §6 (gestures, menus, cards, confirm steps) is unchanged.

**What we take from Stitch**
- A misty, dusky backdrop with frosted-glass cards:
  - translucent dark panels (around 55% opacity) with a thin light border (around 15% white) and large rounded corners (around 24 dp)
  - a backdrop blur behind each card
- Teal accent pills for the main action. Outlined pills for the secondary one.
- A light glass card for the request the owner typed.
- **Home:** a large clock and date at top-left, an empty middle area where agent cards appear, a **dock** of favourite apps as glass icon buttons with labels, and a glass agent bar: "✦ Ask Draco or search apps…" with a mic.
- **App drawer:**
  - a glass search pill, "Search apps…", for app search only (no agent button)
  - filter chips
  - glass panels holding a 4-column icon grid
  - an A–Z letter index on the right
- **Icons:** white line-style icons inside glass circles. This uses Android 13+ *themed (monochrome) app icons*, tinted white. When an app has no monochrome icon, it shows the first letter of the app's name in the circle.

**What we leave for Stage 2** (needs data we don't read in Stage 1)
- Weather, the "brief items" line, and upcoming-event cards on home (calendar).
- The Slack digest and other summaries (notification access).
- "Suggested follow-ups" chips after an action.

**Decisions** (builder's calls, the owner may object):
- **Background:**
  - New theme **GLASS** is the default.
  - Its backdrop is a built-in misty dusk gradient (teal-grey to near-black, with a soft vignette). No photo ships with the app.
  - Settings adds **"Choose background photo"** through the Android photo picker (no permission needed). The picked image is copied into app storage.
  - Themes **BLACK** (pure black, solid dark cards, no blur; best for battery) and **LIGHT** stay available.
  - DARK is removed. Stored DARK values fall back to GLASS.
- **Blur:**
  - Backdrop blur uses the Haze library (`dev.chrisbanes.haze`, RenderEffect).
  - It applies only to the cards on screen, and only in GLASS theme.
- **Favourites:**
  - These are the dock. Max favourites becomes **5** (was 7) so the dock fits one row.
- **Drawer layout:**
  - "All apps" shows a **Recent** panel first: the 4 apps most often opened from this launcher, counted locally on the phone and never sent anywhere.
  - Then one A–Z icon-grid panel, which the letter index jumps through.
  - Chips:
    - **All apps** and **Work** (work-profile apps)
    - one chip per Android app category that has apps: Social, Productivity, Media, Games, Maps, News
    - Categories come from `ApplicationInfo.category`.
  - Typing replaces the panels with one results grid. Hidden matches show a "hidden" tag.
- **Fonts:** the system sans-serif. Small details like times use monospace, as in Stitch.
- **Agent's name** in the UI is "Draco" (Stitch used "Kestrel").
- **Performance targets in §9 are unchanged.** Icons load off the main thread with an in-memory cache. If blur makes the targets fail on the phone, blur is reduced before the targets are relaxed.

## 7. Agent tools (Stage 1)

Every action is a **tool** in one registry. Each tool has a name, a description, a typed parameter schema, a risk level, and an executor. The local parser, Gemini Nano, and the cloud models all go through the same registry. The registry can later be published as AppFunctions.

| Tool | What it does | How (Android) | Confirm? |
|---|---|---|---|
| `open_app(name)` | Open an app | LauncherApps / launch intent, fuzzy-matched on label | No |
| `call(contact_or_number)` | Start a call | Contacts lookup → `ACTION_DIAL` (dialer opens prefilled; the owner taps call) | Yes, if the contact match is ambiguous |
| `message(contact_or_number, text)` | Draft an SMS | `ACTION_SENDTO smsto:` with the body prefilled; the owner taps send in Messages | Yes (shows recipient + text) |
| `set_alarm(time, label?)` | Set an alarm | `AlarmClock.ACTION_SET_ALARM` | No |
| `set_timer(duration, label?)` | Start a timer | `AlarmClock.ACTION_SET_TIMER` with skip-UI | No |
| `add_event(title, start, end?, location?)` | Calendar event | `ACTION_INSERT` on Calendar (the owner saves) | No (the calendar app is the confirm step) |
| `web_search(query)` | Search the web | `ACTION_WEB_SEARCH` | No |
| `navigate(destination, mode?)` | Directions | `google.navigation:` / geo intent to Maps | No |
| `media(play/pause/next/previous)` | Control music | `AudioManager.dispatchMediaKeyEvent` | No |
| `open_settings(page)` | Open a settings page | `Settings.ACTION_*` (wifi, bluetooth, display, battery, sound, apps, …) | No |
| `flashlight(on/off)` | Torch | `CameraManager.setTorchMode` | No |
| `note(text)` | Save a quick note | Local storage in the launcher | No |
| `list_notes()` / `delete_note(id)` | Read or delete notes | Local storage | Delete: yes |
| `remind(text, time)` | Reminder notification | Local scheduled notification (inexact alarm is fine; ±few minutes acceptable) | No |
| `answer(text)` | Reply with text only (a question, not an action) | Shown in the result card | — |

Permissions are requested **at first use**, never up front:
- contacts, for `call` and `message` by name
- notifications, for `remind`
- microphone, for voice input

If a permission is denied, the tool falls back where it can (for example, it opens the dialer empty with a message) or says what's needed.

A request can produce **several tool calls** ("set a 10 min timer and play music"). They run in order. If any step needs confirmation, one confirm card lists every step.

## 8. Command router (how a request is handled)

```
input text
   │
   ├─► 1. Local parser  (regex/keyword grammar, no AI)
   │       matches → run tool(s) instantly
   │
   ├─► 2. Gemini Nano on the phone  (ML Kit GenAI Prompt API)
   │       prompt = tool registry schema + request + today's date/time
   │       model returns JSON: {tool calls} or {answer}
   │       validate against schema → run   (invalid → one retry → step 3)
   │
   ├─► 3. Cloud model (only if a key is set and "use cloud" is on)
   │       Gemini API or Claude API with native function calling
   │
   │       (also reached on demand from the answer card's "Ask cloud" button)
   │
   └─► 4. Fallback card: "I couldn't do that" + [Ask Gemini] [Send to Claude]
```

- **Local parser coverage** (Stage 1 minimum):
  - "open X" / bare app name
  - "call X"
  - "text/message X <body>"
  - "timer N min/sec/hr"
  - "alarm <time>"
  - "wake me at <time>"
  - "play / pause / next / previous"
  - "flashlight on/off" / "torch"
  - "note <text>"
  - "search <query>" / "google <query>"
  - "navigate to / directions to X"
  - "wifi/bluetooth/battery settings"
- **When to go to the cloud** (owner decision, option A):
  - **Automatically**, only when Nano fails, returns invalid output twice, or is unavailable.
  - **On request**, when the owner taps **Ask Claude / Ask Gemini** on an answer card (§6.3).
  - Nano's valid answers stand by default. Actions always stay on the phone unless Nano can't handle them.
  - There is no up-front "is this hard?" classifier.
- **Nano not available** (still downloading, or not supported): skip step 2. The settings screen shows the status.
- **Conversation memory:** only while the home chat thread is open, the last 6 messages are passed to the Nano and cloud models as context (spec §6.1). Nothing is saved after the thread closes.
- **Timeouts:** Nano 8 s, cloud 15 s. After that, show the fallback card.

## 9. Performance targets

Measured on the S26 Ultra, release build:

- Home button → home screen shown: no slower than One UI Home (eyeball check plus a frame-timing check; no dropped frames on the home transition).
- Swipe up → app list fully shown: < 150 ms.
- Search filter per keystroke: < 16 ms (no dropped frames) with 300+ apps installed.
- Local-parser command → action started: < 100 ms.
- Launcher process memory at idle: target < 100 MB. Gemini Nano runs in the system's AICore process and isn't counted.
- Cold start of the launcher process (for example after it's killed): < 500 ms to first frame.

How to hit them (builder guidance, not prescriptive):
- keep the app list in memory and refresh it on package-change broadcasts
- pre-compute search keys
- ship Baseline Profiles
- avoid heavy frameworks, including DI frameworks
- don't do disk or network work on the main thread
- load Nano and the cloud clients lazily, on first agent use

## 10. Constraints and technical decisions

Decided in conversation:
- **Native Android: Kotlin + Jetpack Compose.** No cross-platform framework.
- **AI is swappable:** one interface with several back ends (local parser, Gemini Nano, Gemini cloud, Claude cloud).
- **Gemini Nano on the phone is the default brain.** The cloud is optional and uses the owner's own API key.
- **No direct use of the installed Gemini or Claude apps as a brain.** They're closed. Handoff only.

Builder's calls (stated so the owner can object):
- minSdk 31 (Android 12), target and compile against the latest stable SDK. Only the owner's phone matters, and it runs Android 16+.
- Settings in DataStore, and notes and reminders in Room. Wire dependencies by hand; no DI framework.
- API key encrypted using an Android Keystore-backed key.
- Gemini cloud: plain HTTPS (OkHttp + kotlinx.serialization) against the Gemini REST API.
- Claude cloud: the official Anthropic Java SDK (`com.anthropic:anthropic-java`), per Anthropic's guidance for JVM/Kotlin. It loads lazily, on first cloud use.
- Model names are configurable in code. Defaults: `gemini-flash-latest` and `claude-opus-5-5` (effort `low` for quick replies, with server-side refusal fallbacks on).
- Single-activity app with the launcher `HOME` intent filter, `singleTask`, and no recents entry.
- Package name and app name: placeholder until the owner picks them.
- The project folder is not a git repository yet. The builder initialises git before the first commit.

## 11. Testing

- Unit tests:
  - local parser (many phrasings → expected tool calls)
  - router fallthrough logic
  - parsing and validating Nano / cloud JSON output against the tool schemas
  - fuzzy app search ranking
- Instrumented and manual checks on the S26 Ultra:
  - each tool's intent fires correctly
  - permission-denied fallbacks
  - set as the default launcher and survive reboot
  - the performance targets in §9
- AI back ends are behind the interface, so the router is tested with a fake model.

## 12. Left to the builder

- Exact typography, spacing, and animation, within "calm, text-only, pure black default".
- Local-parser grammar details beyond the minimum list.
- The Nano prompt wording and JSON format.
- Module and package structure.
- Whether the double-tap-to-lock gesture makes it into Stage 1 (see §6.1).
