# Hands-free voice: bubble conversation and "Hey Nova"

Date: 2026-12-23. Status: draft for owner review.

## Why
Today the voice bubble does one task and stops listening. The owner wants to use the phone without touching it: talk to NovaAgent turn after turn, and wake it by voice, also with the screen off. It must cost as little CPU, memory and battery as possible.

## How it works today
- A bubble tap starts a one-shot listen (`VoiceController.tapMic()`, `ListenMode.TAP`).
- After a spoken reply, `finishSpeaking()` listens again only if voice reply and the Hands-free setting are both on, and only once for 6 s (`HANDS_FREE_TIMEOUT_MS`). With voice reply off, the bubble goes idle as soon as the request is sent.
- Talk mode (`ListenMode.TALK`) loops already, but it is full-screen only and `onAppBackground()` ends it.
- `VoiceController` drops all work while `inForeground` is false. The bubble gets round this by calling `onAppForeground()` before each tap.
- `TurnService` is a `specialUse` foreground service that runs only while a turn is active.
- The sherpa-onnx AAR we already ship (2.0.4) contains `KeywordSpotter`. Silero VAD (`SileroVad`, 32 ms frames) and `SpeechDetector` are already in place.

## Goals
1. **Bubble conversation:** after each bubble turn, the bubble listens again by itself until the user goes quiet, says an end phrase or closes the bubble.
2. **"Hey Nova" wake word:** a setting, off by default. When it is on, saying "Hey Nova" starts a bubble conversation from anywhere: over other apps, inside NovaAgent, and with the screen off or locked.
3. **Low cost:** while waiting for the wake word, only cheap work runs, and the big models are not loaded.

## Non-goals
- No new dependencies. The keyword spotter comes from the sherpa-onnx AAR we already ship (AGENTS.md section 8 list).
- No custom wake-word training. sherpa's open-vocabulary keyword file is enough.
- No Samsung or Google hotword chip (closed to third-party apps).
- No change to what runs, asks or is refused. `nova-policy` and the confirm cards stay as they are.
- No languages other than English.

## Anti-goals (a failure even if it works)
- A false wake that does anything more than open the mic and beep.
- A voice "yes" approving a card in a way today's checks would refuse.
- Moonshine, Supertonic or the LLM loaded or running while the app only waits for "Hey Nova".
- The mic staying on with no notification, or a notification that can't turn it off.
- Draining the battery noticeably when the room is quiet.

## Approaches considered
- **A. sherpa-onnx `KeywordSpotter` behind cheap checks (picked by the owner):** a loudness check, then Silero VAD, then the keyword spotter. No new dependency, small model, near-zero CPU in a quiet room. It wakes falsely or misses more often than a big recognizer, but a false wake only opens the mic.
- B. Moonshine on all speech, looking for "hey nova" in the text: accurate, but runs the full speech model whenever anyone near the phone talks. Too costly.
- C. Android `HotwordDetectionService`: low power, but only preinstalled assistants can use it on the S22. It would also mean becoming the default assistant, a device-setting change AGENTS.md rules out.

## Design

### Part 1: bubble conversation mode
- New `ListenMode.BUBBLE` (or a flag on TALK; builder's call), entered by a bubble tap or a wake.
- After each turn, the bubble listens again with a **12 s silence timeout** (`BUBBLE_SILENCE_TIMEOUT_MS`):
  - after a spoken reply, as Talk mode does in `finishSpeaking()`;
  - when voice reply is off, once the turn's card shows Done or Failed;
  - when a confirm card shows, so the user can say yes or no. Every current check stays: `PERMISSION_ARM_MS`, the TTS cooldown, and the same card at the start and end of what was said.
- The mic is closed while thinking. While speaking, only the existing barge-in check listens.
- It ends on silence timeout, three empty transcripts in a row (`MAX_EMPTY_TALK_TRANSCRIPTS`), an end phrase (`TalkEndPhrases`), a bubble tap while listening, or ✕.
- On end: back to waiting for "Hey Nova" if that is on, otherwise idle.
- In the bubble, conversation mode takes the place of the one-shot hands-free listen. The Hands-free setting keeps its meaning in chat.
- `inForeground` gating: bubble conversation must keep running while NovaAgent is not in front. Replace the `onAppForeground()` workaround with an explicit "bubble owns voice" state in `VoiceController`. `onAppBackground()` must not end a bubble conversation.

### Part 2: "Hey Nova"
**Pipeline while waiting.** A new `WakeListener` runs on its own `MicCapture` (`VOICE_RECOGNITION`, no AEC):
1. **Loudness gate:** RMS against a slowly adapting noise floor. Frames below it are dropped with no model work.
2. **Silero VAD:** runs only on frames above the gate. It reuses the VAD model file, but needs its own `SileroVad` instance, because the state is recurrent and `engines.vadMutex` belongs to the conversation listener.
3. **Keyword spotter:** frames are fed only while the VAD says speech, plus about 300 ms of pre-roll from a small ring buffer so the start of "Hey" isn't lost. The stream is reset after each speech segment.
4. **On a hit:** short beep (`ToneGenerator`, notification stream), close the wake mic, start Part 1. That loads Moonshine and preloads the LLM through `onListeningStarted`.

**Fewer wake-ups:** while waiting, read the mic in about 256 ms chunks (8 × 512 samples) instead of 32 ms. Builder checks that this really lowers wake-ups on the S22, and that the hit-to-beep delay stays under about 500 ms.

**Memory while waiting:** only the keyword spotter and the second VAD are loaded. After 60 s of waiting, unload Moonshine and Supertonic (`VoiceEngines`). The LLM keeps its current 2-minute background unload rule. While the wake word is on, that rule applies even with the bubble on, so a waiting phone doesn't hold the LLM.

**Model:** `sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2` from the sherpa-onnx `kws-models` release (17.6 MB archive). Keep only the int8 encoder, decoder and joiner, plus `tokens.txt` (and `bpe.model` if keyword encoding needs it). Add it as a new `VoiceModelId.KWS_EN` with a pinned SHA-256 that the builder takes from the downloaded file. It is downloaded when the user turns on "Hey Nova", not as part of the voice pack. The keyword file holds "HEY NOVA" (BPE-encoded) with a boost score and trigger threshold to tune on the phone.

**Foreground service:** a new `WakeService`, separate from `TurnService`, which stops after each turn.
- `foregroundServiceType="microphone"`; add the `FOREGROUND_SERVICE_MICROPHONE` permission.
- Android 14+ only allows it to start while NovaAgent is visible. It is started from the settings toggle and when the app comes to the front, and the service stays running across screen-off. Builder checks on the S22 whether a start from the visible bubble overlay is allowed. If it isn't, the service only starts from the app.
- Ongoing notification, "Listening for Hey Nova", with a **Turn off** action that turns the setting off. Low importance, so no sound.
- `START_STICKY` is not enough to bring the mic back after the system kills the service. If the system stops the service, the notification says so, and opening NovaAgent starts it again.

**Auto-pause** (the wake mic is closed and the notification text changes):
- during a call: `AudioManager` mode is `IN_CALL` or `IN_COMMUNICATION`;
- when another app takes the mic: the existing `MicException.Silenced` and `MicBusy` handling, retried with backoff;
- with battery saver on;
- while a bubble conversation or NovaAgent's own voice is using the mic: they share one mic, never two `AudioRecord`s at once.

**Screen off or locked:**
- The wake word works, and replies are spoken.
- Tools that run without the screen work: time, torch, notes, alarms, timers, replies.
- Operating other apps (accessibility taps, opening apps) needs the phone unlocked. When `KeyguardManager.isKeyguardLocked`, the tool returns an "unlock first" result and the assistant says "Unlock your phone first." This check is about whether the phone can do it, not a permission rule, so it lives in the Android tool layer, not `nova-policy`.
- Confirm cards with the screen locked: a spoken yes or no works as today. A card that needs a tap (`voiceConfirmable = false`) says "This one needs a tap."

**Settings:** Voice settings get a "Hey Nova" switch (with model download state) and an "Also with screen off" switch, on by default per the owner. With it off, the service pauses the wake mic on `ACTION_SCREEN_OFF`.

**Bubble and ✕:** dragging the bubble to ✕ hides it and ends any conversation, but the wake word keeps running. A wake brings the bubble back.

**Where a wake goes** (my call):
- NovaAgent in front: Talk mode in the chat.
- Otherwise: a bubble conversation, shown over whatever is on screen, or over the lock screen.

Both use the same `TurnEngine` and history, so this is one assistant (owner decision 2026-12-20). The "Hey Nova" switch needs the overlay permission the bubble already uses. If it is missing, the switch asks for it first.

## Safety
- A wake only opens the mic. What the user says next goes through the same `TurnEngine` and `nova-policy` rules as a tap.
- The wake beep and spoken replies follow the user's media volume. No new loud sounds.
- AGENTS.md night rule for testing (22:00–08:00): test the wake word with silent requests only.

## Measuring (done on the S22 before the toggle ships)
Log these in debug builds (`AgentEngine.TIMING_LOG_TAG`) and record them in the phone-checks doc:
- CPU % of the app while waiting, in a quiet room and with speech or TV nearby;
- PSS memory while waiting;
- battery % per hour with the screen off, wake on vs off;
- false wakes per hour with a TV on, and hit rate over 20 "Hey Nova" tries at normal distance;
- time from "Nova" to the beep.

## Builder's calls
- Whether BUBBLE is a new `ListenMode` or a flag on TALK.
- Loudness gate constants, and the keyword boost score and threshold, tuned on the phone.
- Exact read-chunk size, if 256 ms hurts the delay.
- How `WakeListener` and the conversation `Listener` hand the mic over (a small mic-owner lock in `VoiceEngines` is suggested).

## Build order
1. Part 1, bubble conversation mode. Phone test with silent requests.
2. `WakeService` with the microphone type and the notification, no spotter yet. Check a background and screen-off start on the S22.
3. `KWS_EN` model, `WakeListener` pipeline, settings switches.
4. Locked-screen tool result.
5. The measurements above, then tuning.
