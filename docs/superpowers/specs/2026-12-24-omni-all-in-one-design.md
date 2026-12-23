# One model for everything: LFM3-Omni hears, thinks, sees and speaks

Date: 2026-12-24. Status: approved by the owner (2026-12-24).

## Why
The owner wants one model on the phone instead of three: LFM3-Omni-2B takes the user's speech directly, runs the turn, speaks the reply itself, and reads images. Moonshine (listening) and Supertonic (speaking) go. One stack to load, download and maintain, and images stop being paused.

## What we measured (S22 Ultra, CPU, 4 threads, warm, 2026-12-24)
Current stack measured with the app's own sherpa-onnx 2.0.4, the app's model files and the app's settings, with LFM3-1.7B kept loaded beside it. Omni measured with `llama-server` at llama.cpp `8fc9d4a`. Both with thinking off.

| | Today (LFM3-1.7B + Moonshine + Supertonic) | Omni only |
|---|---|---|
| Hearing a 2–3 s command | 0.09 s, exact | audio goes straight into the turn, right tool called |
| Timer turn (search_tools → set_timer → reply) | 3.2 s | 3.2 s |
| Speaking a 2.7 s reply | 0.9–1.1 s (about 3× real time) | 4.0 s (0.65× real time) |
| Voice "hi", end of speech → first sound | about 1.6 s | about 4.7 s |
| Memory | about 3.2 GB peak (voice models unload after 60 s) | 2.9 GB, always |
| Images | none | 5.5 s per photo at 256 image tokens (64 tokens misreads) |
| Text tool calling, 12 requests | 12/12 first moves, 8/9 second steps | 12/12, 9/9 |

The owner chose Omni knowing that speaking is slower than real time.

## Goals
1. LFM3-Omni-2B Q4_0 with its projector (`mmproj-LFM3-Omni-2B-Q8_0.gguf`) is the default main model and the only model that does voice and images.
2. Voice turns: the recorded speech goes straight into the normal turn loop as audio. No separate speech-to-text model.
3. Spoken replies come from Omni's own speech output. No separate text-to-speech model.
4. Photos attached in chat (and in any tool that already passes images) are read by Omni. Vision is no longer paused.
5. Moonshine and Supertonic, their downloads and their code are removed.

## Non-goals
- No change to what runs, asks or is refused: `nova-policy`, confirm cards and the always-allow list stay exactly as they are.
- No change to the hosted model (typed chat only, as before).
- No video input, voice cloning, other languages or realtime (full-duplex) mode.
- No GPU work; Omni runs on the CPU like LFM3 today.

## Anti-goals (a failure even if it works)
- A voice turn whose words never show up in the chat history or the bubble.
- A spoken "yes" approving a card in a way today's checks would refuse.
- The always-listening wake-word wait loading the big model.
- Replies that stutter because playback outruns generation.

## Constraints
- Keep **Silero VAD** (end of speech, barge-in) and the **"Hey Nova" keyword spotter**. They are tiny, Omni cannot do their job, and the hands-free design needs them while the big model is not loaded. sherpa-onnx stays for these two only.
- llama.cpp's media library (`mtmd`, including its audio-generation helper) is part of the llama.cpp checkout we already pin; it is linked through our own C wrapper `nova_chat`, as `common` is. No other new dependency.
- English only, as today (`Perform ASR in English.`, `--tts-lang en`).
- Night rule for phone tests (22:00–08:00): no test may speak aloud. Test speech output by writing WAVs or with the volume muted.

## Approaches
1. **Omni for everything, audio straight in, plus a short transcript pass (chosen).** One model loaded; the turn takes the audio itself; a short ASR pass on the same model gives the text for history, the bubble, end phrases and spoken yes/no. Costs about 0.5 s extra per voice turn and slower speech.
2. **Omni transcribes, then a text turn.** Simpler (the turn loop stays text-only) but it is still two passes and the owner asked for audio straight in.
3. **Omni for brain, hearing and images; keep Supertonic for speaking.** About 1 s faster to first sound per reply, but keeps a second speech model. Not what the owner asked for.

## Design (as approved)

### Model
- New built-in `lfm3_omni_2b`: `LiquidAI/LFM3-Omni-2B-GGUF`, `LFM3-Omni-2B-Q4_0.gguf` plus `mmproj-LFM3-Omni-2B-Q8_0.gguf`, both pinned by commit and SHA-256 like other built-ins. `LlmModel` gains the projector file (URL, SHA-256, size); a model with a projector is downloaded, verified and deleted as one unit. `vision = true`, `tools = true`.
- It becomes `BuiltInModels.DEFAULT`. Users still on the old default (`lfm3_1_7b`) move to Omni, as in the earlier default move; users who picked another model keep it. LFM3-1.7B and Qwen3.5 2B/4B stay as text-only options.
- Omni stays loaded like the main model today, with its projector, at the app's usual context size.

### Voice turn
1. Mic and Silero VAD work as today; the hands-free loop and "Hey Nova" stay.
2. When the VAD sees the end of speech, the 16 kHz recording goes to the turn as audio.
3. The same model makes a short transcript of it (`Perform ASR in English.`). The transcript is what the chat saves and the bubble shows as the user's words, and what `SpokenPhrases` reads for end phrases and for yes/no on a confirm card.
4. The turn loop (`TurnEngine`) runs the request with the audio as the user's message: same history, tools, `search_tools`, `nova-policy` and cards as a typed turn.
5. The reply text is shown as today; Omni then makes the whole spoken reply, and it plays only once it is complete. Barge-in (talking over the reply) stops playback as today.
- While a confirm card is waiting, a spoken answer runs only the transcript pass, and `SpokenPhrases` decides as today.

### Images
- `nova-brain` stops refusing `images` when the active model has a projector; the runtime feeds them to Omni with a 256-token limit per image. Other models keep refusing images as now.

### Removed
- `MoonshineStt`, `SupertonicTts`/`TtsEngine` and their wiring in `VoiceEngines`, the ASR and TTS entries in `VoiceModels`, and their settings in Voice settings. Their old folders (`asr_moonshine_base_en`, `tts_supertonic_en`) join `legacyDirs` and are deleted on startup.
- `SystemVoiceFallback` (Android's own speech recognizer and voice, used today when our voice models are missing, `VoiceController` and `Speaker`'s `preferFallback`) is removed. This follows from the approved rule that only Omni does voice.

### When the main model is not Omni
- The mic is hidden in chat and the bubble, and a one-line note says voice needs LFM3-Omni, with a link to Model settings. Typed chat works as usual.

### Owner decisions to update in AGENTS.md
- Default model: LFM3-Omni-2B Q4_0 (replaces LFM3-1.7B, 2026-12-23).
- Listening and speaking: LFM3-Omni itself (replaces "Moonshine replaces Whisper, and Supertonic 3 replaces Pocket", 2026-12-21).
- Vision: on through Omni's projector (replaces "vision is paused until an mmproj adapter exists").
- Dependencies line: llama.cpp includes its `mtmd` media library through `nova_chat`.

## Left to the builder
- How audio and speech output cross the FFI (file path vs PCM buffer) and the exact `LlmRequest` field for audio.
- Whether the transcript pass runs before the turn or beside it in a second sequence of the same context, as long as the transcript exists before history is saved and before a card answer is read.
- Speech-output settings (voice female/male, audio temperature 0.4, repetition penalty 1.2 from the model card).
- Memory gate numbers for Omni (measure peak on the phone after the first reply, as `measuredPeakBytes` does).
