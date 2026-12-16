# Skills as plain text files: design

Feature doc: `docs/features/04-skills-as-text-files.md`. Status: approved 2026-12-16; amended same day to add Mika's skills (see "Mika's skills").

## Intent
Let Draco do multi-step jobs (morning briefing, bedtime routine, "where is my file") by reading a short Markdown plan, so a 2B model with a 2,048-token window follows steps instead of planning. A new skill is a new file, not new code.

## Goals / non-goals / anti-goals
- Goals: built-in skills in assets; model sees a one-line index and decides to read one; skill steps use existing tools.
- Non-goals (this step): user-added skills, share target, teach-by-demonstration, per-skill model pinning, 30+ skill scaling (see feature 06).
- Anti-goal: a skill must never let a tool run that the normal confirm cards / taint rule would block, or one it didn't declare.

## Approaches (user picked A on 2026-12-16)
- A. Model decides (Mika's way): index always in the system prompt, `skill_read(id)` returns the body. Costs one extra model round-trip; relies on the model choosing. CHOSEN.
- B. App decides: trigger words inject the body directly. Rejected by the user.

## Design
- `app/src/main/assets/skills/<id>/SKILL.md`, front matter: `name`, `description` (one line), `tools` (tool names the skill may use). `triggers`/`model` from the feature doc are dropped for now (A has no matching step; no model pinning yet). My call.
- Index: one line per skill ("id: description") in the system prompt, only when at least one skill exists. ~15 tokens each.
- `skill_read(id)` is a core tool in `agent/tools/`, one file like the others. Result = the body (100-300 tokens, capped). Unknown id returns an error listing valid ids.
- Declared tools: today the offered tool list is fixed per turn (`PhoneBrain`: `val offered`). After `skill_read`, the skill's declared tools are added to the offered list for the rest of the turn (budget permitting, using the same fit check as `offeredTools`). This is the one engine change.
- Allow-list enforcement: while a skill is active, a call to a tool not in its `tools` list is refused with an error result. Confirm cards and taint rule are unchanged for every call.
- Loading: `SkillRepository` reads assets once, parses front matter, malformed files are skipped and logged (my call).
- First skills: `morning_briefing`, `bedtime`, `find_my_file` (uses `find_files` with `showing`).

## Mika's skills (added by the user's request: "copy all the skills from Mika's repo")
- All 8 Mika skills are copied unmodified into `docs/reference/mika-skills/` with Apache-2.0 `LICENSE`, `NOTICE` and a README (done, not shipped). Mika's skills are Chinese, 2-17 KB and use tools Draco lacks, so they cannot ship as they are.
- Four are ported to short English Draco skills (`messaging`, `research`, `documents`, `summarize_content`) using only Draco's tools; the other four are parked in the README with the feature they belong to. My call; tell me if you want any parked one ported now.
- The three first skills from the feature doc stay (`morning_briefing`, `bedtime`, `find_my_file`). Ids use underscores.

## Left to the builder
Exact body wording of the first three skills; token caps; test fakes for the asset source.

## Tests
Front matter parsing; index text; `skill_read` ok/unknown; tools added after read; call outside the allow-list refused.
