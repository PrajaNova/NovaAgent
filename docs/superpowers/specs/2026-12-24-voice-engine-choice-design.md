# Voice engine choice: the model's own voice or the voice pack

Approved by the owner on 2026-12-24 ("Ok do this", with the correction that the rule is per model, not only for LFM3-Omni). Builds on `2026-12-24-omni-all-in-one-design.md`.

## Intent
The owner wants to compare, and to keep using voice with every model. A model with its own voice (today LFM3-Omni) can hear and speak natively. For any model, the separate voice pack (Moonshine listens, Supertonic speaks; Moonshine is the model that replaced Whisper) is also available. The app decides which one to use, and the user can override that.

## What the user sees
- Settings → Voice → **Voice engine**:
  - **Auto** (default): the model's own voice when the active model has one, otherwise the voice pack.
  - **Voice pack**: always Moonshine and Supertonic, even for a model with its own voice.
- When the engine in use is the voice pack and it is not downloaded, Voice settings shows its download (about 240 MB). If you switch back, it stays on the phone until you delete it in Voice settings.
- The voice pack's settings come back: Supertonic voice and speed. Omni's female/male voice stays.
- Mic in chat and bubble: shown when the chosen engine can run. The model's own voice needs a model that has it. The voice pack needs its download. Otherwise the chip says why and opens the right settings.

## Rules
- "Has its own voice" is a flag on the model (`LlmModel.nativeVoice`), true for LFM3-Omni only. It does not follow from having a projector, because a vision-only projector cannot hear or speak.
- Native: the recording goes into the turn on step 1 (as now), and the model speaks the whole capped reply.
- Voice pack: the turn gets only the transcript text, and Supertonic speaks sentence by sentence (as before 2026-12-24).
- The engine is chosen per listen and per reply from the current setting and the active model, so a model switch or a settings change applies to the next one.
- The VAD, "Hey Nova", barge-in, confirm cards, spoken yes/no and the bubble are the same for both engines.
- Android's system voice fallback stays removed.
- The Moonshine and Supertonic folders are no longer deleted at startup.

## No extra overhead (owner, 2026-12-24: "must be optimised, no extra overhead")
- One engine at a time. With the model's own voice, Moonshine and Supertonic are never loaded and never downloaded unasked. With the voice pack, they load on first use, and they are released when the engine goes back to the model's own voice.
- No double transcription: with the voice pack, Moonshine's text is the transcript, and there is no Omni transcript pass or recording passed into the turn. With the model's own voice, there is no Moonshine.
- The engine is chosen once per listen and once per reply, from the setting and a cached "active model has its own voice" flag: no disk or DataStore read on the audio path.
- Supertonic is warmed up only when the voice pack is the engine in use.

## The model loads to match the input (owner, 2026-12-24: "native turns on the model with audio; if not, the model is text only")
- When the voice engine is the model's own voice, the model loads with its projector (audio in, speech out, pictures).
- When the voice engine is the voice pack, the model loads text only, without the projector (about 0.5 GB less memory, and a faster load). Its input is text only.
- A picture on a text-only load reloads the model with its projector for that turn, and it stays loaded so until the route or model changes. This costs one reload and keeps photos working.
- A change of route reloads the model at the next turn, never in the middle of one.

## Approaches
1. **A router that picks per turn between two engine pairs (chosen):** small, keeps today's VoiceEngines and the turn path, and restores the old engines from git history.
2. Two VoiceControllers, one per engine: duplicate state for the bubble and the chat, so no.
3. A setting that only toggles between "Omni" and "pack" without a model flag: the owner asked for a per-model rule.

## Left to the builder
How the pack download is presented in Voice settings (reuse the existing voice-pack row), and wording.

## AGENTS.md
The decision "Listening is English only. LFM3-Omni listens and speaks itself (2026-12-24)" becomes: a model with its own voice (LFM3-Omni) hears and speaks itself; otherwise, or when the user picks it, the voice pack (Moonshine, Supertonic) does. Auto by default.
