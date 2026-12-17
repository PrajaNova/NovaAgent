# On-device voice quality: natural speech, cleaner mic, tweakable in Settings

Date: 2026-12-16
Status: approved design (owner said "go ahead and implement voice improvement first, plus a settings page to tweak the voice")

## Intent and why

The owner finds the voice assistant unpleasant to use on the Galaxy S22 Ultra, in the owner's
words: the spoken voice is "not human", runs together with "no pauses"; replies feel cut off
and "break the flow"; you "cannot speak a long sentence" because it stops mid-utterance;
barge-in (interrupting) is unreliable; and there is "a lot of noise" that apps like GPT/Gemini
do not have.

The owner initially asked to replace the whole voice system with Mika's. That was rejected
(see Approaches): Mika's voice is welded to Mika's own brain, settings and Chinese cloud
vendors, and NovaAgent already runs the *same* on-device engine as Mika's offline path
(sherpa-onnx + Whisper + Silero + Kokoro). NovaAgent's on-device neural TTS (Kokoro) is in fact
better than Mika's offline TTS (Android system voice). The owner also confirmed the project
stays **fully on-device / no cloud** (consistent with the standing Qwen-only, phone-only,
no-cloud decision). Truly GPT/Gemini-human timbre needs cloud TTS and is explicitly out.

So this work makes the **existing on-device pipeline** sound and feel markedly better by tuning
and hardening it, and exposes the main levers in Settings so the owner can tune to taste.

## Goals

1. **Speech breathes.** Audible, natural pauses between sentences; whole replies are spoken
   rather than chopped to two sentences.
2. **Natural turn-taking when listening.** A mid-sentence pause does not end the turn; long
   sentences are not truncated.
3. **Cleaner input.** Background noise is suppressed during normal listening, not only during
   barge-in.
4. **Tweakable.** A Settings → Voice section lets the owner choose the voice, hear it before
   committing (preview), set speed, set pacing (pause length), and toggle noise reduction.

## Non-goals / anti-goals

- **Not** cloud TTS or cloud STT. Nothing new leaves the phone. (A later, separate pass may add
  an optional Google/OS recognizer for listening — explicitly deferred, not in this work.)
- **Not** a new TTS or STT engine; Kokoro / Whisper / Silero / sherpa-onnx stay.
- **Not** matching GPT/Gemini human timbre — impossible fully on-device today; saying otherwise
  would be the failure mode.
- **Not** removing or rewriting `VoiceController`'s session/Talk-mode state machine; only its
  tuning constants and the mic/detector/player it wires up change.
- Must not regress Hindi speech (system-TTS path) or the spoken-confirmation safety gate.

## Constraints

- English-only product; Kokoro `kokoro-int8-multi-lang-v1_0`, 28 English voices already mapped
  in `KokoroVoices` (`ui/home/VoiceSettings.kt`).
- Repo process: TDD (test-first), then review, then fix. New/changed behavior needs unit tests.
  Existing voice tests under `app/src/test/.../voice` must keep passing.
- Phone rules (TASK.md): only one builder on the phone (adb `R5CW41X50ZT`) at a time; tell the
  owner before/after; during tests never tap Allow/Always, only Deny/Cancel; don't change the
  default home app or device settings.
- Settings plumbing already exists: `voiceSpeakerId: Int`, `voiceSpeed: Float` (0.8–1.3),
  `voiceReply`, `voiceAlwaysSpeak`, `voiceHandsFree`, `voiceHindi` in `LauncherSettings` /
  `SettingsRepository`; Kokoro voice+speed already flow to `KokoroTts` via
  `VoiceController.kokoroFactory`.

## Approaches considered

1. **Rip-and-replace with Mika's voice stack.** Rejected: ~150 files coupled to Mika's brain,
   settings, `InCallService` and cloud vendors (Volc/Doubao, Bailian, FunAsr, OpenAI Realtime);
   not liftable; its offline TTS is worse than NovaAgent's Kokoro.
2. **Add a cloud voice (OpenAI/Gemini/ElevenLabs) for human timbre.** Rejected by the owner —
   breaks the phone-only/no-cloud rule; costs money; sends reply text off device.
3. **Tune and harden the existing on-device pipeline, expose levers in Settings.** Chosen.
   Everything the owner complained about maps to specific untuned constants or missing audio
   effects in code we already own; low risk, no new dependencies, fully offline.

## What was decided (the how)

Four areas. Where a value becomes owner-tunable it is stored in `LauncherSettings` and read
by `VoiceController`; otherwise it is a tuned constant.

### A. Speech breathes and plays in full
- **Inter-sentence pause.** `SpeechPlayer` currently streams synthesized sentences back-to-back
  with no gap. Add a short silence between sentences (default ~250 ms) by emitting a silent PCM
  chunk at the sentence boundary in the synth→audio path. Pause length is owner-tunable
  ("Pacing"): map a small set (Tight / Natural / Relaxed) to gap ms. Keep it out of the
  time/really-sent accounting so it cannot be mistaken for speech by the level meter.
- **Stop chopping replies.** Raise the normal (tap) caps `SINGLE_MAX_SENTENCES` (2 → 4) and
  `SINGLE_MAX_SECONDS` (20 → 30) in `VoiceController`; keep Talk mode generous
  (`TALK_MAX_SENTENCES` 6, `TALK_MAX_SECONDS` 45, or raise if testing shows replies still cut).
  Builder picks exact numbers from phone testing; the "more on screen" path stays as the safety
  valve for genuinely long replies.

### B. Natural listening (endpointing)
- `VoiceController` builds `SpeechDetector(vad)` on defaults at both capture sites (~L629,
  ~L1287): `endSilenceMs = 700`, `maxUtteranceMs = 15000`. Pass tuned values: end-of-speech
  silence ~1200–1400 ms (a normal pause no longer ends the turn) and max utterance ~30000 ms
  (long sentences survive). Expose end-silence as an owner "Listening sensitivity"
  (Quick / Normal / Patient → ms) since preference varies; keep max-utterance a constant.
- Leave Silero threshold (0.5) and `SpeechDetector` onset/pre-roll logic unchanged unless phone
  testing shows a clear need.

### C. Cleaner mic (less noise)
- `MicCapture` only attaches `AcousticEchoCanceler`, and only when `echoCancel` is true — which
  `VoiceController.shouldUseEchoCancel()` makes true **only while TTS is playing** (barge-in).
  So normal listening has no noise handling. Add, independent of echo-cancel:
  `NoiseSuppressor` and `AutomaticGainControl` (both `android.media.audiofx`, create on the
  `AudioRecord` session id, same guarded pattern as the existing AEC: check `isAvailable()`,
  enable, verify, release on teardown; never fail capture if unavailable).
- Add a "Reduce background noise" toggle (default **on**) controlling NS+AGC. Echo-cancel stays
  driven by `shouldUseEchoCancel()` (it also helps barge-in reliability indirectly, by keeping
  the assistant's own voice out of the mic during the barge window).
- Expose `aecActive`-style state is already present; add equivalent plumbing only if needed for
  the toggle. The audio source stays `VOICE_RECOGNITION` for normal listening and
  `VOICE_COMMUNICATION` during the echo-cancel window, as today.

### D. Settings → Voice, richer
Extend the existing Voice section in `ui/home/SettingsScreen.kt` (keep the voice chips + speed
slider already there):
- **Preview / "Hear it".** A button that synthesizes a fixed sample sentence through the current
  Kokoro voice + speed + pacing and plays it, so the owner can audition without triggering a
  real reply. Reuse `SpeechPlayer`/engine via `VoiceController` (a new `previewVoice()` suspend
  entry) rather than building a second audio path.
- **Pacing** control (Tight / Natural / Relaxed) → inter-sentence gap (area A).
- **Listening sensitivity** control (Quick / Normal / Patient) → end-silence ms (area B).
- **Reduce background noise** toggle (area C).
- Keep Hindi, Always-speak, hands-free toggles untouched.

New settings fields (names indicative; builder finalizes): `voicePacing` (enum/int ms),
`voiceListenSensitivity` (enum/int ms), `voiceNoiseReduction` (bool, default true). Add to
`LauncherSettings`, `SettingsRepository` (keys + defaults + setters, with coercion), mirror the
existing style.

## Left to the builder

- Exact tuned numbers (sentence/second caps, pause ms per pacing level, end-silence ms per
  sensitivity level, max-utterance ms), chosen from on-phone testing against the owner's
  complaints.
- The sample sentence used by Preview.
- Whether pacing/sensitivity are 3-way presets or continuous sliders (presets preferred for
  clarity; builder may choose sliders if they fit the existing UI better).
- Test seams: inter-sentence pause and NS/AGC must be unit-testable the way AEC already is
  (factory/`isAvailable` injection in `MicCapture`; a silence-gap assertion in `SpeechPlayer`
  via its existing `Channel`/dispatcher seams).
- TDD order suggestion: (1) SpeechPlayer inter-sentence pause, (2) caps, (3) SpeechDetector
  tuning params threaded from settings, (4) MicCapture NS+AGC, (5) settings fields + repository,
  (6) Settings UI + Preview, (7) phone verification.

## Follow-up (explicitly out of this work)
Optional listening-engine change: use the Android/Google OS speech recognizer when online with
on-device Whisper fallback (AnythingLLM-style), for best-in-class noise/endpointing. Deferred by
the owner ("voice improvement first"); design separately if pursued.
