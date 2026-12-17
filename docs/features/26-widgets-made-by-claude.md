# Feature 26: Widgets made by Claude on request

Status: **replaced (2026-12-17), do not build from this.** The owner chose a separate Android app that makes standard home-screen widgets for any launcher, not a Draco feature. Standard widgets can't run web pages, so approach A below doesn't apply there. Kept for its research; nothing was built.

## Summary
"Make me a widget that counts my glasses of water" or "show the next three things in my calendar". Claude writes the widget, Draco shows a working preview in the chat, and one tap puts it on the home page. Later: "make it blue", "add a reset button", or remove it.

**Can Claude make any widget?** Nearly. It can draw and program anything that fits in a small web page. The limit is what Draco lets that page read and do:

| Request | Possible? |
|---|---|
| Counter, habit tracker, checklist, countdown, calculator, unit converter, small game, quote, world clock | Yes, needs no phone data |
| Next calendar events, my notes, battery and storage | Yes, from data Draco already reads |
| Weather for a named city, exchange rates, any public JSON feed that needs no key | Yes, through Draco's own web fetch |
| Weather "where I am" | No: Draco has no location permission, by choice. Name the city |
| WhatsApp messages, Spotify controls, bank balance | Not in version 1: the data belongs to another app |
| Updates while the screen is off, or on the lock screen | No: widgets run only while the home page is visible |
| Use on another launcher | No: they live in Draco's home page, not Android's widget system |

## Why for Draco
- The home page is empty between the clock and the dock (`HomeScreen.kt`, the weighted `Spacer` shown when there is no chat). Draco has no widget support of any kind today.
- Google now ships the same idea as Create My Widget, but only on some recent phones, and reports disagree on which ones ([8BitToast](https://8bittoast.com/android-create-my-widget/), [Basic Tutorials](https://basic-tutorials.com/news/create-my-widget-googles-ai-app-for-custom-android-widgets-is-available-on-the-play-store/)).

## Conflicts with earlier decisions
1. **Phone-only, no cloud (2026-12-15).** Claude runs in the cloud, so this feature is an exception to that rule. The old Claude backend was removed in `3e9dc0e`, and `SecretStore.RETIRED` still deletes any stored key named `CLAUDE` at every start.
2. **Feature 15, mini apps, was dropped (2026-12-16)** as unrelated to operating apps. This is a narrower version: one small card, with no tables, schedules or feeds.

## What the user sees
```
 14:32                         You: make me a widget that counts my water
 Thursday, Dec 17              +----------------------------------------+
                               | Ask Claude to make this widget?        |
 +-------------+-------------+ | Sends only: "counts my water"          |
 | Water       | Next up     | |                    [Cancel]  [Ask]     |
 |   5 / 8     | 15:00 Dentist +----------------------------------------+
 |  [-]  [+]   | 18:30 Gym   |                  then
 +-------------+-------------+ +----------------------------------------+
                               |  Water   5 / 8   [-] [+]    (working)  |
  [app] [app] [app] [app]      |  Reads: nothing   Web: nothing         |
 [ Ask Draco...          mic ] |      [Discard]  [Change]  [Add]        |
                               +----------------------------------------+
```
- **Place:** Add puts it in the first free space of a two-column grid. Sizes are small (1 x 1), wide (2 x 1) and large (2 x 2). If the page is full, Draco says so; version 1 doesn't scroll.
- **Manage:** long-press a widget for Change, Move, Undo last change and Remove. Remove asks first, because the widget's saved data goes too.
- **Gestures:** taps go to the widget. Vertical swipes still open the app list or notifications, even when they start on a widget.
- **Chat:** widgets are hidden while a chat is open, as the dock is now.

## Approaches

| | How it works | For | Against |
|---|---|---|---|
| **A. Small web page in a locked WebView (recommended)** | Claude writes HTML, CSS and JavaScript; Draco runs it with the network off | The only option close to "any widget"; Claude writes this well; nothing to compile | WebView uses memory that the phone brain also needs; generated code must be contained |
| B. Fixed building blocks | The model fills a JSON description (text, number, list, button); Draco draws it in Compose | Lightest and safest, matches the glass look, the on-device model might manage it | Not "any": every missing block is a request that fails, and the block language keeps growing |
| C. Real Android code | Claude writes Kotlin, built into an app | Full Android access | Needs a build machine and an install each time; generated code would run with full app rights. Rejected |
| D. Remote Compose | Android's newer widget drawing format | Standard widgets | Reported as [limited before Android 17](https://developer.android.com/blog/posts/remote-compose-gaming-widgets) and still an alpha library; Draco supports Android 12 and up. Rejected for now |

Choose A if step 1 below shows the memory is affordable; otherwise fall back to B and accept the narrower range.

## Design (approach A)

### Making the widget
- **Tool:** `create_widget(request)` in `agent/tools/CreateWidget.kt`, added to `ALL_TOOLS`, offered on the word "widget", `Risk.CONFIRM`. The phone brain only recognises the request; Claude does the writing.
- **What is sent:** the user's request, the fixed instructions and, for a change, the widget's current code. Never the chat, memory, calendar, notes or the widget's saved data. The card shows the request text before it goes.
- **The call:** one streamed Messages API request to `claude-opus-5-5`, with structured output: `name`, `size`, `reads`, `hosts`, `html`. Use Anthropic's Java SDK, which works from Kotlin; check its effect on app size in step 2.
- **Cost:** $4 per million input tokens and $20 per million output. A widget of about 6,000 output tokens, thinking included, is about **$0.12**. That token count is a guess; step 2 measures it. A finished widget costs nothing to use.
- **Key:** the owner's own API key, entered in Settings and kept in `KeystoreSecretStore` under a new name, **not `CLAUDE`**, which is deleted at start. Without a key, the card links to Settings.
- **Check before preview:** Draco validates the fields, caps the code at 64 KB, loads it out of sight and listens for script errors. On an error it sends the error back to Claude once, then gives up with a clear message.

### Running the widget
- **Storage:** a new Room database, like notes and tasks: name, code, previous code (for Undo), size, position, allowed `reads` and `hosts`, and the widget's saved data (capped at 64 KB).
- **What a widget can call:**

| Call | Does | Limit |
|---|---|---|
| `draco.load()` / `draco.save(data)` | Its own saved data | Only its own |
| `draco.read("calendar" / "notes" / "device")` | Data from `CalendarReader`, `NotesRepository`, `DeviceProbe` | Only what its card listed |
| `draco.fetch(url)` | Draco fetches JSON or text | `https`, only the listed hosts, at most every 15 minutes |
| `draco.openApp(name)` | Opens an app | Only just after a touch on that widget |

- **New fetch code is needed:** `PageFetcher` refuses JSON and strips tags. Share its internal-address block, which also covers redirects.
- **Look:** Draco passes its theme colours and font size in as CSS variables, with a transparent background over a `GlassCard`.
- **Memory:** pause widgets when home is hidden, and mark the WebView as the first thing Android may stop. Handle `onRenderProcessGone` by rebuilding it: [Android closes the whole app if this isn't handled](https://developer.android.com/develop/ui/views/layout/webapps/managing-webview), and here that means the launcher.

## Safety
Treat the generated code as untrusted, even though Claude wrote it.

- **No direct network.** Block network loads, set a strict content policy, refuse all navigation, frames and pop-ups, and turn off file access. Test WebRTC separately, as a content policy may not cover it.
- **Personal data or the web, never both.** A widget that reads the calendar or notes gets no `hosts`, so it has nowhere to send them. Draco enforces this in code and doesn't rely on the prompt.
- **The preview card is the permission.** It lists what the widget reads and which sites it contacts. A change that adds either one shows the card again.
- **Left out on purpose:** notifications (they carry login codes), contacts, files, calls, messages and toggles.
- **The bridge** is visible to every frame in a page, and Android [warns against using it with untrusted content](https://developer.android.com/privacy-and-security/risks/insecure-webview-native-bridges). Hence no frames, no outside pages and only the four calls above.

## Build order
Each step ends with something to check on the S22 Ultra.

1. **Memory trial (throwaway).** Put three hand-written widgets on the home page and load the phone brain. Measure memory, battery drain, and whether the brain still loads. **This decides between A and B.**
2. **Claude trial (throwaway).** Run 20 varied requests from a computer. Record how many work first time, the wait, the cost and the SDK's size.
3. **Home page grid** with hand-written widgets: storage, the locked WebView, gestures, remove and restart.
4. **Create, preview and add** for widgets that need no data.
5. **Phone data, then web data**, with the either/or rule.
6. **Change, undo and move.**

## Tests
- A widget trying `fetch`, an image URL, a form, a redirect, a frame or WebRTC reaches nothing outside the phone.
- A widget with both `reads` and `hosts` is refused, as is any call its card didn't list.
- The request sent to Claude contains no facts, notes, calendar or chat text.
- Killing the WebView process leaves the launcher running.
- Saved data survives a restart and a change; Undo restores the previous code.
- "Set a timer for 5 minutes" still goes to the local parser, and "make a timer widget" doesn't.
- On the phone: real, varied requests in fresh chats.

## Decisions for the owner
1. **May widget creation use the Claude API, as an exception to phone-only?** Recommended: yes, for this one tool, off until a key is added. If no, use approach B with the on-device model, and expect simple widgets only.
2. **Does this go ahead of screen control (03)?** Recommended: no. Step 1 is small enough to run alongside it; the rest waits.

## Not included
- **Existing widgets from installed apps** (Google Calendar, Spotify). Android lets a launcher host these, and it would cover much of what version 1 can't. It shares only the grid from step 3, so it should be its own feature.
- Sharing widgets, several home pages, background updates, and more than one step of undo.

## Not verified
- WebView memory on the S22 Ultra beside Gemma 4 E2B, the biggest risk.
- How often Claude gets a widget right first time, and how long it takes.
- The Remote Compose limits come from search results; the Android blog page didn't load when checked.
