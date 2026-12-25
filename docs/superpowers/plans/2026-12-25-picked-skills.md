# Picked Skills Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. In this repo `agy` writes the code from a brief per task (AGENTS.md "Building a screen" step 4); Claude reviews, builds and tests.

**Goal:** The user picks one of 8 skills from + → Skills; it stays on for that chat, and every typed turn starts with that skill's steps in the system prompt and its tools offered.

**Architecture:** `pickable: true` skills load like found skills but are hidden from `search_tools`, the index and `skill_read`. The host stores a skill id per chat and passes it as `TurnConfig.picked_skill`. `nova-brain` starts the turn with that skill active, adds its steps to the system prompt under `Skill in use: <name>`, and offers its tools on top of the normal ones.

**Tech Stack:** Rust (nova-types, nova-brain, nova-store, nova-ffi, UniFFI), Kotlin host, Swift host, Flutter (`nova_ui`).

**Spec:** `docs/superpowers/specs/2026-12-25-picked-skills-design.md`

## Global Constraints

- `nova-policy` is not changed. Every send, delete or toggle still asks; taint rules unchanged.
- Body ≤ `MAX_BODY_CHARS` (1,200). Tools only from existing tool names.
- Nothing is added to the user's message or to saved history text.
- Picked skill applies to typed chat turns only; bubble, wake word, Talk and scheduled rules pass `picked_skill: None`.
- One skill per chat; `chat.new` clears it.
- No new dependencies. `cargo fmt --check`, `clippy -D warnings`, `cargo test --workspace`, `cargo test -p nova-layers` pass.
- Write "NovaAgent". English only.

## Review Focus

1. A chat saved with a skill id that no longer ships (renamed or removed): the turn runs as if none was picked, and `chat.state.skill` is `null`, so the chip disappears. Test in Task 3 and Task 5.
2. A picked skill with no tools (`rewrite`): the prompt has its steps, and `search_tools` is still offered so "set an alarm" still works. Test in Task 3.
3. A picked skill with the hosted model: same steps in the prompt. Test in Task 3 (hosted path uses the same `prompts::system`).
4. The bubble speaks while a chat has a skill on: the bubble turn has no picked skill. Checked on the phone in Task 8.
5. A tight context window: the skill's tools that don't fit are dropped as `with_skill_tools` does today, and the turn still runs. Test in Task 3.

---

### Task 1: Skill type, loader and the 8 skill files

**Files:**
- Modify: `packages/nova-types/src/lib.rs` (struct `Skill`, line ~120)
- Modify: `packages/nova-brain/src/skills.rs`
- Modify: `packages/nova-ffi/src/lib.rs` (FFI `Skill`, line ~316, and its `From` impls)
- Create: `packages/skills/{plan_my_day,rewrite,draft_reply,summarize,explain_simply,brainstorm,quiz_me,decide}/SKILL.md`, the text copied exactly from spec §6
- Modify: the shipped-skill count in `packages/nova-brain/src/turn/mod.rs` (`assert_eq!(cfg.skills.len(), 21)` → 29), plus any other test that counts shipped skills

**Interfaces:**
- Produces: `Skill { id, name, description, tools, body, pickable: bool, hint: Option<String> }` in nova-types and the same in FFI (`#[uniffi(default)]` on both new fields). Every `Skill { .. }` literal in tests gets `pickable: false, hint: None` (or `..Default::default()` if you derive `Default`).

- [ ] **Step 1: Write the failing tests** in `skills.rs` tests:
  - `parses_pickable_and_hint`: `md` with extra lines `pickable: true` and `hint: Ideas for what?` → `pickable == true`, `hint == Some("Ideas for what?")`.
  - `pickable_defaults_false`: `md_default()` → `pickable == false`, `hint == None`.
  - `empty_tools_line_is_allowed`: `tools:` empty → `Some(skill)` with `tools.is_empty()`.
  - `shipped_pickable_skills`: loading `packages/skills` gives exactly these pickable ids: `brainstorm, decide, draft_reply, explain_simply, plan_my_day, quiz_me, rewrite, summarize`, each with a non-empty `hint`.
- [ ] **Step 2:** `cargo test -p nova-brain skills` fails.
- [ ] **Step 3:** Add the fields, parse `pickable` (`"true"` only) and `hint` (empty → `None`) in `parse_skill`, and add the 8 files.
- [ ] **Step 4:** `cargo test -p nova-brain` passes (including `shipped_skills_all_parse` and `every_tool_is_covered_by_a_shipped_skill`).
- [ ] **Step 5:** Commit "Add pickable skills and the 8 picked skill files".

### Task 2: Keep pickable skills out of search and skill_read

**Files:**
- Modify: `packages/nova-brain/src/skills.rs` (`index`)
- Modify: `packages/nova-brain/src/search_tools.rs`
- Modify: `packages/nova-brain/src/turn/tools.rs` (the `skill_read` handling, near line 543) and `tool_specs.rs::skill_read_for_ids` callers

**Interfaces:**
- Produces: `pub fn found(skills: &[Skill]) -> impl Iterator<Item = &Skill>` in `skills.rs` (non-pickable only). `index`, `search_tools` and `skill_read` use it.

- [ ] **Step 1: Failing tests:**
  - `index_skips_pickable` (skills.rs): `index` of `[found, pickable]` has one line.
  - `search_never_returns_pickable` (search_tools.rs): with all shipped skills, queries `"plan my day"`, `"summarize this"`, `"rewrite"` return no hit whose id is one of the 8 picked ids.
  - `skill_read_refuses_pickable` (turn/mod.rs): a model call `skill_read {id: "rewrite"}` doesn't put it in `active_skills` and returns the not-found result that unknown ids get today.
- [ ] **Step 2:** Tests fail.
- [ ] **Step 3:** Implement `found` and filter in the three places.
- [ ] **Step 4:** `cargo test -p nova-brain` passes; existing ranking tests unchanged.
- [ ] **Step 5:** Commit "Hide picked skills from search and skill_read".

### Task 3: The turn starts with the picked skill

**Files:**
- Modify: `packages/nova-brain/src/turn/mod.rs` (`TurnConfig`, line ~157)
- Modify: `packages/nova-brain/src/turn/loop_.rs` (line ~177, `let active_skills = Vec::new();`, and the `prompts::system` call ~575)
- Modify: `packages/nova-brain/src/prompts.rs` (`system`)
- Modify: `packages/nova-brain/src/turn/tools.rs` (round limit ~133)
- Modify: `packages/nova-ffi/src/lib.rs` (FFI `TurnConfig` ~1263 and `From`), plus the trace record

**Interfaces:**
- Consumes: `Skill.pickable` (Task 1).
- Produces: `TurnConfig.picked_skill: Option<String>` (brain) and `picked_skill: Option<String>` with `#[uniffi(default)]` (FFI; Kotlin `pickedSkill`, Swift `pickedSkill`). `prompts::system(.., picked: Option<&Skill>, ..)`, a new parameter after `active`.

- [ ] **Step 1: Failing tests** in `turn/mod.rs` (use the fake runtime as the existing tests do):
  - `picked_skill_in_round_one_prompt`: `cfg.skills = all_shipped_skills(); cfg.picked_skill = Some("plan_my_day".into())` → round 1 system prompt contains `"Skill in use: Plan my day"` and the body's first line `"1. Call get_time for the current time."`; offered tools include `calendar`, `notes`, `clock`, `search_tools`.
  - `picked_skill_without_tools_keeps_search`: `picked_skill = Some("rewrite")` → prompt contains `"Skill in use: Rewrite"`; offered tools include `search_tools`.
  - `unknown_picked_skill_is_ignored`: `Some("gone")` → round 1 system prompt equals the one with `None`.
  - `found_skill_id_cannot_be_picked`: `Some("alarms_timers")` (not pickable) → same as `None`.
  - `picked_skill_does_not_skip_confirm`: `picked_skill = Some("draft_reply")`, model calls `whatsapp` send → a confirm card is raised (same assertion as the existing WhatsApp-send confirm test).
  - `picked_skill_tight_window_still_runs`: like `with_skill_tools_skips_oversized_tool_and_keeps_smaller_ones` but via `picked_skill` → the turn produces a reply.
  - In `prompts.rs`: `picked_block_in_every_call_mode`: with `set_found_tools_call_mode_for_test` set to each mode, `system(.., Some(&skill), ..)` contains `"Skill in use: "`.
- [ ] **Step 2:** Tests fail.
- [ ] **Step 3:** Implement:
  - In `loop_.rs`, resolve `config.picked_skill` against `config.skills` where `pickable`; if found, `active_skills = vec![skill]`.
  - In `prompts::system`, when `picked` is `Some`, append `"\nSkill in use: {name}\n{body}"` regardless of `prompt_skills`; the picked skill isn't also written by the `for s in active` loop.
  - Offered tools when picked: the skill's tools (via `with_skill_tools`) plus the normal `fallback_tools` set, deduplicated by name, in that order.
  - Round limit: `MAX_SKILL_ROUNDS` when the picked skill has tools.
  - Record `picked_skill` in the turn trace.
- [ ] **Step 4:** `pnpm run core:fmt && pnpm run core:lint && pnpm run core:test` pass; `cargo test -p nova-layers` passes.
- [ ] **Step 5:** Commit "Start a turn with the chat's picked skill".

### Task 4: Store the skill per chat and per reply

**Files:**
- Modify: `packages/nova-store/src/chats.rs` (schema version 6 → 7, the `ChatMeta`-style struct with `brain` at line ~16, the message struct)
- Modify: `packages/nova-ffi/src/lib.rs` (`set_chat_skill` beside `set_chat_brain` ~2366; message and chat records)

**Interfaces:**
- Produces: `ChatStore::set_chat_skill(&self, id: &str, skill: Option<&str>) -> Result<(), StoreError>`; chat field `skill: Option<String>`; message field `skill_id: Option<String>` (set on assistant messages). FFI `set_chat_skill(id: String, skill: Option<String>)`; the FFI chat and message records get the same fields.
- Migration: `ALTER TABLE chats ADD COLUMN skill TEXT` and `ALTER TABLE messages ADD COLUMN skillId TEXT`, `user_version` 7, following the existing `from_version` ladder.

- [ ] **Step 1: Failing tests** in `chats.rs`:
  - `set_and_clear_chat_skill`: set `Some("rewrite")` → read back `Some`; set `None` → `None`.
  - `migrates_v6_to_v7`: a v6 database opens, has `skill = NULL` on old chats and `skillId = NULL` on old messages.
  - `message_keeps_skill_id`: saving an assistant message with `skill_id = Some("quiz_me")` reads back the same.
- [ ] **Step 2:** Tests fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** `cargo test -p nova-store` and `pnpm run core:test` pass.
- [ ] **Step 5:** Commit "Save the picked skill with the chat".

### Task 5: Android host

**Files:**
- Modify: `apps/flutter/nova_app/android/app/src/main/java/com/prajanova/agent/core/ChatStore.kt` (`setSkill` beside `setBrain` line ~158)
- Modify: `.../chat/ChatViewModel.kt` (`setChatSkill` beside `setChatBrain` line ~286; state field `chatSkill`)
- Modify: `.../app/flutter/ChatBridge.kt` (`"chat.setSkill"` beside `"chat.setBrain"` line 58; `chat.state` gets `skill`)
- Modify: `.../app/flutter/AppBridge.kt` (`"skills.list"` line 88 adds `pickable`, `hint`)
- Modify: `.../core/PhoneBrain.kt` (`FfiTurnConfig(` line 191 gets `pickedSkill`)
- Test: `apps/flutter/nova_app/android/app/src/test/.../ChatViewModelSkillTest.kt` (new)

**Interfaces:**
- Consumes: FFI `set_chat_skill`, `TurnConfig.pickedSkill`, `Skill.pickable/hint` (Tasks 1, 3, 4).
- Produces (wire, same on Apple): `chat.setSkill {skillId: String?}` → `null`. `chat.state.skill: {id, name, hint} | null`. `skills.list[i].pickable: Boolean`, `.hint: String?`. Each assistant message in `chat.state` has `skillId: String?`.

- [ ] **Step 1: Failing tests** (`ChatViewModelSkillTest`):
  - `setChatSkill_beforeFirstMessage_isUsedForFirstTurn`: no chat yet → `setChatSkill("rewrite")`, send → the turn's config has `pickedSkill == "rewrite"` and the new chat is saved with `"rewrite"`.
  - `newChat_clearsSkill`.
  - `unknownSavedSkill_showsNull`: an opened chat saved with `"gone"` → state `skill == null`.
  - `bubbleTurn_hasNoPickedSkill`: a turn with source bubble → `pickedSkill == null`.
- [ ] **Step 2:** `PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH" ./gradlew :app:testDebugUnitTest --tests '*ChatViewModelSkillTest'` fails.
- [ ] **Step 3:** Implement. Only typed chat turns pass `pickedSkill`; the bubble, rules and wake-word paths pass `null`.
- [ ] **Step 4:** The same command passes; `flutter build apk --debug` succeeds.
- [ ] **Step 5:** Commit "Android: chat.setSkill and picked skill per chat".

### Task 6: Apple host

**Files:**
- Modify: `apps/flutter/nova_app/apple/NovaHost/Engine/ChatController.swift` (`setSkill` beside `setBrain` line 251; `TurnConfig(` line 469 gets `pickedSkill`)
- Modify: `apps/flutter/nova_app/apple/NovaHost/Channel/Bridges.swift` (`"chat.setSkill"` beside line 351; `chat.state.skill`; `"skills.list"` line 50 adds `pickable`, `hint`)
- Modify: `apps/flutter/nova_app/apple/NovaHost/Engine/RulesScheduler.swift` (`TurnConfig(` line 266: `pickedSkill: nil`)

**Interfaces:**
- Consumes/produces: the same wire shapes as Task 5.

- [ ] **Step 1:** Implement to match Task 5's wire shapes and rules.
- [ ] **Step 2:** `scripts/build-mac-app.sh` builds; `cd apps/flutter/nova_app && flutter build ios --simulator` builds.
- [ ] **Step 3:** Run the Mac app: pick Rewrite, send "fix: me and him goes to shop tomorow" → the reply is a rewrite; quit and reopen → the chip is still there.
- [ ] **Step 4:** Commit "Apple: chat.setSkill and picked skill per chat".

### Task 7: Canvas screens (Claude, not agy)

**Files (canvas "NovaAgent redesign"):** `project/Skills.dc.html`, `Skills-m.dc.html`, `PlusMenu.dc.html`, `PlusMenu-m.dc.html`, `Chat.dc.html`, `Chat-m.dc.html`, and a new `SkillSheet.dc.html` + `SkillSheet-m.dc.html`, listed in `canvas.json` on page 2 · Ask and act.

- [ ] **Step 1:** Pull the live files and read `DESIGN.md` and the screen comments.
- [ ] **Step 2:** Skills: add the **Use in a chat** section (the 8 rows, spec §1 names and descriptions, labelled Example). SkillSheet: name, description, "Uses: Calendar, Notes", the **Use in this chat** button. Chat: the `✦ Plan my day ✕` chip above the composer, the hint placeholder, and the `✦ Plan my day` label under a reply. Links go to real `.dc.html` files, never `#`.
- [ ] **Step 3:** Save only the changed files against the live version.

### Task 8: Flutter UI and the phone test

**Files:**
- Modify: `apps/flutter/nova_ui/lib/src/host/models.dart` (`Skill` line 972: `pickable`, `hint`; `ChatState`: `skill`; message: `skillId`)
- Modify: `apps/flutter/nova_ui/lib/src/host/nova_host.dart` (`chatSetSkill(String? id)` beside `chatSetBrain` line 73)
- Modify: `apps/flutter/nova_ui/lib/src/host/fake_host.dart`
- Modify: `apps/flutter/nova_ui/lib/src/screens/flow7/skills_screen.dart` (Use in a chat section, sheet button)
- Modify: the composer in `apps/flutter/nova_ui/lib/src/screens/flow2/` (chip, ✕, hint) and the reply bubble (label)
- Modify: `apps/flutter/nova_ui/lib/src/icons/nova_icons.dart` only if an icon from spec §4.5 is missing (use `star` otherwise)

**Interfaces:**
- Consumes: Task 5 wire shapes. Build from the Task 7 canvas screens.

- [ ] **Step 1:** Implement against `FakeHost`. "Use in this chat" calls `chatSetSkill(id)` and returns to the chat. ✕ calls `chatSetSkill(null)`.
- [ ] **Step 2:** `flutter analyze` in `nova_ui` is clean; `flutter build apk --debug` succeeds; install with `adb install -r`.
- [ ] **Step 3: Phone test** (tell the owner before and after; check NovaAgent is in front before every tap; only silent requests at night 22:00–08:00):
  - Plan my day → the plan lists today's real events in time order and ends with the reminders question. Answer nothing.
  - Rewrite → "fix: me and him goes to shop tomorow" is rewritten.
  - Quiz me "planets, easy" → answer 3 questions; the score is right.
  - Draft a reply → ask it to send to a contact; the confirm card appears; tap **Cancel**.
  - Force-stop and reopen → the chip is still there. New chat → no chip.
  - Leave the app with a skill on and say "what is the time" to the bubble → a normal answer; the trace shows no picked skill.
- [ ] **Step 4:** Commit "Flutter: pick a skill for a chat".
