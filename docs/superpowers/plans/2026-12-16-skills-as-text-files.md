# Skills as Text Files Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Draco reads short Markdown skills from app assets on demand: the model sees a one-line index, calls `skill_read(id)`, and the skill's declared tools become available for the rest of the turn.

**Architecture:** `SkillCatalog` (parse + hold skills) -> `Prompts.system` prints the index -> `skill_read` core tool returns a body -> `PhoneBrain` adds the skill's declared tools to the offered list and refuses calls outside `skill.tools + skill_read` while a skill is active. Confirm cards and the taint rule are untouched.

**Tech Stack:** Kotlin, Android assets, JUnit4 + kotlinx-coroutines-test (existing `FakeLlm` / `PhoneBrainToolsTest` style).

**Spec:** `docs/superpowers/specs/2026-12-16-skills-as-text-files-design.md` (read its "Mika's skills" section too). Mika originals: `docs/reference/mika-skills/` (read-only).

## Global Constraints
- English only for anything the model or user sees.
- Context window 2,048 tokens: index line ~15 tokens, skill body 100-300 tokens (<= 1,200 chars; `SkillCatalog` rejects longer, logged).
- One tool per file in `agent/tools/`, added to `ALL_TOOLS` (end of the list: new tools go last).
- Front matter keys exactly: `name`, `description` (one line), `tools` (comma-separated tool names). No `triggers`, no `model`.
- Skill id = its folder name, `[a-z0-9_]+`.
- Malformed skill: skipped and logged, never a crash.
- Mika's files are Apache-2.0: ported skills end with `Adapted from Mika (wangzan101/Mika, Apache-2.0).`

## Review Focus
- A skill declares a tool name that doesn't exist: skipped at load (logged), not offered.
- The model calls `skill_read` twice, or with an unknown id: second read replaces the active skill; unknown id returns an error listing valid ids.
- Offered tools + index + skill body overflow the window: declared tools are added only while `fits()` holds; the body is capped; the turn still answers.
- A skill's text tells the model to call a tool outside its list (prompt injection from a user skill later): refused with an error result, not run.
- No skills in assets: no index line, no `skill_read` offered, nothing else changes.

---

### Task 1: SkillCatalog (parse, validate, hold)

**Files:**
- Create: `app/src/main/java/dev/draco/launcher/skills/SkillCatalog.kt`
- Test: `app/src/test/java/dev/draco/launcher/skills/SkillCatalogTest.kt`

**Interfaces:**
- Produces:
  - `data class Skill(val id: String, val name: String, val description: String, val tools: List<String>, val body: String)`
  - `class SkillCatalog(val skills: List<Skill>)` with `fun get(id: String): Skill?`, `val ids: List<String>`, `fun index(): String` (lines `"- <id>: <description>"`, empty string when no skills).
  - `fun parseSkill(id: String, text: String, knownTools: Set<String>): Skill?` (null if malformed, body > 1,200 chars, id invalid, or empty description; unknown tool names are dropped from `tools`).
  - `fun SkillCatalog.Companion.fromAssets(assets: AssetManager, knownTools: Set<String>, log: (String) -> Unit): SkillCatalog` reads `skills/<id>/SKILL.md`; `val EMPTY = SkillCatalog(emptyList())`.
  - Front matter is `---` / `key: value` lines / `---`, then the body (trimmed).

- [ ] **Step 1: Write failing tests** in `SkillCatalogTest`: `parsesFrontMatterAndBody` (tools "find_files, open_file" -> `[find_files, open_file]`, body trimmed); `unknownToolIsDropped`; `missingDescriptionIsNull`; `bodyOver1200CharsIsNull`; `badIdIsNull` (`"Bad Id"`); `indexListsOneLinePerSkill` (`"- find_my_file: Find a file."`); `emptyCatalogIndexIsEmpty`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*SkillCatalogTest'` -> FAIL (unresolved).
- [ ] **Step 3: Implement** the signatures above; `fromAssets` lists `skills/`, skips folders without `SKILL.md`, calls `log` for each skipped one. Plain string parsing, no YAML library.
- [ ] **Step 4: Run** the same command -> PASS.
- [ ] **Step 5: Commit** `git add app/src/main/java/dev/draco/launcher/skills app/src/test/java/dev/draco/launcher/skills && git commit -m "SkillCatalog: parse skills from assets"`

### Task 2: skill_read tool

**Files:**
- Create: `app/src/main/java/dev/draco/launcher/agent/tools/SkillRead.kt`
- Modify: `agent/tools/AgentTool.kt` (add `val skills: SkillCatalog = SkillCatalog.EMPTY` as the LAST `ToolEnv` parameter), `agent/exec/ToolExecutor.kt` (new constructor param `skills: SkillCatalog = SkillCatalog.EMPTY`, passed as last arg to `ToolEnv`), `agent/tools/AllTools.kt` (append `SkillRead`).
- Test: `app/src/test/java/dev/draco/launcher/agent/tools/SkillReadTest.kt` (copy the env-building helper of the nearest existing tool test in that folder)

**Interfaces:**
- Consumes: `SkillCatalog.get`, `ids`.
- Produces: `object SkillRead : AgentTool`, spec `ToolSpec("skill_read", "Read the steps of a skill from the skills list.", listOf(str("id", "Skill id from the list")))`, `core = true`. Result text = the body. Unknown id -> `PreparedStep.Ready` whose run returns `"No skill '<id>'. Skills: <ids joined by ', '>"`. Not confirm.

- [ ] **Step 1: Failing tests:** `returnsTheBodyForAKnownId`; `unknownIdListsValidIds`.
- [ ] **Step 2: Run** `--tests '*SkillReadTest'` -> FAIL.
- [ ] **Step 3: Implement** `SkillRead`, the two wiring edits and the `ALL_TOOLS` append.
- [ ] **Step 4: Run** `--tests '*SkillReadTest' --tests '*ToolRegistryTest'` -> PASS (check `ToolRegistryTest` doesn't assert a fixed tool count; update it if it does).
- [ ] **Step 5: Commit** `git commit -am "skill_read tool"` plus new files by path.

### Task 3: Index in the system prompt (only when skills exist)

**Files:**
- Modify: `brain/Prompts.kt`, `brain/PhoneBrain.kt` (constructor param `skills: SkillCatalog = SkillCatalog.EMPTY`; pass it to `Prompts.system` in both `offeredTools().fits()` and the turn's `system`), `brain/Prompts.toolsFor` (drop `skill_read` from the offered list when `skills.skills.isEmpty()`: add a `skills` parameter).
- Test: `brain/PromptsTest.kt`, `brain/PhoneBrainToolsTest.kt`

**Interfaces:**
- Produces: `Prompts.system(now: LocalDateTime, tools: List<ToolSpec> = emptyList(), skills: SkillCatalog = SkillCatalog.EMPTY): String`; when `skills.skills` is non-empty and `tools` contains `skill_read`, append `"\nSkills (call skill_read with the id when one fits the task):\n" + skills.index()`.

- [ ] **Step 1: Failing tests:** `PromptsTest.indexAppearsWhenSkillsExist`; `noIndexWhenNoSkills`; `PhoneBrainToolsTest.skillReadIsNotOfferedWithoutSkills` (request tools lack `skill_read` for an empty catalog).
- [ ] **Step 2: Run** `--tests '*PromptsTest' --tests '*PhoneBrainToolsTest'` -> FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** same -> PASS.
- [ ] **Step 5: Commit** `"Skill index in the system prompt"`.

### Task 4: Declared tools join the turn; allow-list enforced

**Files:**
- Modify: `brain/PhoneBrain.kt`
- Test: `brain/PhoneBrainToolsTest.kt`

**Interfaces:**
- Consumes: `Skill.tools`, `SkillCatalog.get`.
- Behavior (inside `run`): make `offered` a `var`. After a `skill_read` call whose result is not an error and whose id is in the catalog: set `activeSkill`; add the specs (from `registry.spec`) of `skill.tools` not already offered, one at a time, only while the same `fits()` check used by `offeredTools` still passes (extract that check into a shared private function taking the spec list). `request()` must read the current `offered` and the system prompt must be rebuilt with it. While `activeSkill != null`, a call whose tool is not in `activeSkill.tools + "skill_read"` is not run and returns `"Error: <tool> is not part of skill <id>"` (counts as the one allowed refusal, like an invalid call).

- [ ] **Step 1: Failing tests** (use the existing `llm(...)`/`call(...)` helpers and a catalog of one skill `find_my_file` with `tools = [device_info]`, built in the test): `skillReadAddsDeclaredToolsToTheNextRequest` (second `LlmRequest.tools` contains `device_info`, first did not); `callOutsideTheActiveSkillIsRefusedAndNotRun` (`toggle` after reading the skill -> no `ToolRequest` event for `toggle`, error fed back); `secondSkillReadReplacesTheActiveSkill`; `declaredToolsAreSkippedWhenTheyDoNotFit` (tiny `contextTokens`: no crash, turn ends with a reply).
- [ ] **Step 2: Run** `--tests '*PhoneBrainToolsTest'` -> FAIL.
- [ ] **Step 3: Implement** as described; keep `READ_ONLY_TOOLS`/taint logic as is and add `"skill_read"` to `READ_ONLY_TOOLS`.
- [ ] **Step 4: Run** `--tests '*PhoneBrain*'` -> PASS (all existing tests still pass).
- [ ] **Step 5: Commit** `"Skill tools join the turn; calls outside the skill are refused"`.

### Task 5: Load from assets and wire the app

**Files:**
- Modify: wherever `PhoneBrain(` and `ToolExecutor(` are constructed in non-test code (find with `grep -rn "PhoneBrain(\|ToolExecutor(" app/src/main`): build one `SkillCatalog.fromAssets(context.assets, ALL_TOOLS.map { it.spec.name }.toSet(), ::logSkill)` and pass it to both. `logSkill` goes to the debug trace/Log used by the existing `trace` param.
- Test: `app/src/test/.../skills/SkillCatalogTest.kt` add `shippedSkillsAllParse` reading `app/src/main/assets/skills/*/SKILL.md` from disk with `knownTools = ALL_TOOLS names` and asserting every folder yields a skill (guards Task 6).

- [ ] **Step 1:** write `shippedSkillsAllParse`; run -> FAIL (no assets yet; passes vacuously only if the folder exists, so it must assert `folders.isNotEmpty()`).
- [ ] **Step 2-3:** implement the wiring (assets are filled in Task 6; create the folder there).
- [ ] **Step 4:** `./gradlew :app:assembleDebug` -> BUILD SUCCESSFUL.
- [ ] **Step 5: Commit** `"Load skills from assets"`.

### Task 6: Ship the skills (3 first + 4 ported from Mika)

**Files:**
- Create under `app/src/main/assets/skills/<id>/SKILL.md`: `morning_briefing`, `bedtime`, `find_my_file`, `messaging`, `research`, `documents`, `summarize_content`.
- Modify: `docs/features/04-skills-as-text-files.md` (status line: done; list shipped skills).

**Interfaces:** per skill, `tools` and one-line `description`:
- `morning_briefing`: tools `device_info, list_notes, read_notifications, compare_routes`; today's date comes from the system prompt.
- `bedtime`: `set_alarm, toggle, device_info, list_notes`.
- `find_my_file`: `find_files, open_file`; step text uses `showing` for "what's in the picture" (see `Prompts.fileHints`).
- `messaging`: `message, send_email, read_notifications, reply_notification, read_screen`; port from `docs/reference/mika-skills/messaging/SKILL.md` (read -> find the right person -> draft -> confirm before send; the send tools already show confirm cards).
- `research`: `web_search, navigate, compare_routes`; from `info-research`: ask once if the subject is ambiguous, prefer the original source, say where and when each fact is from.
- `documents`: `find_files, read_file, open_file`; from `documents`: where to look, read by page, quote with page, say plainly when a PDF is a scan.
- `summarize_content`: `find_files, read_file`; from `content-transcribe`: ask which output (summary, chapters, quotes) when unclear, default 5-10 sentences, read long text in parts.
- Each body: numbered steps, <= 1,200 chars, English, imperative; ported ones end with the Mika attribution line. Check each tool name against `ALL_TOOLS`; `tools` must list only existing names.

- [ ] **Step 1:** write the seven files.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*SkillCatalogTest'` -> PASS (`shippedSkillsAllParse` now sees seven; add an assertion `skills.size == 7`).
- [ ] **Step 3: Run** the full suite `./gradlew :app:testDebugUnitTest` -> BUILD SUCCESSFUL, then `./gradlew :app:assembleDebug`.
- [ ] **Step 4: Commit** `git add app/src/main/assets/skills docs && git commit -m "Ship first skills; port four from Mika"`. Also commit `docs/reference/mika-skills`, the spec amendment and this plan if not yet committed.

### Task 7: Phone check

- [ ] Install the debug build on the S22 Ultra; ask "where is my latest screenshot" and "summarize my notes"; confirm in the trace (`trace` output) that `skill_read` is called, the skill's tools appear in the next request, and the answer arrives. Report what the model actually did, including misses.
