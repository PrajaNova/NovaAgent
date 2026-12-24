# Widget maker

## Intent
The owner wants NovaAgent to make Home screen widgets from a chat request, the way the Claude app does (owner's video, 2026-12-24): the agent writes the widget's code, a checker runs it and the agent fixes what fails, chat shows a live preview with size tabs, and one tap adds it to the Home screen. It is a separate feature, "Widget maker". It is not tied to one model: it works with whichever brain the chat uses and works best with the hosted model; the user chooses while building. The know-how for writing widgets is a skill.

## Goals
- "Make a widget that shows my next 3 events and a torch button" in chat produces a working widget.
- The agent writes two files, `widget.json` and `widget.js`; NovaAgent checks them and sends errors back for the agent to fix, up to 5 rounds.
- A chat card shows the live preview in Small / Wide / Tall / Large, what the widget reads (tools, websites) and what its buttons do, with **Add to home screen**.
- Placed widgets run on the phone with no model: refresh, taps and ticks need no brain.
- Change a widget in chat ("make it blue"); every placed copy updates. Settings > Widgets lists widgets and deletes them.
- Works with the phone model and the hosted model; the user picks the brain for the build.

## Non-goals
- Widgets on the lock screen, Quick Settings tiles, the Mac app (the runtime is in the Rust core, so the Mac can follow later).
- A widget calling a model (`claude.ask`-style). Widgets show data; they do not think.
- Sharing or downloading widgets from others.
- Converting the fixed Today widget (branch `worktree-bridge-cse_011zHx1DQR3hxbXFM6Tcuq19`, commits ef817ae..a9b3acf); see "Open with the owner".

## Anti-goals
- A widget that can send, delete, message or switch settings without the normal confirm card.
- A widget that reads private data and then sends it to a website.
- A second policy engine: every decision about what widget code may run lives in `nova-policy`.
- A widget that drains the battery: no refresh more often than every 15 minutes, hard time and memory limits per run.

## Constraints
- Owner decisions in AGENTS.md hold. New: **QuickJS is allowed** (owner, 2026-12-24) through the `rquickjs` crate in the Rust core; add it to `docs/migration/rust-core.md` section 8 and AGENTS.md.
- minSdk 31. Home screen views are platform `RemoteViews`; no Glance.
- Hosted model: off by default, typed chat only (feature 28). So building with the hosted model is typed; building with the phone model also works by voice.
- Replies in English. Always "NovaAgent".
- Rust: `cargo fmt`, `cargo clippy -D warnings`, `cargo test` pass. Phone test first.

## Approaches
**Who writes the widget**
- A. Hosted model only: best results, but nothing without a key.
- B. Phone model fills fixed templates only: offline, but no new designs.
- **C. Any brain writes `widget.js` with one skill; the hosted model does it best (chosen by the owner).** The checker loop catches what a weaker model gets wrong.

**Where widget code runs**
- **QuickJS in the Rust core (`rquickjs`), chosen:** shared with the Mac later, next to `nova-policy`.
- Android JavaScriptSandbox (Jetpack): Android only, runs in a separate process; rejected.

**How a widget is drawn on the Home screen**
- **Block tree mapped to real `RemoteViews`, chosen:** sharp text, real taps and ticks. Drawn blocks (dots, charts) are painted into small bitmaps inside it.
- Whole widget painted as one picture (Claude's way): any look, but taps only by position and more memory; rejected for now.

## Design

### 1. The skill (`packages/skills/widget_maker/SKILL.md`)
- Found by `search_tools` like any skill ("widget", "home screen"), read with `skill_read`; it declares the tools `create_widget` and `update_widget`.
- It is longer than other skills: `nova-brain`'s 1,200-character limit gets one exception, `widget_maker`, capped at 8,000 characters. A file `REFERENCE.md` beside it lists every block and modifier, returned by `skill_read` with the skill.
- It holds: the two files' shape, the block list, the rules (below), 3 short complete examples (a countdown, a checklist from notes, today's events), and how to fix a checker error. Examples matter most for the phone model, which copies and edits better than it writes from nothing.

### 2. The widget files
`widget.json`:
```json
{"name": "Next events", "prompt": "the request in the user's words",
 "reads": ["read_calendar"], "hosts": [], "buttons": ["flashlight"],
 "refreshMinutes": 30}
```
`widget.js` (ES2020, no imports, no DOM), under 300 lines:
```js
widget = {
  initialState: { done: [] },
  refreshMinutes: 30,                       // >= 15
  async load(ctx) { ctx.state.events = await nova.read("read_calendar", { range: "today" }); },
  render(ctx) { return Column(M.padding(16), Text(ctx.state.events?.[0]?.title ?? "Nothing today", { size: 18 })); },
  actions: { tick(ctx, args) { /* change ctx.state */ } },
};
```
- `ctx`: `size` ("small" | "wide" | "tall" | "large"), `width`/`height` (dp), `now`, `state` (saved between runs, 64 KB max), `loadError`.
- `nova.read(tool, args)` returns the tool's text or parsed JSON; only tools listed in `reads`.
- `nova.fetch(url)`: GET only, https only, host must be in `hosts`, 512 KB, 10 s.
- Taps: `action("tick", args)` runs an action in the widget; `tool("flashlight", args)` runs a tool listed in `buttons`; `open("app" | url)` opens NovaAgent or a link on a listed host.

### 3. Blocks (first version)
`Column`, `Row`, `Box`, `Spacer`, `Text`, `Icon` (names from a fixed set mapped to app drawables), `Logo`, `Progress` (bar), `List` (one lazy list of rows, up to 50), `Check`, `Button`, `Clock` (TextClock), `Timer` (Chronometer), and drawn blocks `Dots` and `Chart` (bar/line), painted to bitmaps. Modifiers: `padding`, `size`, `fillMaxWidth`, `fillMaxHeight`, `weight`, `background(color)`, `corner(radius)`. Colors are hex; `K` gives NovaColors by name (`K.surface`, `K.accent`, ...) as defaults. Limits: 200 nodes, depth 12.

### 4. Policy (`nova-policy`, new functions, nowhere else)
- `create_widget` and `update_widget` are **Harmless**: they only make a draft and run the checker. Nothing runs unattended until the user taps **Add to home screen** (tap only; a spoken yes does not count). For `update_widget` on a placed widget, the card shows what changed in `reads`, `hosts` and `buttons`, and the update applies only on a tap of **Update widget**.
- `widget_may_read(tool)`: only tools of class ReadOnly or ReadsUserData, and only those listed in `reads`. Web, Outward and MCP tools are refused.
- `widget_may_fetch(host, run_has_read_user_data)`: host must be listed; **refused in a run that has already called a ReadsUserData tool** (the same idea as a tainted turn: private data never goes out).
- `widget_button(tool)`: Harmless tools listed in `buttons` run on tap; anything else opens NovaAgent on a normal confirm card.
- The card lists `reads`, `hosts` and `buttons` in plain words, so the tap is an informed yes.

### 5. Runtime (`packages/nova-widgets`, new crate)
- One QuickJS context per run: `load` 10 s, `render` 2 s, `action` 5 s, 16 MB memory; past a limit the run stops and the last good view stays.
- Host functions call back into the app (tools are on the Kotlin side) through UniFFI, each checked by the policy functions above.
- Output: the block tree as JSON, validated (known blocks, required props, limits).
- **Checker** (`check(widget_json, widget_js) -> Report`): runs `load` with sample data (each listed tool returns a fixed sample, fetch returns `{}`) and `render` for the 4 sizes; reports errors with line numbers, plus layout warnings (text that will be cut, empty sizes). `create_widget` returns this report to the model; the loop stops at 5 failed rounds with a reply that says so (and, on the phone model, offers to build it with the hosted model).

### 6. Drawing (Android)
- `WidgetRenderer.kt`: block-tree JSON to `RemoteViews` (nested layouts from a small set of XML templates; drawn blocks become an `ImageView` bitmap).
- **The chat preview uses the same `RemoteViews`**, applied into an `AndroidView` (`RemoteViews.apply`), so the preview is exactly what the Home screen shows.
- One provider `MadeWidget` (`AppWidgetProvider`) for all made widgets, with sizes 2x2 to 4x4. Placing one: `AppWidgetManager.requestPinAppWidget` with the widget id in the callback; the system's own prompt does the rest.
- Refresh: a WorkManager periodic job per widget (>= 15 min, from `refreshMinutes`), plus when the widget's code changes. Taps go through one activity template (as in the Today widget: `WidgetActionActivity`), which runs `action`, a Harmless tool, or opens the app.

### 7. Storage (`nova-store`)
Extend `WidgetsStore` (already on the branch): table `made_widgets` (`id`, `name`, `prompt`, `json`, `js`, `version`, `updatedAt`, `state`); `widgets.template` for a placed made widget is `{"kind":"made","id":<id>}`.

### 8. Choosing the brain
- The chat's existing brain switch decides. When the hosted model is set up and the chat is on the phone model, the first widget request in a chat shows a one-line chip under the reply: "Widgets come out best with the hosted model. Switch?" (tap switches this chat; ignoring keeps the phone model).
- After 5 failed rounds on the phone model the reply offers the same switch and retries once switched.

### 9. Settings > Widgets
List of made widgets (name, preview thumbnail, placed or not), delete (Outward: asks first; placed copies show "Widget removed" and a tap opens NovaAgent). No Stitch design exists for this screen or the card: designed in Stitch first, or built from `NovaDesign` if the owner prefers.

## Left to the builder
- Exact host-function signatures between Rust and Kotlin, XML template set, bitmap sizes for drawn blocks.
- Sample data shapes for each readable tool in the checker.
- The skill's wording and examples (reviewed by Claude, tested on both brains).

## Open with the owner
- The fixed Today widget on the branch: keep it as a ready-made widget, rewrite it later as a made widget, or drop it.
- Stitch designs for the preview card and Settings > Widgets, or build from `NovaDesign`.
