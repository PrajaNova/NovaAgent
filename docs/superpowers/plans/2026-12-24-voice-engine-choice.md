# Voice engine choice Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** Voice uses the active model's own voice when it has one (Auto) or the voice pack (Moonshine + Supertonic), chosen per listen and reply, with one engine loaded at a time.

**Architecture:** A `VoiceRoute` (NATIVE / PACK) is computed from `LauncherSettings.voiceEngine` and a cached `LlmModel.nativeVoice` flag. `VoiceEngines` holds one STT and one TTS for the current route and releases the pack engines when the route goes native. Moonshine and Supertonic are restored from `ade467d^`.

**Spec:** `docs/superpowers/specs/2026-12-24-voice-engine-choice-design.md`

**Who builds:** Claude (owner, 2026-12-24, same as the Omni work).

## Global Constraints
- `LlmModel.nativeVoice` (default false); true for `lfm3_omni_2b` only. `hearsAndSpeaks` reads it.
- `LauncherSettings.voiceEngine`: `"auto"` (default) or `"pack"`; `voiceSpeakerId` and `voiceSpeed` restored with their old keys and ranges.
- Voice pack = `ASR_MOONSHINE_BASE_EN` + `TTS_SUPERTONIC_EN` with the pinned specs from `ade467d^`; VAD stays required by both routes; their folders leave `legacyDirs`.
- No new dependencies. The system voice fallback stays removed. English only.

## Review Focus
1. A route change between listens (setting or model switch): the next listen and reply use the new engine, and the pack engines are released when going native.
2. Pack route with the pack missing: a clear "download the voice pack" note, and no crash.
3. Native route: no Moonshine or Supertonic load or warm-up happens at all.
4. Pack route on Omni: no recording goes into the turn, and no transcript pass runs on Omni.
5. The mic and chip in chat and the bubble follow the same rule.

---

### Task 1: Model flag, setting, route
- `LlmModel.nativeVoice`; `VoiceRoute` + `voiceRoute(engine, nativeVoice)`; settings `voiceEngine`, `voiceSpeakerId`, `voiceSpeed` (repository read/validate/set).
- Tests: `routeAutoUsesNativeVoiceModel`, `routeAutoWithoutNativeVoiceUsesPack`, `routePackAlwaysPack`; settings round trip.
- Commit: `Voice: model flag and engine setting`.

### Task 2: Pack engines back, routed per listen and reply
- Restore `MoonshineStt`, `SupertonicTts` (+ tests) from `ade467d^`; catalog gets ASR and TTS back (`VoiceModels.speechPack`); `ModelManager` can report and download the speech pack.
- `VoiceEngines.ensureStt(route)` / `ensurePlayer(route, …)`: one engine per route; pack released on going native; Supertonic warm-up only on the pack route.
- `Listener`: pack route needs Moonshine (else `VOICE_PACK_MISSING`), partials on for the pack only, `audioPath` only for native. `Speaker`: pack route needs Supertonic.
- Tests: `nativeRouteNeverLoadsPack`, `packRouteTranscribesWithMoonshineAndSendsNoAudio`, `switchingToNativeReleasesPack`, `packMissingSaysDownload`.
- Commit: `Voice: voice pack engines back behind the route`.

### Task 2b: Text-only load on the pack route
- nova-brain `ModelSlot::set_media_wanted(bool)`: when false, `run_load` loads no projector; a request with images while it's false loads (or reloads) with the projector; a change applies at the next lease (no reload mid-turn). FFI + Kotlin `ModelSlot.setMediaWanted`; AppGraph sets it from the route (cached flag).
- Tests (Rust, runtime-fake): `pack_route_loads_text_only`, `image_on_text_only_load_reloads_with_projector`, `media_wanted_change_applies_at_next_lease`.
- Commit: `Brain: text-only load when the voice pack is the engine`.

### Task 3: UI
- Voice settings: Voice engine (Auto / Voice pack), the pack download row and Supertonic voice/speed when the pack can be used, Omni voice when native.
- Chat mic/chip and bubble: voice is ready when route is NATIVE, or PACK with the pack downloaded; chip text by reason.
- Tests: `micShownOnPackRouteWithPack`, `micHiddenOnPackRouteWithoutPack`, bubble `packRouteWithoutPackDoesNotListen`.
- Commit: `UI: choose the voice engine`.

### Task 4: Docs and phone
- AGENTS.md owner decision, FEATURES.md voice lines.
- Phone (after 08:00): both routes, Auto on Omni and on LFM3 1.7B; PSS with each route.
