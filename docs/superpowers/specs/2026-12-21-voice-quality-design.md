# Voice quality: talk like a person, hear in noise, one-tap setup

Date: 2026-12-21. Status: owner answers folded in; awaiting approval.

## Why

The owner wants NovaAgent's voice to feel like a human conversation, the way ChatGPT and Gemini voice do. Today three things break that:

1. **It reads everything aloud.** Ask for a recipe and it speaks every sentence, instead of "Here's a pasta recipe, it's on your screen."
2. **It fails in steady noise** (fan, AC, traffic).
3. **You can't interrupt it by voice** at normal volume; only the Stop button works (`voice/BargeInGate.kt` says why: the S22's echo canceller does not remove our own voice).

And setting voice up is too much work: the user downloads three separate models from Voice settings, with no guidance and raw errors.

## Goals

- In voice mode (chat voice and bubble), spoken replies are short and natural; long or structured content stays on screen.
- Voice starts faster after the user stops talking.
- Steady noise does not break listening.
- One switch, "Turn on voice", downloads everything voice needs as one pack, with clear progress and plain-language errors. No voice models in the model marketplace.
- Later: the user can cut in by voice.

## Anti-goals

- Dropping or garbling words the assistant says, especially contact and app names. (This is why Kokoro was rejected.)
- A slower first word than today in exchange for quality the owner cannot hear.
- Any new dependency outside `docs/migration/rust-core.md` section 8.
- A second voice runner or bubble-only path. Chat and bubble stay one assistant (`TurnEngine`).

## Constraints

- On device only. Galaxy S22 Ultra, with Gemma loaded at the same time.
- Runtime: the sherpa-onnx AAR already shipped (v2.0.4, `android/gradle/sherpa-aar.properties`). It runs every model below.
- Screens normally come from Stitch (AGENTS.md). **Owner decision 2026-12-21:** for this work, build the Voice settings, marketplace and setup screen changes now with the existing design system (`NovaColors`, `NovaType`, `NovaGlow`, `GlassIcons`); the owner updates the designs in Stitch later and the screens follow.
- Owner rules on confirm cards and `nova-policy` are unchanged by this work.

## What the spike measured (S22 Ultra, CPU, 4 threads, Gemma not loaded)

Throwaway test on 2026-12-21 using sherpa-onnx v2.0.4 command-line tools over adb. Scripts and clips: scratchpad only, not committed.

| Model                                        | Result                                                                                                                                                                                          |
| -------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Kokoro-82M int8 (v0.19 and multi-lang v1.0)  | **Rejected.** sherpa-onnx 2.x has no espeak; Kokoro needs a lexicon and **silently skips unknown words** ("Here's", "Priya", "WhatsApp" missing). RTF 0.8–1.1.                                  |
| **Supertonic 3 int8**                        | **Chosen by owner after listening.** No skipped words (Moonshine transcribed "Priya", "WhatsApp" back). RTF ≈ 0.3 at 4 steps, ≈ 0.6 at 8 steps. ~145 MB. Not streaming: one sentence at a time. |
| Pocket TTS (current)                         | Streams (first audio after a few hundred ms). 163 MB. Being replaced.                                                                                                                           |
| Whisper base (current)                       | 0% / 1.6% / 9.8% word errors on clean / fan / traffic clips. 12.7 s for 80 s of audio.                                                                                                          |
| **Moonshine base en (quantized 2026-02-27)** | **Chosen.** Same errors as Whisper base on every clip, 3.5 s for 80 s of audio (3.6× faster). 134 MB.                                                                                           |
| Moonshine tiny en                            | 14.8% / 27.9% errors on fan / traffic. Rejected.                                                                                                                                                |
| GTCRN denoiser (online/streaming mode)       | RTF 0.057, < 1 MB. Feeding its output to speech-to-text **made heavy noise worse** (9.8% → 16–34% errors). Use only for the speech/no-speech decision.                                          |
| Silero VAD on synthetic steady noise         | Did **not** false-trigger, even without denoising. The owner's real-world failure is not reproduced yet.                                                                                        |

Test speech was macOS `say` voices (incl. Indian English "Aman") plus one LibriSpeech clip, mixed with generated brown/pink noise. Real recordings will differ.

## Approaches considered

**Delivery order** (owner picked A):

- **A. Three steps, phone-tested one at a time:** 1 short replies, 2 voice pack, 3 interruption. Quick win first; risky part isolated.
- B. All at once. Mixes a small change with a risky one; phone results harder to read.

**Speech output** (owner picked Supertonic after listening): Pocket (keep), Kokoro (drops words), Supertonic 3 (chosen), Phonon 31M (needs a new runtime: not allowed), Pocket 18M (no build for our runtime yet).

**Speech input** (follows from English only): Whisper base (keep) vs Moonshine base (same accuracy, 3.6× faster). Moonshine.

## Step 1: Short, natural replies in voice mode

When the turn's source is `Voice` or `Bubble` (`nova-types` `TurnSource`):

- **Prompt:** `nova-brain/src/prompts.rs` `system()` gets a voice line, only for those sources: answer the way a person would out loud, one or two short sentences, no lists or markdown in what you say; when the answer needs a list, steps or a recipe, say one short line saying it's on the screen, then give the full content below it.
- **Safety net in code:** small models will not always follow that. `SpeechText` (used by `voice/Speaker.kt` and `voice/tts/SpeechPlayer.kt`) speaks, in voice mode, only the reply's opening prose up to the first list, table, code block or heading, capped at two sentences; if anything was left unspoken it adds a fixed line, "The rest is on your screen." (exact wording: builder's call, keep it short). Typed chat and "read aloud" keep today's behaviour, except: **the "always speak typed replies" setting (`voiceAlwaysSpeak`) and its feature are removed** (owner decision 2026-12-21). Typed replies are never spoken unless the user taps read aloud.
- The full reply is still shown and saved in chat history as today.

Done when: on the phone, "give me a pasta recipe" by voice speaks at most two sentences and the full recipe is on screen; "what time is it" sounds like one natural sentence; typed chat is unchanged.

## Step 2: One voice pack

**Models** (all through the existing sherpa-onnx AAR, pinned with SHA-256 in `voice/models/VoiceModels.kt` like today):

| Job                            | Model                                      | ~Size  |
| ------------------------------ | ------------------------------------------ | ------ |
| Speech/no-speech               | Silero VAD int8 (unchanged)                | 0.2 MB |
| Noise cleanup for the VAD only | GTCRN `gtcrn_simple.onnx`, online denoiser | 0.5 MB |
| Speech to text                 | Moonshine base en quantized 2026-02-27     | 134 MB |
| Text to speech                 | Supertonic 3 int8 2026-05-11, `--lang=en`  | 145 MB |

Total ~280 MB, down from ~370 MB.

**Audio path:** mic (16 kHz, 32 ms frames, as today) → copy A: GTCRN → Silero (decides when the user talks) ; copy B: raw audio → Moonshine. Never give denoised audio to speech-to-text.

**Speaking with Supertonic:** it is not streaming, so first-word time depends on the first chunk's length. `SpeechPlayer` already speaks sentence by sentence; the first chunk should be kept short (split a long first sentence at a comma) to keep the first word quick. **No fixed target for now** (owner decision): log the time from end of the user's speech to first audio, measure it on the phone with Gemma loaded, and tune from there. 4 steps by default (RTF 0.3); 8 steps only if the owner prefers the sound and speed allows. Voice choice: one default English voice from `voice.bin`; the existing voice picker in Voice settings lists Supertonic's voices instead of Pocket's.

**Removed:** Pocket TTS engine and model, Whisper base and small, MediaPipe's TTS use (if nothing else uses it, drop the dependency). Hindi speech path (`voice/tts/SystemTts.kt`): kept for now; whether to delete it is a separate owner decision.

**One switch:** "Turn on voice" downloads the whole pack in one go: one progress bar, resumable, SHA-256 verified (existing `ModelManager` / `nova-net` install code). Errors in plain words: not enough space (with how much is needed), no connection, download failed (retry). Voice settings shows one "Voice pack" row (on / downloading / ready / remove), not one row per model. Voice models never appear in the model marketplace. The first time the user taps the mic without the pack, they get the setup screen.

**Setup screen:** built now, simple, with the existing design system (see Constraints); shown the first time the user taps the mic without the pack, and from the Voice settings row. The owner restyles it from Stitch later.

**While the pack is missing or downloading** (Claude's call): voice keeps working exactly as today through `SystemVoiceFallback` (Android's own recognizer and voice). The bubble cannot open a screen over another app, so it speaks a short notice ("Voice needs a download. Open NovaAgent to set it up.") and keeps using the fallback.

**Upgrade for existing installs** (Claude's call): on first start after the update, old Pocket/Whisper files are deleted and voice runs on `SystemVoiceFallback`, exactly like a fresh install without the pack, until the user taps the one-tap download (Voice settings shows "Voice pack: update available"). Keeping the old engines alive alongside would mean keeping all their code. Voice never stops working.

**`DOC_SEARCH`** (EmbeddingGemma, file search) lives in the voice model list today but is not a voice model (Claude's call): it moves out of the voice pack and keeps its own download where it is offered today.

**GTCRN timing** (Claude's call): ship the pack with Moonshine and Supertonic first; add GTCRN in front of Silero only once the owner's real noise recording shows the speech detector is the cause. The noise "done" line below is checked with that recording.

Done when: on a phone with no voice models, one tap gets working voice; a typical command is transcribed correctly; replies are spoken with no dropped names; fan noise does not keep the turn open or end it early.

## Step 3: Interrupt by voice (later)

Needs its own design. Starting points from the spike: the online GTCRN changes mic levels, so `BargeInGate` thresholds must be re-tuned after step 2; sherpa-onnx also offers VoxLock, a denoiser that keeps only the enrolled user's voice, which may help both interruption and "other people talking".

## Left to the builder

- Exact prompt wording and the fixed "rest is on your screen" line.
- How `SpeechText` detects "structured" content, within the rule above.
- Thread counts, first-chunk splitting rule, GTCRN integration details.
- Migration mechanics for old model files.
- Tests: phone first; unit tests only for new `SpeechText` logic, per AGENTS.md.

## Decided by the owner on 2026-12-21

- English-only listening (Moonshine replaces Whisper).
- Supertonic 3 replaces Pocket, chosen by ear; its OpenRAIL-M weights license is accepted.
- Screens for this work are built now without new Stitch designs; Stitch catches up later.
- First-word time: no fixed target; measure and tune.
- "Always speak typed replies" is removed.

## Still open

- **A real noise recording** (15–20 s of commands with the fan/AC on, and near traffic) to find the actual cause of the noise failure; the synthetic test did not reproduce it.
