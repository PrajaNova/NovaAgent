# ScreenReader: a clean screen list, with per-app modules for YouTube and WhatsApp

Date: 2026-12-21. Status: approach approved by the owner; owner answers folded in; doc awaiting approval.

## Why

Gemma reads the screen as a numbered outline (`ScreenOutline` in `host/phone/Screen.kt`) and picks a number to tap. On busy apps the outline is full of noise: small icons, filter chips, avatars, ⋮ menus, Shorts shelves, and video titles hidden in nested `contentDescription`s. So "play the second one" or "play <title>" lands on the wrong item, and the current YouTube flow ("open results, then `use_app` taps the first video") often fails. WhatsApp can only open a chat with a ready message (`wa.me`); the owner wants NovaAgent to read the chat, understand it, write a fitting message and send it.

## Goals

- One shared module, **`ScreenReader`**, turns any app's screen into a short typed list the model can act on:
  ```
  [1] (BTN) Search
  [2] (CARD) Mom | 9:45 AM | Did you reach?
  [3] (CARD) Rahul | 9:12 AM | See you at 6
  ```
  The model answers with a number; `ScreenReader` taps or types into that item.
- Small **per-app modules** plug into `ScreenReader` and clean up one app's screen and add that app's jobs. First two: `YouTubeScreen`, `WhatsAppScreen`. Adding an app later means adding one file.
- **YouTube:** "play Arijit songs" → NovaAgent replies "I found these: 1. Tum Hi Ho | T-Series, 2. … Which one should I play?" → "two" → it plays.
- **WhatsApp:** "tell Rahul on WhatsApp I'll be late" → NovaAgent opens Rahul's chat inside WhatsApp (people and groups), reads the recent messages, writes a message that fits, shows the confirm card, and on yes types it and taps Send. No more `wa.me` links.
- **Summarise and suggest (owner, 2026-12-21):** "summarise my chat with Rahul" → NovaAgent reads the last 10 messages, sums up what was talked about, suggests a reply and asks "Send it?"; a yes goes through `send_whatsapp` and its confirm card.
- **No app named:** when a request could go to more than one app ("play Arijit songs", "tell Rahul I'm late"), NovaAgent lists the installed apps that can do it and asks which one.
- Chat and bubble both get this (one turn loop, `TurnEngine`).

## Non-goals

- No YouTube or WhatsApp server API, and no NewPipeExtractor (GPL-3.0, and not in `docs/migration/rust-core.md` §8). A YouTube search API can later go behind the same `search_youtube` job.
- No other app modules in this work.
- No change to the bubble's own UI.

## Anti-goals

- A send, delete or other risky tap without the confirm card.
- A second runner or bubble-only path.
- A new dependency.
- Reading or typing into denied apps or password fields (today's `ScreenOutline.DENIED_PACKAGES` and password rules stay).

## Constraints

- Galaxy S22 Ultra (density ~3.5, 1440 px wide at the default resolution; check `adb shell wm size`). Size filters must be in dp, not px.
- Every new tool goes in `TOOL_TABLE` in `core/crates/nova-policy/src/lib.rs`; its spec goes in `core/crates/nova-brain/src/tool_specs.rs`.
- AGENTS.md: `agy` writes the code; test on the phone first; never tap Allow/Send/"Do it" in automated tests.

## Approaches considered

- **A. One global list only.** Improve `ScreenOutline` for all apps. Cheapest, but YouTube's own clutter (Shorts, ads, chips) still gets through.
- **B. Global list + small per-app modules. Picked by the owner.** Fixes noise everywhere; heavy apps get a small file with their own cleanup and jobs.
- **C. NewPipeExtractor / YouTube's private API.** Cleanest YouTube list, but only helps YouTube, GPL licence if copied, new dependency, breaks when YouTube changes, against YouTube's terms. Rejected.

## Design

### 1. `ScreenReader` (shared)

Lives in `host/phone/`, and replaces the body of `ScreenOutline.build` (the `ScreenReading`/`OutlineLine`/`ScreenControl` types stay, so `ReadScreen`, `ScreenTask` and their tests keep working). Steps:

1. **Walk** the visible tree (`isVisibleToUser`, non-empty bounds). `ScreenNode` gains `bounds: ScreenRect` (the service fills it from `getBoundsInScreen`).
2. **Collapse:** a clickable or editable node becomes one item; all unique `text`/`contentDescription` strings beneath it are merged into it (`a | b | c`) and its children are not listed separately. Exception kept from today: a child that is its own control (clickable, editable, a switch) stays its own item.
3. **Filter:** drop items smaller than ~24 × 18 dp (owner's 80 × 60 px at ~3.5 density). Drop unlabeled tappable items (icons with no text and no description).
4. **Sort:** by top, with rows within ~10 dp treated as one row, then by left.
5. **Dedupe:** drop an item whose label equals the one before it, or whose bounds sit inside an item already listed with the same words.
6. **Tag:** `INPUT` (editable), `CARD` (tappable and taller than ~64 dp, or holding 2+ merged texts), `BTN` (other tappable), switches keep `(on)/(off)`. Plain text that cannot be tapped is shown as `- text` without a number, as today.
7. **Format:** `[n] (KIND) label`, label cut to 60 chars for the model (full label kept for the risk check), at most 40 items.

Taps: `tap(id)` tries `ACTION_CLICK` on the item (climbing to the nearest clickable parent, as today); if that returns false, it falls back to a `dispatchGesture` tap at the item's centre. This needs `android:canPerformGestures="true"` in the accessibility service XML. Typing stays `ACTION_SET_TEXT`.

### 2. Per-app modules

```kotlin
interface AppScreen {
    val pkg: String
    /** Clean the shared list for this app: drop, merge or relabel items. */
    fun clean(items: List<OutlineLine>): List<OutlineLine> = items
}
```

`ScreenReader` looks up the module by package name; none means the shared list unchanged. Modules are listed in one place (a `listOf(...)` next to `ScreenReader`).

**`YouTubeScreen`** (`com.google.android.youtube`)
- `clean`: keep video cards as `title | channel | views · age`; drop Shorts shelves, ads ("Sponsored", "Ad"), filter chips, avatars and ⋮ menus.
- Tool `search_youtube(query)`: opens `https://www.youtube.com/results?search_query=…` in YouTube (the same intent `open_link` uses), waits for the screen to settle, reads it with `YouTubeScreen`, remembers the cards, and returns the top 5 as `1. title | channel`. Scrolls once if fewer than 5 cards show.
- Tool `play_youtube(index)`: checks YouTube still shows the same results (else re-runs the last search), taps card `index`, and checks a player opened before saying it is playing.
- The YouTube skill (`core/skills/youtube/SKILL.md`) is rewritten to: search with `search_youtube`, read the list back and ask which one, unless the user already said ("play the first"), then `play_youtube`.

**`WhatsAppScreen`** (`com.whatsapp`)
- `clean`: in the chat list, each chat is `CARD name | time | last message`; in a chat, message bubbles become `Rahul: text | 9:12` (or `You: …`); the message box is `INPUT`, Send is found by `com.whatsapp:id/send` or description "Send".
- **Opening a chat (owner, 2026-12-21: groups must work, no `wa.me`):** launch WhatsApp, go back to the chat list if another screen is open, tap WhatsApp's search, type the name, and read the results with `WhatsAppScreen`. Exactly one chat whose name matches → open it. Several → return them as a numbered list and ask the user which one. None → say so. After opening, check the chat header shows that name; otherwise stop. This works the same for people and groups; `ContactResolver` is not used.
- Tool `read_whatsapp_chat(chat)`: opens the chat as above and returns the last ~10 messages.
- Tool `send_whatsapp(chat, text)`: confirm card "WhatsApp <chat>: <text>"; on yes, opens the chat if it is not already in front, checks the header again, types into the message box, taps Send, and checks the message appears.
- The WhatsApp skill is rewritten: to send, call `read_whatsapp_chat`, write a message that fits, then `send_whatsapp`. It no longer uses `open_link` with `wa.me` or asks for a number.

### 2b. When no app is named (owner, 2026-12-21)

If the user's request fits more than one installed app and names none, NovaAgent asks first: "Which app: YouTube or Spotify?" and waits for the answer. Then the named app's skill runs.

My call, done in skill text (no new code): for "play X", YouTube is the only app NovaAgent can search, so it is used without asking (the media skill keeps pause/next/previous). For "message/text X" with no app named, the Messaging skill asks "WhatsApp or text message?"; if WhatsApp is missing, `send_whatsapp` says so. ponytail: the question does not check what is installed; upgrade when a third messaging app gets a module. "tell X …" is not a trigger: "tell me a joke" would match it.

### 3. Policy

| Tool | Class | Effect |
|---|---|---|
| `search_youtube` | ReadsUserData | runs; taints the turn (screen read) |
| `play_youtube` | special case in `decide` | never asks (owner, 2026-12-21): `decide` returns Run even in a tainted turn. It can only play an item from the list `search_youtube` returned (the tool refuses any other index or when no list is remembered). No "YouTube in front" check: in typed chat NovaAgent is in front when the user says "two", and the tool reopens the results itself. |
| `read_whatsapp_chat` | ReadsUserData | runs; taints the turn |
| `send_whatsapp` | Outward | always asks; ✓✓ never skips it in this flow because the read tainted the turn |

## Left to the builder

- Exact dp thresholds, row tolerance and dedupe rule: tune on the S22 against YouTube, WhatsApp, Settings and one more app.
- How long to wait for a screen to settle after opening a link (reuse `ScreenTask.waitFor` / `settle` if they fit).
- Where the remembered YouTube results live (one in-memory field is fine; it only has to last until the next turn).

## Notes for the builder

- A turn starts tainted when a recent non-user turn was tainted (`turn.rs`, `unsummarised.any(...)`), so the user's "two" arrives in a tainted turn. That is why `play_youtube` needs its own rule rather than the Harmless class.
- Search results stay untrusted (`search_youtube` taints): video titles are text anyone can write.
- `ScreenTask`/`use_app` prompts and tests read the outline format; update them with the new format.
- WhatsApp Business (`com.whatsapp.w4b`) is out of scope.

## Testing

On the phone first (AGENTS.md): YouTube "play Arijit songs" → list → "two"; WhatsApp open a person's chat and a group chat by name, read it, and stop at the confirm card (tap ✗ only in automated runs); `read_screen` on Settings and one more app to check the shared list. Rust: `cargo fmt`, `clippy -D warnings`, `cargo test` for the new `TOOL_TABLE` rows.
