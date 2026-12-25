# Picked skills: "Plan my day" first

## Why
The user picks a skill from the + menu and NovaAgent follows that skill's
instructions for the rest of the chat, the way Gemini Gems or ChatGPT modes
work, so nobody has to type a long instruction every time. The first skill is
**Plan my day**. More skills (Rewrite, Draft a reply, Summarize, Explain simply,
Brainstorm, Quiz me, Decide) follow once this one works.

## Tools vs skills
- **A tool** is something the phone *does*: `calendar`, `notes`, `set_alarm`.
  It runs Kotlin/Swift code and returns a result. `nova-policy` decides whether
  it runs, asks first, or is refused.
- **A skill** is *instructions* for the model: a short Markdown recipe saying
  which tools to call, in what order, and how to shape the answer. It runs no
  code and can't grant any permission.
- **Found skills** (the 21 we have) are picked by the model through
  `search_tools` + `skill_read`. **Picked skills** (new) are chosen by the user
  in the + menu and stay on for the chat.

## Goals
- + menu → Skills → a skill's sheet has **Use in this chat**.
- A chip `✦ Plan my day ✕` sits above the composer. It stays on for that chat
  (saved with the chat) until the user taps ✕ or starts a new chat.
- Every turn sent with the chip on starts with that skill already active: its
  steps go into the prompt and its tools are offered, with no search needed.
- Ships one picked skill: `plan_my_day`.

## Non-goals
- No user-written skills yet.
- No picking skills in the voice bubble.
- No change to any rule in `nova-policy`. A picked skill can't skip a question.
- No Translate skill (owner decision: English only).

## Anti-goals
- A picked skill must never make a send, delete or toggle run without asking.
- It must not make ordinary chat (with no chip) slower or different.

## Approaches
1. **Preload the picked skill as the turn's active skill (chosen).** Host sends
   `picked_skill` in `TurnConfig`. `nova-brain` puts it in `active_skills`
   before round 1, just as if `skill_read` had run. This reuses the existing
   scoping of tools, round limits and the prompt text.
2. Add the skill text to the user's message. Rejected: owner decision
   "nothing is added to the user's message", and it would pollute history.
3. A separate system-prompt block for picked skills. Rejected: a second way to
   do what `active_skills` already does.

## Design
- **Skill file:** `packages/skills/plan_my_day/SKILL.md`, with a new front-matter
  line `pickable: true`. `nova_types::Skill` gets `pickable: bool` (default
  false), and `parse_skill` reads it. Body ≤ 1,200 characters. Tools: `calendar`,
  `notes`, `get_time`, plus `alarms_timers` style reminders only if the user asks
  for them. Draft steps: read today's calendar; list today's notes; get the
  time; output a time-ordered plan from now to the evening, with fixed events
  as anchors and free slots filled from the notes; end with one question
  ("Want me to set reminders for any of these?"). It doesn't set anything
  without being asked.
- **Core:** `TurnConfig.picked_skill: Option<String>` (UniFFI default `None`).
  In `loop_.rs`, when it names a known skill, start with
  `active_skills = vec![that skill]` and leave `skill_read` out of round 1. An
  unknown id is ignored. Tests in `nova-brain`: a picked skill is active from
  round 1, its tools are offered, and confirm rules are unchanged (a send still
  asks).
- **skills.list:** each entry also has `pickable`.
- **Host channel:** `chat.setSkill {skillId | null}`, like `chat.setBrain`. The
  host saves the skill id on the current chat, includes it in the `chat.state`
  topic as `skill: {id, name} | null`, and passes it to `run_turn`.
  `chat.new` clears it. Android (Kotlin) and Apple (Swift) both implement it.
- **Flutter:** the Skills screen's detail sheet shows **Use in this chat** for a
  pickable skill. The composer shows the chip from `chat.state.skill`; ✕ calls
  `chat.setSkill(null)`. `FakeHost` supports both.
- **Canvas:** the canvas has no screen yet for the chip or the "Use in this
  chat" button. Add them to the Skills and PlusMenu boards (desktop + phone)
  before building the Flutter part.

## Left to the builder
- The exact wording of the skill's steps (tune it on the S22 with LFM3).
- Where in Kotlin/Swift the per-chat skill id is stored (next to the chat's
  brain choice is the obvious place).
