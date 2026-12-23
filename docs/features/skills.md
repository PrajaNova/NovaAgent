# Skills

A skill is a short Markdown plan the model reads when a request needs it. Adding a skill is adding a file, not code.

## Built
- `packages/skills/<id>/SKILL.md` (20 skills): front matter `name`, `description`, `tools`, then at most 1,200 characters of steps. Gradle copies them into the APK; the Mac app reads the same files.
- `nova-brain/src/skills.rs` parses them; unknown tool names are dropped.
- The model finds skills with `search_tools` and reads one with `skill_read`; a skill's tools are offered only after it is read. A read skill may use only the tools it declares.
- App skills (YouTube, Maps, Gmail, WhatsApp) and `open_link` for an allow-list of hosts.

## To build: user skills
"Make a skill for my evening checklist": NovaAgent drafts a `SKILL.md`, shows the full text and its tools on a tap-only card, and saves it only on a tap.
- Saved in app storage as `files/skills/user_<id>/SKILL.md`, the same format; a user skill can't replace a built-in id.
- Checked in `nova-brain` before saving: at most 1,200 characters, every tool exists. `save_user_skill` is `Outward` in `nova-policy`; a spoken yes never saves.
- Every tool call a skill makes still goes through `nova-policy` and taint.
- Settings lists user skills and deletes them (design from Stitch first).
- Drafting from long history works best with the hosted model; running a saved skill works on the phone model.

## Not doing
Domains and hero routing (replaced by `search_tools`), learned rules appended to skills, self-changing skills, skill packs from the web.
