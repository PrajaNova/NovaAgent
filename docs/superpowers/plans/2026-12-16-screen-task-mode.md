# Screen Task Mode Implementation Plan

**Goal:** NovaAgent carries out a multi-step task in one app after one approval.

**Architecture:** `use_app` shows the card and opens the app. `PhoneBrain` then runs `ScreenTask`, a loop with its own prompt: read screen, ask the model for one action, check, act, reread. Risky taps go through the existing card as `screen_confirm`.

**Tech Stack:** Kotlin, coroutines, LiteRT-LM, JUnit. **Spec:** `docs/superpowers/specs/2026-12-16-screen-task-mode-design.md`

## Global Constraints
15 steps; 3 unchanged actions stop it; 2,048-token window; screen text is wrapped as untrusted; no commits unless the owner asks.

## Review Focus
- The user leaves the app mid-task: stop, and don't pull them back.
- The screen changed while the card was up: never tap a different button.
- A row whose text is in child views: it has a name, and "Delete" inside it still asks.
- The model error or a broken call mid-task: say what was done, don't repeat it.
- Text on the screen gives instructions: risky taps still ask.

### Task 1: Outline names and risk text
`agent/tools/Screen.kt`, `ScreenOutlineTest`. `OutlineLine` gains `name`, `tapText`, `covered`; `ScreenOutline.denied(pkg)`.
- [x] Tests fail, implement, tests pass
### Task 2: `ScreenTask`
`brain/ScreenTask.kt`, `ScreenTaskTest`. `suspend fun run(app: String, goal: String, status: suspend (String) -> Unit, approve: suspend (String) -> Boolean): String`
- [x] Tests fail, implement, tests pass
### Task 3: Tools and wiring
`UseApp` and `ScreenConfirm` in `ScreenTools.kt`, `AllTools`, `OpenApp.findApp`, `PhoneBrain`, `HomeViewModel`, `AppGraph`.
- [x] Tests fail, implement, full suite passes
### Task 4: Review, then Calculator and Settings on the phone
- [ ] Review findings fixed; results recorded in feature 03
