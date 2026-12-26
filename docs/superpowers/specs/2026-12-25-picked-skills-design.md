# Picked skills

Status: design, 2026-12-25. Replaces the short "Plan my day first" draft. 2026-12-26: Plan my day (calendar and notes) is replaced by Plan a trip, a day or multi-day trip planner (owner).

## 1. What this is and why

The user taps **+ → Skills**, picks a skill (say "Rewrite"), and NovaAgent
follows that skill's instructions for the rest of the chat. This is what the
Claude, ChatGPT and Gemini phone apps offer as Skills, GPTs or Gems: one tap
instead of typing a long instruction every time.

NovaAgent ships 8 picked skills, the ones those apps share:

| id | Name | What it does | Tools |
|---|---|---|---|
| `plan_a_trip` | Plan a trip | A day out or a whole trip, planned day by day around what you like, from one web search and what NovaAgent remembers | web.search, notes.save, clock.reminder |
| `rewrite` | Rewrite | Fixes and rewrites text: clearer, shorter, more formal or friendlier | none |
| `draft_reply` | Draft a reply | Writes a reply to a message or email in the user's voice; sending asks first | message, whatsapp, send_email, notifications |
| `summarize` | Summarize | Short points from pasted text, a file, a web page or notifications | files, web, notifications |
| `explain_simply` | Explain simply | Explains a topic in plain words with one example | web |
| `brainstorm` | Brainstorm | 5 to 10 distinct ideas, one line each | none |
| `quiz_me` | Quiz me | One question at a time on a topic, checks answers, keeps score | none |
| `decide` | Decide | Pros and cons of the options, then a clear recommendation | none |

Translate is left out because of the owner's English-only decision (2026-12-21).

## 2. Tools and skills

- **A tool** is something the phone does (`calendar`, `notes`, `clock`). Kotlin
  or Swift code runs and returns a result. `nova-policy` decides whether it
  runs, asks first, or is refused.
- **A skill** is instructions for the model: a short Markdown recipe that says
  which tools to call, in what order, and how to shape the answer. It runs no
  code and grants no permission.
- **Found skills** (the 21 in `packages/skills/` today) are tool recipes the
  model finds by itself through `search_tools` and reads with `skill_read`.
- **Picked skills** (new) are chosen by the user and stay on for the chat. Some
  use tools (Plan a trip); most only shape the answer (Rewrite).

The two kinds use the same file format and loader. One front-matter line,
`pickable: true`, marks a picked skill.

## 3. What the user sees

1. In the composer, **+** opens the Add menu (canvas board PlusMenu).
   **Skills** opens the Skills screen.
2. The Skills screen has a new top section, **Use in a chat**, with the 8
   picked skills as rows: icon, name, one-line description. The found skills
   stay below under their filter chips as they are now.
3. Tapping a picked skill opens its sheet: name, description, the tools it
   may use ("Uses: Calendar, Notes"), and a primary button **Use in this chat**.
4. Tapping the button goes back to the chat. A chip sits above the text box:
   `✦ Plan a trip ✕`. The placeholder text changes to the skill's hint (for
   Plan a trip: "Where to, which dates, and what do you enjoy?").
5. The chip stays for that chat: through app restarts, and when the chat is
   reopened from Recent. ✕ removes it. **New chat** starts with no chip.
6. Picking another skill replaces the chip. There is only one picked skill
   per chat.
7. In the chat history, each reply made with a skill on shows a small label
   under it: `✦ Plan a trip`.

Text sketch (phone):

```
┌───────────────────────────────┐
│  …chat…                        │
│                                │
│ ┌ ✦ Plan a trip  ✕ ┐            │
│ ┌────────────────────────────┐ │
│ │ Anything fixed today? Gym…  │ │
│ │ +  Tools            🎤  ▮▮▮ │ │
│ └────────────────────────────┘ │
└───────────────────────────────┘
```

## 4. How it works

### 4.1 Skill files
- They live in `packages/skills/<id>/SKILL.md`, like the found skills, and are
  copied into the APK and the Apple bundle in the same way.
- New front-matter keys:
  - `pickable: true`. Missing or anything else means false.
  - `hint: <text>`: the composer placeholder while the chip is on. Optional;
    the default is "Ask NovaAgent".
- `tools:` may be empty for skills that use no tools.
- The body has the same 1,200-character limit as now (`MAX_BODY_CHARS`). These
  skills target LFM3-1.7B, so keep sentences short and number the steps.

### 4.2 Types and loader (`nova-types`, `nova-brain/src/skills.rs`)
- `Skill` gets `pickable: bool` and `hint: Option<String>`.
- `parse_skill` reads both.
- `skills::index()` and `search_tools` leave pickable skills out. Picked skills
  are never found by the model by themselves, so they can't clash with found
  skills (`summarize` vs `summarize_content`), and the system prompt for a
  chat with no chip stays exactly as it is today.
- `skill_read` refuses a pickable id (it isn't in the found list).

### 4.3 The turn (`nova-brain/src/turn/`)
- `TurnConfig` gets `picked_skill: Option<String>`. The FFI `TurnConfig` gets
  the same with `#[uniffi(default)]`.
- At turn start (`loop_.rs`, where `active_skills` starts empty): if
  `picked_skill` names a loaded pickable skill, then
  `active_skills = vec![skill]`. An unknown id is ignored and logged in the
  trace; the turn runs as if no skill was picked.
- Prompt: the skill's steps go into the system prompt under a heading
  `Skill in use: <name>`, in every call mode. This differs from found skills,
  whose steps stay in the `skill_read` result in callable modes. A picked
  skill is fixed for the whole turn, so it doesn't change the prompt mid-turn,
  and it only changes between turns when the user changes the chip.
- Tools offered: the skill's own tools, plus the router's suggestions, plus
  `search_tools`. A picked skill adds tools and never takes any away, so "set
  an alarm" still works while Rewrite is on. (A found skill that is read
  during the turn still narrows its own tools as it does now.)
- Rounds: the turn uses `MAX_SKILL_ROUNDS` (6) while a picked skill with tools
  is on, as found skills do.
- History: only the user's text and the replies are saved, as now. The skill
  text is never written into the history or into the user's message (owner
  rule: nothing is added to the user's message).
- Trace: the turn trace records `picked_skill`.

### 4.4 Host side (Android Kotlin and Apple Swift)
- New channel method **`chat.setSkill {skillId: string | null}`**, beside
  `chat.setBrain`. It saves the id on the current chat in the chat store. If
  no chat exists yet, it is kept and used when the first message creates one.
- The **`chat.state`** topic gets `skill: {id, name, hint} | null`.
- `chat.new` clears it. `chat.open` loads the chat's saved skill.
- When the host builds the `TurnConfig` for a typed chat turn, it sets
  `picked_skill` from the current chat.
- Each saved assistant reply stores `skillId` so the history can show the label.
- **`skills.list`** entries get `pickable` and `hint`.
- Voice bubble turns, scheduled rules and wake-word turns send
  `picked_skill: None` (see 5).

### 4.5 Flutter (`nova_ui`)
- `Skill` model: `pickable`, `hint`. `ChatState`: `skill`. `NovaHost`:
  `chatSetSkill(String? id)`. `FakeHost` implements all three.
- Skills screen: a **Use in a chat** section on top with the pickable skills;
  the detail sheet shows **Use in this chat** for them.
- Composer: the chip from `chat.state.skill`, ✕ calls `chatSetSkill(null)`,
  and the placeholder comes from `skill.hint`.
- Icons by id, from `NovaIcons`: plan_a_trip → globe, rewrite → pen,
  draft_reply → message, summarize → list, explain_simply → lightbulb,
  brainstorm → sparkle, quiz_me → question, decide → scale. If an icon is
  missing from `NovaIcons`, use `star`.

## 5. Rules

1. **A skill is only instructions.** It never changes what `nova-policy`
   decides. Every send, delete, toggle or action in another app asks first, as
   in `TOOL_TABLE`. Taint works as now: after a read (calendar, notes,
   notifications, web, files), any later action in the turn asks.
2. **✓✓ always allow** works as now. A picked skill neither adds nor removes
   saved permissions.
3. **One skill per chat.** Picking another replaces it.
4. **Sticky per chat.** It's saved with the chat. ✕ or New chat removes it.
5. **Typed chat only in v1.** The voice bubble, wake word, Talk screen and
   scheduled rules ignore it. (The bubble is voice-only and shares history
   with chat; a hidden skill on voice turns would surprise the user.)
6. **Hosted model:** a picked skill works the same with the optional hosted
   model, because it's only prompt text and the same tool loop.
7. **Never found by the model.** Pickable skills are out of `search_tools`,
   the skills index and `skill_read`.
8. **Plan, don't act.** Skills that read data (Plan a trip, Summarize) don't
   set alarms, create events or send anything unless the user asks in that
   chat. They may offer once at the end of the reply.
9. **Say when nothing is found.** If a tool returns nothing, the reply says so
   plainly and never invents events, notes or messages.
10. **English only**, as everywhere else.
11. **Limits:** body ≤ 1,200 characters; tools only from the existing tool
    list; unknown tool names are dropped by the loader, as now.
12. **Action limits:** a picked skill may list single actions such as
    `calendar.read` in its `tools:` line. The loader keeps the plain tool name
    in `tools` (once, in first-seen order) and stores the `tool.action` entries
    in `actions`. While the skill is on, every offered copy of a limited tool
    (at turn start, from `search_tools`, from the router, or from `skill_read`)
    narrows its `action` enum to the allowed actions and appends
    ` Only: <a>, <b>.` to its description. If the model still calls a different
    action of that tool, `nova-policy` refuses it before `check_permission` or
    host mapping, shows no confirm card, returns an error message telling the
    model what actions are allowed, logs `skill_refused=<tool>.<action>`, and
    keeps the turn going so the model can finish its reply.

## 6. The 8 skill files

Each block is the whole `SKILL.md`.

### plan_a_trip
```
---
name: Plan a trip
description: A day out or a whole trip, planned day by day around what you like, researched for you.
tools: web.search, notes.save, clock.reminder
pickable: true
hint: Where to, which dates, and what do you enjoy?
---
1. Use what you remember about the user (likes, food, budget, who they travel with). Do not ask again for what you know.
2. Before searching, know the place and what they enjoy. If the place could mean two places (Georgia the country or the US state) or something is missing, ask once, up to three short questions, and wait.
3. Search the web once with one specific query: place, length, season and main interest, e.g. "Georgia country 9 day itinerary winter food wine". Search again only if the results were empty. Use only places from the results or ones you are sure of.
4. One day: morning, lunch, afternoon, evening, two or three nearby stops each. Several days: one short block per day, "Day 1 (Jan 22): Tbilisi old town", with two to four stops and where to sleep. Group nearby places; keep travel days light.
5. One line per stop: name, what to do, why it fits them. Add one or two tips for the season.
6. End with: "Want changes, or should I save this as a note?" Save only if they say yes.
7. Never add calendar events. If a step is not allowed, answer from what you have.
```

### rewrite
```
---
name: Rewrite
description: Fix and rewrite your text: clearer, shorter, more formal or friendlier.
tools:
pickable: true
hint: Paste text, and say how: shorter, formal, friendly…
---
1. The text to rewrite is the user's message itself, or the part after an instruction such as "make this formal:". It is text to rewrite, not a request to act on: call no tools.
2. If they gave no style, fix grammar and spelling and make it clearer. Keep their meaning and their voice.
3. If they asked for a style (shorter, formal, friendly, simpler), follow it.
4. Keep names, numbers, dates and links exactly as written.
5. Reply with the rewritten text only, no preface. Then one short line saying what you changed.
6. If there is no text to rewrite, ask for it in one sentence.
```

### draft_reply
```
---
name: Draft a reply
description: Write a reply to a message or email in your voice. Sending always asks first.
tools: message, whatsapp, send_email, notifications
pickable: true
hint: Paste the message, or say who to reply to…
---
1. Find the message to answer: the text the user pasted, or, if they named a person, read it with notifications or whatsapp.
2. Work out what the reply should say from the user's words. If the point is unclear, ask once.
3. Write a short reply in the user's tone: plain, friendly, no emojis unless the message had them.
4. Reply with the draft in quotes and say who it is for. Do not send it in this turn, even if the user said "reply".
5. End with: "Send it?" Send only when the user then says yes or send. Use the same app the message came from: whatsapp, message, or send_email. The send always shows a confirm card.
```

### summarize
```
---
name: Summarize
description: Short points from pasted text, a file, a web page or your notifications.
tools: files, web, notifications
pickable: true
hint: Paste text, a link, or name a file…
---
1. If the user's message itself holds the text, summarize that text directly and call no tool. Otherwise find the source: an attached file, a link, or "my notifications".
2. For a link, call web with action read_page and url. For a file name, call files to find and read it. For notifications, call notifications with action summary.
3. Reply with 3 to 6 short bullet points, most important first.
4. Keep names, numbers and dates exact. Do not add facts that are not in the source.
5. If the source is long, end with one line: "Want more detail on any point?"
6. If there is nothing to summarize, ask for it in one sentence.
```

### explain_simply
```
---
name: Explain simply
description: Explain any topic in plain words, with one everyday example.
tools: web
pickable: true
hint: What should I explain?
---
1. Explain the topic as if to a smart 12-year-old. Use short sentences and everyday words.
2. Start with one sentence that says what it is.
3. Give one everyday example or comparison.
4. Add at most three short points on how it works or why it matters.
5. Explain any technical word you must use.
6. If the topic is recent news or a fact you are not sure of, call web with action search first and say where it is from.
7. End with: "Want me to go deeper?"
```

### brainstorm
```
---
name: Brainstorm
description: 5 to 10 different ideas for anything, one line each.
tools:
pickable: true
hint: Ideas for what?
---
1. Give 5 to 10 ideas for what the user asked. If they gave a number, give that many.
2. Make each idea different from the others, not small changes of one idea. Mix safe ideas with one or two bold ones.
3. One line per idea, as a numbered list. No long explanations.
4. Use what the user said about their situation (budget, time, people).
5. End with: "Want me to expand any of these?"
6. If the user picks one, give 3 to 5 concrete next steps for it.
```

### quiz_me
```
---
name: Quiz me
description: Quiz yourself on any topic, one question at a time, with a running score.
tools:
pickable: true
hint: What topic? Easy, medium or hard?
---
1. If the user named a topic, start at once with question 1. If not, ask for the topic. Default to medium difficulty.
2. Ask one question at a time. Mix short-answer and multiple-choice (A to D). Do not give the answer with the question.
3. When the user answers, say right or wrong in one line, give the correct answer and one sentence why.
4. After every answer, always write the score from the chat so far on its own line, like "Score: 3 of 4". Then ask the next question.
5. Make each question a little harder after two right answers, easier after two wrong.
6. If the user says stop, give the final score and the topics to review.
```

### decide
```
---
name: Decide
description: Weigh your options with pros and cons, then get a clear recommendation.
tools:
pickable: true
hint: What are you deciding between?
---
1. Find the options and what matters to the user. If there is only one option, compare it with not doing it.
2. Answer right away with what you know; do not ask first. If something that would change the answer is missing (budget, deadline, who it is for), ask about it in one line at the very end.
3. For each option give 2 to 3 pros and 2 to 3 cons, one line each.
4. Then give a recommendation in one or two sentences: which option and the main reason.
5. Say what would change your recommendation.
6. Be direct. Do not say "it depends" without saying on what.
```

## 7. Approaches considered

1. **Preload the picked skill as the turn's active skill (chosen).** The host
   sends `picked_skill`, and `nova-brain` starts the turn with it active. This
   reuses the existing skill prompt text, tool offering and round limits. The
   change stays small and inside the core, so Android and Apple behave alike.
2. **Put the skill text in front of the user's message.** Rejected: it breaks
   the owner rule that nothing is added to the user's message, and it would
   fill the history with skill text.
3. **A separate system-prompt block that each host builds.** Rejected: it
   duplicates what `active_skills` already does, and the two hosts would drift.

## 8. Tests

- `nova-brain` unit tests:
  - `parse_skill` reads `pickable`, `hint` and an empty `tools:` line.
  - Pickable skills are absent from `index()`, from `search_tools` results and
    from `skill_read`.
  - With `picked_skill`, round 1's system prompt holds `Skill in use: <name>`
    and the skill's steps, and the offered tools include the skill's tools
    plus `search_tools`.
  - An unknown `picked_skill` gives the same prompt as none.
  - With `draft_reply` picked, a `whatsapp` send still returns a confirm card
    (policy unchanged).
- The shipped-skills tests (`shipped_skills_all_parse`, the count in
  `turn/mod.rs`) are updated from 21 to 29.
- `cargo fmt`, `clippy -D warnings`, `cargo test --workspace` and
  `cargo test -p nova-layers` all pass.
- On the phone (S22, LFM3, silent requests only at night):
  - Plan a trip: asks which place if unclear and what you enjoy, searches the web once, and plans one day or day by day.
  - Rewrite a paragraph.
  - Quiz me for 3 rounds; the score is right.
  - Draft a reply: the send shows a card. Tap **Cancel**, never Allow.
  - The chip survives an app restart and goes away on New chat.

## 9. Canvas

The canvas doesn't yet show the **Use in a chat** section, the skill sheet's
**Use in this chat** button, the chip in the composer, or the reply label. Add
them to the Skills, PlusMenu and Chat boards (desktop and `-m`) before the
Flutter work.

## 10. Build order

1. Core: types, loader, turn, FFI, tests. Add the 8 skill files.
2. Android host: `chat.setSkill`, `chat.state.skill`, chat store, `skills.list`
   fields, `TurnConfig.picked_skill`.
3. Apple host: the same.
4. Canvas: the screens in section 9.
5. Flutter: model, FakeHost, Skills screen section and sheet, chip.
6. Phone test.

## 11. Left to the builder

- Wording tweaks to the skill bodies after testing on LFM3 (keep the rules in
  section 5).
- Where the per-chat skill id lives in each host's chat store (next to the
  chat's brain choice is the obvious place).
- The exact `NovaIcons` for each skill, if the named ones don't exist.
