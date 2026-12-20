# Brief for agy: chat and voice bubble on one turn loop (part 1 of 3)

Owner decision, 2026-12-20 (see `AGENTS.md`, owner decisions): the chat and the voice bubble are one assistant. Every request, typed or spoken, in the chat or in the bubble, goes through the same turn loop (`TurnEngine`), with the same history, the same tool cards and the same chat history on disk. The bubble is only a different face: voice in, speech out, a tick and a cross for cards.

Parts 2 (always-allow list in `nova-policy`) and 3 (✓✓ / ✓ / ✗ buttons, spoken yes everywhere) come later. Do not start them here.

## Today (what is wrong)

- The chat: `ChatViewModel.submitHome` → `runTurn` → `TurnEngine.run(history)` → `ToolCardQueue` for cards → `ChatPersistence` saves.
- The bubble: `BubbleController` → `ScreenCommandRunner`, a second runner with four routes: the regex parser `ScreenCommands`, calculator sums, `TurnEngine.run` with an **empty** history (only when a skill trigger matches), and `ScreenTask.run(inPlace = true)` for everything else. It has its own copy of the confirm logic (`handleToolRequest`, `handleLocalOutcome`), a 25 s approval timeout, and saves nothing.

## Goal

1. **One `ChatViewModel` for the whole app.** `AppGraph` creates it once and keeps it (not in any `ViewModelStore`, so its scope lives as long as the app). `MainActivity` uses that instance instead of `by viewModels { ChatViewModel.Factory }`. The bubble uses the same instance. Do not extract a new "session" class; move nothing out of the view model unless a step below needs it.
2. **The bubble submits through the chat.** A spoken bubble command calls the view model's `submitFromVoice(text)` path, with the turn source `TurnSource.BUBBLE` (add a parameter; today `PhoneBrain` turns `fromVoice` into `VOICE`). The turn goes into the chat that is open; with none open, a new chat starts, exactly like the first message on home. So bubble turns are saved and the next turn sees them as history.
3. **The bubble speaks and approves through the chat.** The voice controller attaches the chat view model as its `VoiceChatHost` (it already implements it); `BubbleController` stops implementing `VoiceChatHost` and keeps its own speech channels no more. The bubble's look comes from the active turn's card in the view model's state: a confirm card (`toolCard` on the running stream) → `BubbleLook.Approval`; running → `Working`; done or failed → `Done` / `Failed`. Tick → `onConfirm(turnId)`, cross → `onCancelCard(turnId)`, tap while working → stop that turn. Bubble turns always speak their reply (today's `currentSettings()` override: `voiceReply = true`).
4. **Screen work in the app in front goes through `use_app`.** The model gets one line of context for a bubble turn, "The app in front is <label>." (the smallest place: the turn's known context in `PhoneBrain`, only when the source is `BUBBLE`). When `use_app` names the app already in front, `ScreenTask` runs with `inPlace = true` and does not relaunch it. Risky taps keep going through the `screen_confirm` card, which the bubble now shows as its tick.
5. **Policy, in `nova-policy` only.** The 2026-12-17 rule still holds: in the bubble, the spoken command is the permission for ordinary taps, typing and scrolling in the app in front. So `decide("use_app", ctx)` with `source = Bubble` and an untainted turn returns `Run`; every other source and every tainted turn are unchanged. Add Rust tests for both cases. Nothing in Kotlin decides whether something asks.
6. **Delete the second runner.** Remove `ScreenCommandRunner.kt`, `ScreenCommands.kt`, `ScreenCommandsTest.kt`, the outlines and "which one?" choices, the sum keys, `APPROVAL_TIMEOUT_MS`, and the bubble's copies of the confirm logic. `BubbleController` keeps only: attach and detach voice, mic permission check, the bubble's look, tap, stop. Update `BubbleControllerTest` to the new shape, and `docs/features/27-voice-bubble.md` (Approaches, Behaviour, Safety) to say the bubble uses the chat's turn loop.

## Known cost (owner accepted)

"Scroll down" and "tap Subscribe" no longer run instantly from code; they wait for the phone model, a few seconds each. Do not add a fast path back.

## Rules

- `NovaColors`, `NovaType`, `NovaGlow`, `GlassIcons`; no new dependencies.
- Rust: `cargo fmt`, `cargo clippy -D warnings`, `cargo test` pass. Android: the app builds and existing unit tests pass.
- Never print or commit `.env`, keys, model files, `*.aar`, `.avm.json`.

## Done when (Claude checks on the S22 Ultra)

1. Open YouTube, tap the bubble, say "scroll down": it scrolls; then open NovaAgent: the chat shows "scroll down" and the reply.
2. In the bubble say "set a timer for 2 minutes", then "make it 5 minutes": the second turn understands "it".
3. In the bubble say "send hi to <test contact> on WhatsApp": the bubble shows the tick; tap the cross. The chat shows the same card, cancelled.
4. Typed in the chat, the same three requests behave the same way.
