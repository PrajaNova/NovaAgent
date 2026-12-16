# Feature 4: Skills as plain text files, read on demand

Status: done (2026-12-16); phone check pending. Shipped skills: morning_briefing, bedtime, find_my_file, messaging, research, documents, summarize_content (the last four ported from Mika).
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; Draco runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
A skill is a short Markdown file of steps ("morning briefing", "send a WhatsApp message", "free up space"). The model sees only a one-line index of skills and reads a skill's file when the task needs it. Adding a skill means adding a file, not code.

## Mika reference
`skills/<id>/SKILL.md`, with `skill_search` and `skill_read` tools. Skills are not pre-matched: the model sees the index and chooses. Teach-by-demonstration can also produce skills.

## Why for Draco
- Our request is "more agentic skills" without a new tool class each time.
- A 2B model can follow a 5-step list far better than it can plan. The file carries the plan.
- Text files are cheap on the 2,048-token window: index of ~15 tokens per skill, one body of 100-300 tokens loaded only when used.

## Design
- `app/src/main/assets/skills/<id>/SKILL.md` with a front matter: `name`, `description` (one line), `triggers` (words), `tools` (which tools the skill may use), `model` (optional preference).
- Two tools in `agent/tools/`: `skill_read(id)` returns the body; the index (names + descriptions of skills whose triggers match the message) goes in the system prompt, like `Prompts.toolsFor`.
- User skills: files in app storage (`files/skills/`), same format, added from Settings or a share target.
- A skill's steps are plain instructions that call our existing tools; confirm cards and the taint rule still apply to each tool call.
- First skills: morning briefing, bedtime routine, "where is my file" (uses `find_files` with `showing`).

## Safety
Skill text is code-like instructions: built-in skills ship with the app; user skills are shown once for approval and may only use the tools they declare (a skill can't call `phone_call` unless it lists it).

## Prerequisites
Tool calling on LiteRT-LM (done), one-file tools (done).

## Effort and order
Small to medium. First in the list: it unlocks features 05, 08 and the morning briefing.

## Open questions
Does the index fit when 30+ skills exist (see 06)? Should a skill be able to pin a model (Qwen for speed, Gemma for vision)?
