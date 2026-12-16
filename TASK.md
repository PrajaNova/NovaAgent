# Draco Launcher: handoff and next tasks (written 2026-12-15 ~18:45 SGT)

All background builders and reviewers are **stopped**; nothing is running. Work from this file in a new chat.

## 0. Read first
- **Owner rules.** Never tap Allow, Always or "Do it" on the phone during automated tests; tap Deny or Cancel only. Don't change the default home app or device settings, don't uninstall apps, and don't type credentials. Only one builder may use the phone (adb `R5CW41X50ZT`, Galaxy S22 Ultra) at a time, and tell the owner before and after.
- **Never git add** `.avm.json`, `.avm.json.lock`, `*.aar` or model files.
- **Process.** Each task goes build (TDD), then review, then fix, then re-review. Ledgers are in `.superpowers/sdd/<plan>/progress.md`.
- **Builders**
  - agy: `.superpowers/sdd/2026-12-15-stage2-phase3-voice/agy-implement.sh TASK PROMPT_FILE` (runs in the `Android-Launcher-agy` worktree; full auto, chosen by the owner). Note: agy **review** in `--mode plan` cannot read files when headless, so use Claude for reviews.
  - Second Claude account (plain `claude`, not `CLAUDE_CONFIG_DIR`): `.superpowers/sdd/phone-brain/claude2-implement.sh TASK PROMPT_FILE WORKTREE`. It runs headless with a limited `--allowedTools` set. For read-only reviews, use `--allowedTools Read Glob Grep`.
- **Specs and plans:** `docs/superpowers/specs/` and `docs/superpowers/plans/`. The plans that matter now are `2026-12-15-stage2-phase3-voice.md` and `2026-12-15-phone-brain.md`.

## 1. Where everything is
| Worktree (sibling dirs of `Android-Launcher`) | Branch | HEAD | State |
|---|---|---|---|
| `Android-Launcher` (main) | `agent-launcher-stage1` | f0cdd59 | **Another chat is working here.** Voice is merged in (d5b0ac1), plus a timing-logs commit, plus **uncommitted voice/settings WIP**. Don't overwrite it. Check with its owner first. |
| `Android-Launcher-agy` | `phase3-agy` | ede1539 | Voice Phase 3, Tasks 1–6 done and approved. Already merged into main. |
| `Android-Launcher-brain` | `phone-brain` | 303c249 | Phone brain Tasks 2–5 done and approved (the tools branch is merged in at d8c6ca0). |
| `Android-Launcher-bset` | `phone-brain-settings` | ee20958 | Phone brain Task 6 (settings): **built, NOT yet reviewed.** Contains everything in `phone-brain`. |
| `Android-Launcher-int` | `integration` | ee20958 | Created for the final merge; a merge was attempted and aborted, so it's clean. Free to use or delete. |
| `Android-Launcher-tools` | `phone-brain-tools` | be46452 | Merged into `phone-brain`. Can be removed. |
| `Android-Launcher-qtest` | `qwen-test` | 4d4bcfd | Old early-test build, currently installed on the phone. Can be removed. |
| `Android-Launcher-bench` | `llm-bench` | 3310508 | Throwaway speed-test module. Keep for reference or remove. |

**On the phone right now:**
- The `qwen-test` build is installed, the Qwen model is copied into the app's private files, and the brain is set to **Phone**.
- The Termux relay script on the phone is **not yet updated** with the latest `termux/draco_relay.py` (default_cwd change).

## 2. What's done (approved)
- **Fewer permission prompts.** Safe pipes, scoped reads, the secret/system path block, known shell-request keys and the grep flag allow-list are on main (up to 25707ca) and were installed on the phone earlier.
- **Voice (Phase 3) Tasks 1–6:** model manager, mic and VAD, Whisper STT with live words, Kokoro TTS with Android system TTS for Hindi, the voice controller with safe spoken confirm, and the voice UI, settings and **Talk mode** (long-press the mic).
- **Phone brain Tasks 1–5:**
  - The speed test picked **Qwen3 1.7B on LiteRT-LM GPU** (about 0.6 s first token, 26 tok/s).
  - LocalLlm, ModelSlot and the router.
  - **English-only** replies.
  - Tool calling with per-request tool subsets, a taint rule and a result sanitizer.
  - Native tools: find_files, read_file (with PDF bounds), device_info (no SSID) and toggle (via Shizuku, always confirmed).

## 3. Owner decisions (binding)
- **Phone brain:** Qwen3 1.7B only, on one engine (LiteRT-LM). Gemma and llama.cpp are dropped. Replies in **English only**.
- **Agents:** agy stays as an optional "Cloud agent". Existing AGY users keep it.
- **Qwen's harmless actions run without a card:** alarm, timer, open app, note and flashlight. The reviewer noted that remind, add_event, media and open_settings are also silent; confirm that with the owner.
- **Qwen actions that always need a tap:** call, message, delete_note and toggle. web_search and navigate also need a tap when Qwen calls them. After a turn has read file or notes output, every later action in that turn needs a tap.
- **Voice:**
  - Hindi TTS uses Android's built-in voice, offline only.
  - Piper is removed.
  - Talk mode is the seamless, interruptible conversation mode.
- **No Wi-Fi SSID** (no location permission).
- **Wake-lock** only while agy is replying. `list_notes` runs silently.

## 4. Next tasks, in order

### T1. Review Phone brain Task 6 (settings)
- **Diff:** `.superpowers/sdd/phone-brain/review-6.diff` (303c249..ee20958).
- **Inputs:** the prompt is `review-6-agy-prompt.md` (it includes the instructions, report and diff). The builder report is `task-6-report.md`.
- **Builder's concerns:**
  - Scroll-to-section only works because the section is first.
  - ModelManager is now created at app start.
  - The settings action scope has no exception handler.
- **Then:** fix any findings (builder: the second Claude account in `Android-Launcher-bset`) and re-review.

### T2. Carry-over fixes before the final build (small)
Phone brain items, from the Task 4 re-review:
1. Carry taint across turns. Keep a bounded set of hashes of the text shown in tainted turns, and treat history containing one as tainted.
2. Sanitise the replayed model call bodies and the history text with the same markup replace.
3. Cap `fallbackText` (raw tool output shown on an empty reply) at about 600 chars.
4. Add a 60 s backstop after a Confirm tap is accepted (`runTool` waits with no timeout today).
5. Set `voiceConfirmable = false` explicitly on `requireConfirm` / phone-brain tool cards, rather than relying on the `!cancelPrimary` default.

Voice item:

6. Raise the 60 s Thinking timeout in VoiceController to 120 s, and keep `pendingVoiceTurnId` so a slow agy reply is still spoken.

### T3. Integrate everything into one branch
- Start from the **current main** (`agent-launcher-stage1`, which already has voice and permissions), after the other chat commits or stashes its WIP. Merge `phone-brain-settings` (ee20958, or its fixed head) into it.
- **Conflicts expected** (seen in a trial merge of voice into phone-brain-settings): `AppGraph.kt`, `HomeScreen.kt`, `HomeViewModel.kt`, `voice/models/ModelManager.kt`, `HomeViewModelAgentTest.kt`.
- **Resolution rules:**
  - Both sides use the **same card guard design** (`shownAtMs` on Confirm, ChooseContact and NeedsPermission; `stampShown`; restamp in `onResumed`; `rememberTapArmed(card, card.shownAtMs)`). Keep one copy of it.
  - Keep the voice-side `voiceConfirmable` and `visibleVoiceCard`.
  - Keep the brain-side `requireConfirm`, `accepted` and the taint rule.
  - ModelManager: keep both the voice catalog and the `LLM_QWEN3_1_7B` single-file entry.
  - The Brain enum is `{PHONE, AGY}`. Any voice-side code that uses `Brain.AUTO` or `Brain.ON_DEVICE` must switch to PHONE.
- **Verify:** `./gradlew :app:testDebugUnitTest :app:assembleDebug`, checking the exit code directly. `DracoMcpServerTest.bindsLoopbackOnly` is a known environmental flake; rerun it alone if it fails.
- **Then:** do a whole-branch review with Claude opus.

### T4. On-phone test (voice Task 7 + Phone brain Task 7)
- **Build and install:**
  - Install the integrated debug APK.
  - Update the Termux relay: copy `termux/draco_relay.py` to `~/.local/bin/draco-relay`, then run `termux-fix-shebang`.
  - The Qwen model can be copied with `adb push` from the Mac at `/private/tmp/claude-501/-Users-dracorunner-persnoal-DracoRunner-Android-Launcher/2dbb1b99-ab4e-4766-b84e-76f93486492f/scratchpad/llm/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm` (SHA-256 `2a72330b…5de8`). Install it with `run-as dev.draco.launcher` into `files/voice/llm_qwen3_1_7b/`, adding a `.verified` file that contains the SHA. Better still, test the real download from the new Settings page.
- **Voice checks:** downloading the voice models from Settings; tap-to-ask; Talk mode (long-press); interrupting by voice and by tap; whether AEC works (do quick spoken confirms work?); "stop" / "bye" ending a session; Hindi TTS voice; background audio ducking.
- **Phone brain checks** (read the DracoTiming log):
  - "what's the capital of France"
  - "set a timer for 1 minute" (local parser)
  - "find my latest PDF" (find_files)
  - "what's my battery" (device_info)
  - "turn off wifi": the Confirm card must appear; **tap Cancel only**
  - a read_file followed by an action: the card must appear because of the taint rule
- **Measure:** real chars per token with `Conversation.getTokenCount()`; RAM with Qwen loaded (about 2.9 GB in the early test); thermal state.
- **Earlier early-test results:** cold first token 13.1 s, warm 1.1–1.7 s. English answers were good, Hindi answers were wrong (hence English-only).

### T5. Wrap up
- Merge the integrated branch into `agent-launcher-stage1`.
- Clean up the extra worktrees (`tools`, `qtest`, `int`, optionally `bench`, `brain`, `bset`).
- Update the ledgers.

### Later
- **Phase 4:** Claude Code as a brain, via proot Ubuntu ACP.
- **Phase 5:** speed (warm first token under 1 s; trim the history and prompt; maybe a 4096 context after measuring RAM), and a release build with R8 rules verified for LiteRT-LM, PdfBox and Shizuku.

**Deferred minors** are listed in each ledger. Examples:
- PDF load timing
- English-only keyword intents
- the audio-focus gap between sentences
- the 10 s permission freshness window
