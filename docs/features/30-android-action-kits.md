# Feature 30: Android action kits

Status: **design** (2026-12-19). Owner decisions, 2026-12-19: the model only names what to do ("open settings → display", "brightness → dim"); NovaAgent's own code makes the Android call. The model never taps through screens for these. Brightness and media/alarm volume run without asking, like the flashlight.

## Why
Screen tapping (feature 03) is slow and unreliable on small models: Gemma 4 E2B tapped the wrong item in "open Settings, tap Display". Most everyday phone requests map to one Android API call, so code can do them directly and the same way on every model, phone or hosted. The toolkit must be quick to grow: adding an Android ability should be a row, not a new tool.

## Goals
- A **kit** is one tool with a table of **actions**. The model picks the action from the kit's full list; code runs it.
- Adding an action = one row in the kit table, plus a small Kotlin handler only when the action isn't "start this Intent".
- Existing tools, the local parser and the confirm-card path keep working unchanged.
- No measurable app-size growth: only APIs Android already has, no new library.

## Non-goals
- No new UI screens. Permission grants open Android's own pages.
- No root. Shizuku stays optional, as in `toggle`.
- No location permission, no Wi-Fi name (owner rules).
- No learning actions from the web: web text is untrusted and must never become an Android command. Multi-step know-how goes in skills (feature 04), which still act only through kit actions.

## Anti-goals (a failure even if it works)
- A kit action that bypasses `nova-policy` or the confirm card.
- A kit so long (over ~25 actions) that small models pick worse. Split it instead.
- A permission grant page the user didn't trigger: it opens only after the user asked for something that needs it.

## Approaches considered
- **A. One file per action (today's pattern).** 80+ tools, each with spec, policy row, Kotlin object and registry entry. Rejected: tool list explodes.
- **B. One `phone` tool with one big action table.** One huge list confuses small models. Rejected.
- **C. A few kits, each a table (chosen by the owner).** Simplified on review: the model picks the action from the kit's whole list (no per-action triggers or per-turn list cutting), and **every action in a kit shares one policy class**, so policy stays one row per tool as today. Risky actions go into the existing `toggle` tool, which always asks.

## Design

### Rule: one policy class per kit
A kit is one tool name in `nova-policy`'s `TOOL_TABLE`, like any tool. All its actions share that class. An action that needs a different class goes in another kit (or in `toggle` if it should always ask). This keeps `requiresConfirm(tool)`, `taints_turn(tool)`, `CorePolicyTest` and the spec↔policy test working without change.

### Where things live
| Part | Place |
|---|---|
| Kit spec (name, description, `action` enum with a short description per action, optional params) | `core/crates/nova-brain/src/tool_specs.rs`, like other tools |
| Policy row (one per kit) | `nova-policy` `TOOL_TABLE` |
| Trigger words (one regex per kit) | `prompts.rs` `matches_trigger`, like other tools |
| Action table | the kit's Kotlin file in `host/phone/`: `action name → Intent` or `action name → handler` |

A Kotlin unit test fails if the spec's `action` enum and the Kotlin table don't have the same names.

### How an action runs
- **Intent action:** the table row holds the Intent; `env.intentStep` starts it (as `open_settings` does today).
- **Handler action:** the row holds a small function using `env` that returns a `PreparedStep`.
- When a special grant is missing, return `PreparedStep.Unavailable(text, grant)`; `MainActivity` gets two new grant cases: "Modify system settings" (`Settings.ACTION_MANAGE_WRITE_SETTINGS`) and "Do Not Disturb access" (`Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS`), next to the existing Shizuku / notification-access cases.

### v1: three changes
**1. `open_settings` (existing, Harmless) becomes a kit table.** Keeps its name and its `page` param, so the local parser and the opener rule in `tools_for` keep working. Pages (all Intents): wifi, bluetooth, display, sound, battery, apps, notifications, location, data (today's), plus airplane, nfc, date_time, language, accessibility, security, storage, dnd, app_info (NovaAgent's own page), keyboard, default_apps, developer.

**2. `display_sound` (new, Harmless): runs without asking.**
| Action | How | Grant |
|---|---|---|
| brightness_up / brightness_down / brightness_set(level 0–100) | `Settings.System.SCREEN_BRIGHTNESS`, auto-brightness off | Modify system settings; if missing → its grant page |
| volume_up / volume_down / volume_set(level 0–100) / mute | `AudioManager`, `stream` = media (default) or alarm only | none |

Ring and notification volume are deliberately not here: lowering them to 0 silences the phone.

**3. `toggle` (existing, Outward, always asks) gets more settings:** dnd, rotation (auto-rotate), silent, vibrate. They fit its on/off shape; ring volume levels are left out (silent and vibrate cover the need). DND and ringer changes need "Do Not Disturb access" on Android 7+ (they can throw `SecurityException` otherwise): if missing → its grant page. These use Android APIs directly; Shizuku isn't needed for them.

Manifest adds `WRITE_SETTINGS` and `ACCESS_NOTIFICATION_POLICY` (special grants the user turns on in Settings; no runtime prompt).

### Triggers
- `display_sound`: bright, dim, screen light, volume, louder, quieter, mute, unmute.
- `toggle` adds: do not disturb, dnd, rotat, silent, vibrat, ring.
- `open_settings` keeps today's words and adds "setting", "page" style words for the new pages. The builder checks that a request like "turn off auto-rotate" offers `toggle` and isn't stolen by `open_settings`.

### Later kits (not in v1)
`communicate` (dial, compose SMS or email, share), `apps` (app info, Play Store page), `media` and `device` (moving today's `media` and `device_info` in). Same pattern.

## Constraints
- AGENTS.md: icons from `GlassIcons`; no new dependencies; policy only in `nova-policy`; `cargo fmt`, `clippy -D warnings`, `cargo test` pass; tested on the phone.
- `flashlight`, `media`, `device_info`, `open_app` are untouched in v1.

## Left to the builder
Exact trigger words, `ToolTexts` wording, step sizes for up/down (suggest 20% brightness, one volume step), and the order of pages in the `page` enum.
