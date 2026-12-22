# Feature 34: Skill builder, hero routing, and edge-case learning

Status: **draft** (2026-12-21). Inspired by the AI-orchestrator workflow ("train an agent like a week-one hire": audit past examples → split into narrow skills → route with a top-level hero skill → approve actions and save edge-case rules → schedule).

## Summary

Let the user create and refine their own `SKILL.md` playbooks inside NovaAgent—from plain instructions, pasted examples, or recent phone data—route across growing skills cleanly with a two-tier domain router, save one-line rules whenever an edge case comes up, and run scheduled triage playbooks that stage ready-to-approve confirm cards without ever acting unattended.

## Why for NovaAgent

- **Built-in skills are static today.** Feature 04 (`04-skills-as-text-files.md`) defines `files/skills/` for user skills, but there is no in-app way for NovaAgent to draft, validate, or update a user skill.
- **Permission memory is not behavior memory.** `✓✓ always allow` in `nova-policy` remembers *tool + target*, not *how the user wants a situation handled* (e.g. "when a message mentions a delivery OTP or bank alert, ignore it; when my manager messages on WhatsApp, draft a short reply").
- **Flat keyword triggers do not scale.** Trigger words already collide between skills (e.g. `play` between Media and YouTube in Feature 33) and will crowd Gemma 4 E2B's 2,048-token window once users add their own skills.
- **Scheduled tasks stop at plain text.** Feature 09 runs read-only briefings with no way to stage a follow-up action card when something needs a reply.

## Local vs. Hosted split

NovaAgent keeps its core rule: **the phone model runs everyday turns offline; the hosted model (Feature 28) is opt-in, typed chat only.**

| Capability | Local (Gemma 4 E2B) | Hosted (Feature 28: Claude / OpenAI-compatible / Mac Ollama) |
|---|---|---|
| **Drafting a new skill** | Works for short, explicit user instructions ("make a skill for my evening checklist") | Best when scanning long history (pasted chats/emails, 20+ notifications, or notes) to extract tone + decision steps into a compact `SKILL.md` |
| **Running a saved skill** | Runs every day offline (chat, voice bubble, scheduled) because each skill body is capped at ≤ 1,200 chars | Runs in hosted chats with the same `nova-policy` rules |
| **Saving an edge-case rule** | Runs locally — appending a 1-line rule costs minimal tokens | Runs identically |
| **Hero routing & triage** | Runs locally; small domain index fits inside 2,048 tokens | Runs identically |
| **Heavy daily digests** | Runs locally for phone data (calendar, notes, notifications) | Optional future opt-in for `TurnSource::Task` on Wi-Fi (see Decisions) |

The key pattern is **"Hosted builds the playbook; Local runs it every day"** (matching Feature 24's Mac-refine model).

## What the user gets

1. **Create a skill in chat:**
   - *"Read my last 15 WhatsApp notifications and build a skill for how I triage client messages."*
   - NovaAgent drafts a `SKILL.md` (name, domain, triggers, allowed tools, numbered steps, ≤ 1,200 chars), shows the full text in a **confirm card**, and saves it to `files/skills/<id>/SKILL.md` only on tap approval.
2. **Learn from edge cases ("Save as rule"):**
   - After NovaAgent asks what to do on an unfamiliar message or the user corrects a reply (*"Next time Rahul asks about gym timing, check my calendar first"*), NovaAgent offers to save a one-line rule into that skill's `## Learned rules` section (confirm card first).
3. **Hero routing (no trigger collisions):**
   - Skills are grouped into 6 domains: `communication`, `media`, `files_notes`, `device`, `research`, `custom`.
   - When triggers match multiple skills or none clearly match, a tiny domain index lets the model pick the right domain first, then read only the 3–5 skills inside it.
4. **"Prepare & Ask" scheduled triage:**
   - A scheduled triage skill (e.g. every 3 hours: *"check what I missed"*) runs read-only, buckets notifications into **Urgent / Needs Reply / FYI / Noise** using the user's rules, and posts a notification.
   - If a reply is needed, tapping the notification opens NovaAgent directly on a **confirm card** for `reply_notification` or `send_whatsapp`—nothing is ever sent automatically.

## Design

### 1. User skill format (extends Feature 04)

User skills live in app storage (`files/skills/<id>/SKILL.md`) using the exact same frontmatter as shipped skills, plus two optional fields:

```markdown
---
name: Client Triage
domain: communication
description: Sort client messages into urgent, reply needed, or ignore.
tools: read_notifications, reply_notification, read_calendar
triggers: client, triage, missed
model: phone
---
1. Call read_notifications for WhatsApp and Gmail.
2. Group messages into Urgent, Needs Reply, FYI, and Noise.
3. For Urgent or Needs Reply, draft a short reply in the user's tone and wait for approval.

## Learned rules
- If a message asks about scheduling, check read_calendar before drafting a reply.
- Ignore automated OTPs and delivery updates.
```

- **Hard limits (enforced in Rust `nova-brain` before saving):**
  - Body ≤ 1,200 chars (same cap as shipped skills so E2B's prompt budget stays safe).
  - At most 5 lines under `## Learned rules`; if full, NovaAgent asks the user which old rule to replace or merge.
  - Every tool in `tools:` must exist in `TOOL_TABLE` (or enabled `mcp_*` tools). Unknown tools are rejected.
  - User skills cannot override built-in skills of the same id (stored under `user_<id>` namespace).
  - `model:` is optional (`phone` default, or `hosted`). If a skill declares `model: hosted` in a phone chat and a hosted model is configured, the UI shows a 1-tap *"Switch this chat to Hosted model?"* chip; it never switches silently.

### 2. New tools

- `save_user_skill(id, name, domain, description, triggers, tools, body)` — creates or replaces a user skill in `files/skills/user_<id>/SKILL.md`.
- `append_skill_rule(id, rule)` — appends one concise rule line (≤ 140 chars) under `## Learned rules` of an existing user skill.
- `list_user_skills()` — read-only list of user-created skills (names, domains, enabled state) so the user can review, edit, or delete them.

### 3. Two-tier Hero routing (connects Feature 04 + Feature 06)

- Keep fast keyword trigger matching as the first pass so obvious requests stay single-round.
- When > 5 skills match or zero triggers match on an open-ended request, present the compact 6-line **domain index** (`communication`, `media`, `files_notes`, `device`, `research`, `custom`) instead of dumping all 25+ skills.
- Once a domain is chosen (or matched), offer only the skills in that domain and their declared tools.

### 4. "Prepare & Ask" scheduled triage (extends Feature 09 + Feature 10)

- Scheduled runs (`TurnSource::Task`) remain strictly read-only: outward tools are still hidden and refused by `nova-policy`.
- Add a lightweight **staged suggestion** payload (tool name + arguments + human summary, e.g. `reply_notification`) that a scheduled triage run can attach to its notification.
- Tapping the notification opens the chat with the staged action pre-loaded as a normal **tap-only confirm card** (re-checked by `nova-policy` at tap time).

### 5. Local decision filter (pre-LLM triage)

- Before feeding 30–50 notifications to the 2B model, apply deterministic local filtering in Kotlin/Rust (drop muted apps, OTP/system noise, and already-dismissed items) so only meaningful items enter the context window.

## Safety (`nova-policy`)

- **Every allow/ask/refuse rule stays in `packages/nova-policy/src/lib.rs`.**
- `save_user_skill` and `append_skill_rule` are classified as `ToolClass::Outward` (**always ask first**, tap-only confirm card showing the exact skill text or rule being written, and the tools it declares). Spoken "yes" never approves saving a skill or rule.
- `list_user_skills` is `ToolClass::ReadOnly` (does not taint the turn).
- **Prompt-injection defense:** Because a skill can be drafted after reading untrusted notifications or web pages (a tainted turn), the confirm card must show the full body and `tools:` list in plain text. A user skill can never grant permission to bypass `nova-policy`: every tool call a skill instructs still goes through `nova-policy::decide` and taint checks as normal.
- **Unattended runs:** Scheduled triage never executes outward tools; it can only stage a confirm card for the user to tap later.

## Where the code goes

- **`packages/nova-policy/src/lib.rs`:** Add `save_user_skill` (`Outward`), `append_skill_rule` (`Outward`), `list_user_skills` (`ReadOnly`) to `TOOL_TABLE` and tests.
- **`packages/nova-brain/src/tool_specs.rs`:** Add specs for the three tools.
- **`packages/nova-brain/src/skills.rs`:** Support `domain` and optional `model` frontmatter fields, user skill validation (length cap, 5-rule cap, tool allowlist check), and two-tier domain index builder.
- **`apps/android/.../host/phone/UserSkillTools.kt` (new):** Implement `SaveUserSkill`, `AppendSkillRule`, `ListUserSkills` writing to `files/skills/user_<id>/SKILL.md`, registered in `AllTools.kt`.
- **`apps/android/.../schedule/`:** Optional staged-card payload on scheduled task notifications; tapping opens `ChatViewModel` with the confirm card.
- **`apps/android/.../ui/settings/`:** User Skills list screen (view, enable/disable, delete) — design from Stitch before building.

## Related follow-up (Feature 29 addendum)

- **Opt-in LAN MCP for Mac Companion:** Feature 28 allows plain `http://` on private LAN IPs for local LLMs (Ollama / LM Studio), whereas Feature 29 blocks private IPs (`is_blocked_host`) for MCP servers. Adding an explicit opt-in **"Allow local network MCP"** toggle in Feature 29 lets a user skill on the phone call a local Mac MCP server (e.g. reading a local spreadsheet or running a Mac script) over home Wi-Fi while staying off the cloud and behind `nova-policy` confirm cards.

## Build order

1. **Skill schema + validation in Rust (`nova-brain` + `nova-policy`):** `domain` field, user skill validator, policy rows, and unit tests.
2. **User skill tools (`UserSkillTools.kt`):** `save_user_skill`, `append_skill_rule`, `list_user_skills` with confirm cards and unit tests.
3. **Two-tier Hero routing:** Group existing 20 skills into the 6 domains; verify on E2B that trigger collisions drop and token usage stays under budget.
4. **Notification triage + "Prepare & Ask" scheduled notifications:** Local noise filter + staged confirm card handoff from notification tap.
5. **Settings UI for managing user skills** (after Stitch design).

## Tests

- `nova-policy`: `save_user_skill` and `append_skill_rule` return `AskFirst` (clean and tainted, Brain and Bubble); `list_user_skills` returns `Run` and does not taint.
- `nova-brain`: rejects user skills over 1,200 chars, with > 5 learned rules, with unknown tools, or colliding with a built-in skill id; domain router returns the 6-domain index when triggers are ambiguous.
- Kotlin unit tests: confirm card shows full body and declared tools before writing; canceling writes nothing; appending a rule preserves existing body and respects the 5-rule cap; scheduled triage stages a card without executing outward tools.
- Phone check (S22 Ultra): draft a triage skill in a hosted chat, approve it, switch back to local Gemma 4 E2B, and run it offline on real notifications.

## Decisions for the owner

1. **Hosted model for scheduled digests?** Currently `may_use_hosted(TurnSource::Task)` is `false` (Feature 28). Keep scheduled tasks phone-only by default, or add an opt-in per-task toggle ("Use connected hosted/LAN model on Wi-Fi") for heavy daily briefs?
2. **LAN MCP toggle in Feature 29?** Allow an explicit opt-in toggle for private LAN MCP servers so NovaAgent can talk to a Mac companion over local Wi-Fi?

## Not included

- Automatic self-modifying skills without a confirm card (too risky under prompt injection).
- Multi-agent background daemons or autonomous replying without user confirmation.
- Sharing/importing untrusted third-party skill packs from the web (wait until skill signing/review UX exists).
- Standalone vibe-coded UI dashboards inside NovaAgent (moved out in Feature 26).
