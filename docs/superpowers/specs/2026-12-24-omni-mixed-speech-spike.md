# Spike: Omni speaks while it writes (mixed text and speech)

Date: 2026-12-24. Asked by the owner: "Can you test 2 in mac first and see this works or not". Option 2 means the model answers in speech directly, instead of today's path (write the whole reply as text, then a second call speaks it).

**Result:** it works. LFM3-Omni-2B Q4_0 in llama.cpp can stream interleaved text and speech, and the first audio comes 2–4× sooner on the Mac. Tool calls need one rule (below). Nothing in the app changed; this is a measurement only.

## How it was tested
- llama.cpp `8fc9d4a59`, `llama-server` built for macOS, with `-m LFM3-Omni-2B-Q4_0.gguf -mm mmproj-LFM3-Omni-2B-Q8_0.gguf --reasoning off --temp 0 -c 4096`.
  - The CPU run adds `-ngl 0 --no-mmproj-offload -t 4`, to be closer to the S22 (which runs Omni on the CPU).
- Spoken questions came from macOS `say` (16 kHz mono) and were sent to the `/v1/realtime` WebSocket API, asking for `output_modalities: ["text", "audio"]` (`MTMD_HELPER_GEN_AUDIO_OUT_MIXED`).
  - Omni's speech head is `lfm3a_gen`, which uses llama.cpp's LFM3-Audio pipeline. That pipeline supports continuing a conversation and mixed output.
- Each spoken reply was fed back through Omni's ASR (`Perform ASR in English.`). Every plain reply came back word for word, so the speech is clear.
- Today's path was measured as text-only generation plus `/v1/audio/speech` of the whole reply.
- Scripts: `scripts/omni-mixed-speech/`.
  - `rt.mjs <in.wav> <text,audio|text|auto> <out.wav> [tools.json]`
  - `rt2.mjs <in.wav> <tool result json> <out.wav>`: tool decided in auto mode, reply in mixed mode.
  - Both use Node 24's built-in WebSocket, with no packages.

## Time to first audio, Mac CPU (4 threads)

| Question | Today: whole text, then speak | Mixed |
|---|---|---|
| "What is the capital of France?" | 0.34 + 1.04 = 1.38 s | 0.33 s |
| "Hi, how are you?" | 0.87 + 1.62 = 2.49 s | 0.67 s |
| "What time is it?" (`get_time`, then reply) | ≈ 1.5 s | 0.64 + 0.21 = 0.85 s |

- Total time to the end of the reply was about the same either way (1.40 vs 1.38 s, 2.43 vs 2.49 s): mixed mode starts sooner and costs no extra.
- With the Metal GPU, mixed first audio was 0.3–0.6 s, against about 1.3–1.6 s today.

## Tool calls
- Mixed mode still makes the right calls (`get_time {}`, `flashlight {"on": true}`).
- But on a tool step it also produces stray audio before the call, with no text: "Yes." and "You tricked your-". It must not reach the speaker.
- Auto mode (no output modalities given) makes clean tool calls with no audio, but answers plain chat as text only.
- Mixed mode for the reply after a tool result is clean: "It's currently 8:15.", "The torch is now on.", first audio about 0.2 s after the tool result.
- In every plain reply, mixed output started with text. In tool steps the stray audio came with no text.
  - Proposed rule, not yet tested: hold audio until the first text arrives, and drop it if a tool call comes instead.

## Before building it
- **Run on the S22.** The Mac CPU is about 2–3× faster than the S22, so phone numbers will be larger. Only daytime, because it speaks.
- **Wiring:** the app doesn't use `llama-server`. Turns run through our `nova_chat` wrapper (llama.cpp chat templates, tool grammar). Mixed output is a separate path in llama.cpp (`mtmd_helper_gen_audio`, continuing the conversation's sequence), so the wrapper would need to drive both, and the app would need to play speech as it streams.
- **Experimental code:** llama.cpp marks its audio generation helpers "early-stage experimental, subjected to breaking changes".
- **Copy text vs speech:** the chat bubble and history keep the text; the speech is the same words.
