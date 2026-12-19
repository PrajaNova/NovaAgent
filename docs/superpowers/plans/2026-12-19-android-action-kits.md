# Android Action Kits (feature 30 v1) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. In this repo `agy` writes the code (AGENTS.md); Claude reviews, builds and tests on the phone.

**Goal:** The model names an Android action; NovaAgent's code does it: more Settings pages, a new `display_sound` kit (brightness, media/alarm volume), and `toggle` gains DND, rotation, silent and vibrate.

**Architecture:** A kit is one tool whose `action`/`page` enum is listed in its Rust spec and whose Kotlin file maps each enum value to an Intent or a small handler. Every action in a kit shares the kit's one `nova-policy` class, so policy and confirm paths don't change.

**Tech Stack:** Rust (`nova-brain`, `nova-policy`), Kotlin/Android (`host/phone/`), UniFFI. No new dependencies.

**Spec:** `docs/features/30-android-action-kits.md`

## Global Constraints
- No new dependencies; policy only in `nova-policy`; icons from `GlassIcons`.
- `cd core && cargo fmt --all && cargo clippy --all-targets -- -D warnings && cargo test` pass; `cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` pass.
- `display_sound` is `ToolClass::Harmless` (runs without asking); `toggle` stays `ToolClass::Outward` (always asks); `open_settings` stays `Harmless`.
- `display_sound` volume streams: `media` (default) and `alarm` only. Never ring or notification.
- Grant pages open only after the user asked for an action that needs them.
- `flashlight`, `media`, `device_info`, `open_app` untouched. `open_settings` keeps its name and its `page` param.
- Never tap Allow, Always or "Do it" in phone tests.

## Review Focus
1. "Turn off auto-rotate" / "turn on do not disturb" must offer `toggle` (asks) and must not be answered by `open_settings` or `display_sound` alone. Test in Task 1.
2. Brightness while auto-brightness is on: setting a level must turn auto-brightness off first, or the change is undone. Test in Task 3.
3. `brightness_set`/`volume_set` with level outside 0–100 or missing: clamp to 0–100; missing level on a `_set` action → `Unavailable` with a short message, not a crash. Test in Task 3.
4. Missing grant (Modify system settings / DND access): returns `Unavailable` carrying the grant, and `MainActivity` opens the right page. Tests in Tasks 3 and 4.
5. Existing toggle settings (wifi, bluetooth, dark_mode, mobile_data) keep the Shizuku path unchanged. Test in Task 4.

---

### Task 1: Rust specs, policy and triggers

**Files:**
- Modify: `core/crates/nova-brain/src/tool_specs.rs` (open_settings `page` enum ~L213; `TOGGLE_SETTINGS` L69; add `display_sound` spec after `flashlight`)
- Modify: `core/crates/nova-policy/src/lib.rs` (`TOOL_TABLE`: add `("display_sound", ToolClass::Harmless)`)
- Modify: `core/crates/nova-brain/src/prompts.rs` (`Triggers`: add `display_sound`; extend `toggle` words; `matches_trigger`; `ALL_TOOL_NAMES`)
- Modify: `core/crates/nova-brain/src/local_parser.rs` only if its test spec list must mirror the new `page` values

**Interfaces:**
- Produces: tool `display_sound` with params `action` (enum: `brightness_up, brightness_down, brightness_set, volume_up, volume_down, volume_set, mute`), `level` (int, optional, 0–100), `stream` (enum `media, alarm`, optional, default media). `open_settings.page` enum = today's 9 + `airplane, nfc, date_time, language, accessibility, security, storage, dnd, app_info, keyboard, default_apps, developer`. `TOGGLE_SETTINGS` = `wifi, bluetooth, dark_mode, mobile_data, dnd, rotation, silent, vibrate`.

- [ ] **Step 1: Write failing tests** in `prompts.rs` tests: `tools_for` with "dim the screen" includes `display_sound`; "make it louder" includes `display_sound`; "turn off auto-rotate" includes `toggle`; "turn on do not disturb" includes `toggle`; "open display settings" includes `open_settings`. In `nova-policy` tests: `classify_tool("display_sound") == Harmless`.
- [ ] **Step 2: Run** `cd core && cargo test -p nova-brain -p nova-policy` → new tests FAIL.
- [ ] **Step 3: Implement** the specs, policy row and triggers above. `display_sound` triggers: `bright, dim, screen light, volume, louder, quieter, softer, mute, unmute`. `toggle` adds: `do not disturb, dnd, rotat, silent, vibrat`.
- [ ] **Step 4: Run** `cargo fmt --all && cargo clippy --all-targets -- -D warnings && cargo test` → all PASS (including `every_spec_is_in_policy_table_and_vice_versa`).

### Task 2: `open_settings` as a page table

**Files:**
- Modify: `android/app/src/main/java/com/prajanova/agent/host/phone/OpenSettings.kt`
- Test: `android/app/src/test/java/com/prajanova/agent/host/phone/OpenSettingsTest.kt` (create)

**Interfaces:**
- Consumes: `open_settings.page` enum from Task 1.
- Produces: `internal val SETTINGS_PAGES: Map<String, () -> Intent>` in `OpenSettings.kt`.

- [ ] **Step 1: Write failing test** `every page in the spec has an intent`: `assertEquals(spec enum values from CoreHolder.spec("open_settings"), SETTINGS_PAGES.keys)`. And `app_info targets NovaAgent's package` (intent data = `package:<ctx.packageName>`).
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*OpenSettingsTest*'` → FAIL.
- [ ] **Step 3: Implement** the table with `Settings.ACTION_*`: airplane `ACTION_AIRPLANE_MODE_SETTINGS`, nfc `ACTION_NFC_SETTINGS`, date_time `ACTION_DATE_SETTINGS`, language `ACTION_LOCALE_SETTINGS`, accessibility `ACTION_ACCESSIBILITY_SETTINGS`, security `ACTION_SECURITY_SETTINGS`, storage `ACTION_INTERNAL_STORAGE_SETTINGS`, dnd `ACTION_ZEN_MODE_PRIORITY_SETTINGS` (fallback `ACTION_SOUND_SETTINGS`), app_info `ACTION_APPLICATION_DETAILS_SETTINGS`, keyboard `ACTION_INPUT_METHOD_SETTINGS`, default_apps `ACTION_MANAGE_DEFAULT_APPS_SETTINGS`, developer `ACTION_APPLICATION_DEVELOPMENT_SETTINGS`. Unresolvable page → fall back to `ACTION_SETTINGS` (as notifications does today). Add `ToolTexts` labels.
- [ ] **Step 4: Run** the test → PASS.

### Task 3: `display_sound` kit

**Files:**
- Create: `android/app/src/main/java/com/prajanova/agent/host/phone/DisplaySound.kt`
- Modify: `SystemActions.kt` (brightness + volume functions), `AllTools.kt` (register), `ToolTexts`, `AndroidManifest.xml` (`android.permission.WRITE_SETTINGS`), `app/MainActivity.kt` (grant case at ~L258 and ~L319)
- Test: `android/app/src/test/java/com/prajanova/agent/host/phone/DisplaySoundTest.kt` (create)

**Interfaces:**
- Consumes: `display_sound` spec from Task 1.
- Produces: `const val WRITE_SETTINGS_GRANT = "nova.grant.WRITE_SETTINGS"` (opens `Settings.ACTION_MANAGE_WRITE_SETTINGS` with `package:` uri); `SystemActions.setBrightness(percent: Int): Boolean`, `SystemActions.brightness(): Int`, `SystemActions.canWriteSettings(): Boolean`, `SystemActions.setVolume(stream: Int, percent: Int): Boolean`, `SystemActions.volume(stream: Int): Int`.

- [ ] **Step 1: Write failing tests** (Robolectric, as `SystemActionsTest`/`ToggleTest` do): `brightness_set 30 sets 30% and turns auto-brightness off`; `brightness_down lowers by 20 and clamps at 0`; `brightness without write-settings grant is Unavailable with WRITE_SETTINGS_GRANT`; `volume_set 150 clamps to 100`; `volume_up on alarm stream changes alarm not ring`; `brightness_set without level is Unavailable`; `display_sound runs without confirm` (`needsConfirm == false`); `every action in the spec has a handler`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*DisplaySoundTest*'` → FAIL.
- [ ] **Step 3: Implement** `object DisplaySound : AgentTool` with a `Map<String, suspend (ToolCall, ToolEnv) -> PreparedStep>` table; brightness via `Settings.System.SCREEN_BRIGHTNESS` (0–255 ↔ percent) after setting `SCREEN_BRIGHTNESS_MODE` manual; volume via `AudioManager.setStreamVolume(stream, index, 0)` on `STREAM_MUSIC`/`STREAM_ALARM`; `mute` = media volume 0. Steps: brightness ±20%, volume ±1 index. `MainActivity`: `WRITE_SETTINGS_GRANT` opens the grant page.
- [ ] **Step 4: Run** the tests → PASS.

### Task 4: `toggle` gains dnd, rotation, silent, vibrate

**Files:**
- Modify: `host/phone/Toggle.kt` (`toggleLabel`, `toggleSettingsIntent`), `host/phone/ToggleTool.kt`, `SystemActions.kt`, `AndroidManifest.xml` (`android.permission.ACCESS_NOTIFICATION_POLICY`), `app/MainActivity.kt` (grant case), `ToolTexts`
- Test: `android/app/src/test/java/com/prajanova/agent/host/phone/ToggleTest.kt`

**Interfaces:**
- Consumes: `TOGGLE_SETTINGS` from Task 1; `WRITE_SETTINGS_GRANT` from Task 3.
- Produces: `const val DND_ACCESS_GRANT = "nova.grant.DND_ACCESS"` (opens `Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS`); `SystemActions.setDnd(on: Boolean): Boolean`, `setAutoRotate(on: Boolean): Boolean`, `setRinger(mode: Int): Boolean`, `hasDndAccess(): Boolean`.

- [ ] **Step 1: Write failing tests**: `dnd on without DND access is Unavailable with DND_ACCESS_GRANT`; `silent on sets RINGER_MODE_SILENT, off sets NORMAL`; `vibrate on sets RINGER_MODE_VIBRATE`; `rotation needs WRITE_SETTINGS_GRANT when missing`; `new settings always needsConfirm == true`; `new settings do not use Shizuku` (fake Shizuku READY is never called for them); `wifi still uses the Shizuku path` (existing behaviour unchanged).
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*ToggleTest*'` → FAIL.
- [ ] **Step 3: Implement**: in `ToggleTool.prepare`, branch first on the four new settings → direct `SystemActions` call inside `PreparedStep.Ready(desc, needsConfirm = true)`; silent/vibrate/dnd check `hasDndAccess()` first (Android 7+ throws `SecurityException` otherwise; catch it → failed text). Old settings fall through to today's code.
- [ ] **Step 4: Run** the tests → PASS.

### Task 5: Full check and commit (agy), then phone test (Claude)

- [ ] **Step 1: Run** `cd core && cargo fmt --all && cargo clippy --all-targets -- -D warnings && cargo test` → PASS; `cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` → BUILD SUCCESSFUL, no test failures.
- [ ] **Step 2: Commit** on `feature/30-android-action-kits`: `git add -A core android && git commit -m "Add display_sound kit, more settings pages, more toggles (feature 30)"` with the Co-Authored-By trailer.
- [ ] **Step 3 (Claude, on the S22):** install; on the phone model ask "open battery settings", "open date and time settings", "dim the screen", "set media volume to 30 percent", "turn on do not disturb" (card appears → tap Deny), "turn off auto-rotate" (card → Deny). Check each lands on the right page or changes the right value; restore brightness and volume afterwards.
