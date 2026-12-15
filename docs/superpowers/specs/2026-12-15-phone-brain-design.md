# Phone Brain: on-device models as Draco's default brain

Date: 2026-12-15
Status: Approved by owner (2026-12-15). **Revised 2026-12-15 after the speed test: Qwen-only (see "Decision after speed test").** **Owner 2026-12-15: Phone brain replies in English only (Qwen 1.7B Hindi quality too low).**
Builds on: Stage 2 design (`2026-12-15-mobile-agent-stage2-design.md`). Changes its brain lineup.

## Why
The owner wants Draco to work **without agy by default**: offline, private and fast. agy (a cloud agent in Termux) is slow to first word (2.5–4 s), needs Termux setup and internet, and asks for permission often. Small on-device models answer quickly and can drive Draco's own tools.

## Owner decisions
- **Default brain = "Phone":** on-device models picked per task:
  - **Gemma 3 1B (instruct):** fastest; quick chat and answers in English.
  - **Qwen3 1.7B (instruct):** tool use and actions, plus Hindi, Hinglish and other non-English languages.
- **agy stays as an optional "Cloud agent" brain**, off by default. Everything built for it stays.
- **Draco tools replace agy's shell for common jobs.** No Termux is needed for the Phone brain.

## What the owner sees
- **Brain picker:**
  - **Phone (default)**
  - **Cloud agent (agy)**: hidden until enabled in Settings → Agent setup
  - Google's built-in on-device model (S26/AICore): used inside "Phone" as an extra fallback only when it's available
- Replies stream, cards and voice work exactly as now, and the router doesn't add any visible change.

## Routing (inside "Phone")
1. **The local command parser hits** (timer, call, open app…): run it instantly, with no AI.
2. **The request needs an action** (verbs like set/call/text/find/open/turn on/delete/remind/read file…, or a tool-shaped request) **or isn't plain English** (Devanagari, or a Hinglish word list): → **Qwen3 1.7B** with tool calling.
3. **Otherwise** (question/chat in English): → **Gemma 3 1B**. If Gemma's reply asks for an action, or is empty or garbled, the same request goes to Qwen3 once.
4. Only one model is loaded at a time: the last one used. Switching unloads the other, and the switch time is shown as "Loading…".
5. Context: the last 6 turns of the open chat thread (same rule as today).

## Draco-native tools (new, alongside the existing 15)
- `find_files(query, folder?, kind?)`: searches shared storage (Download, Documents, Pictures, DCIM, Music, Movies) by name, newest first, top 10. Results become file cards.
- `read_file(path)`: text, markdown and PDF text (first ~8 000 chars). Paths go through the existing shared-storage canonical gate.
- `device_info()`: battery %, charging, temperature, storage free, Wi-Fi SSID if permitted.
- `toggle(setting, on)`: wifi / bluetooth / dark_mode / mobile_data through **Shizuku** when Shizuku is installed and granted. Always shows a Confirm card. If Shizuku is unavailable, it opens the settings page instead.
- Safety:
  - `find_files`, `read_file` and `device_info` run without a card. They're read-only, limited to shared storage, and processed on the phone.
  - `toggle`, `message`, `call` and `delete_note` always confirm (Cancel primary, 600 ms guard).

## Models and runtime
- Downloaded once via the existing voice `ModelManager` (pinned SHA-256, resumable, atomic), from Hugging Face. Sizes: Gemma 3 1B ≈ 0.6–0.8 GB, Qwen3 1.7B ≈ 1.0–1.2 GB (4-bit).
- **Runtime chosen by a speed test (Step 1):** Google **LiteRT-LM** vs **llama.cpp (GGUF, Q4)**, both models, on the S22 Ultra (CPU and GPU where supported). Metrics are load time, time to first token for a 200-token prompt, and decode tokens/s.
- **Pick rule:** the faster time-to-first-token wins, as long as both models run on it and tool-calling output parses. Mixing runtimes is allowed only if one model isn't available on the faster runtime.
- Targets on the S22 Ultra, warm: first token < 1.0 s for a short question; ≥ 15 tokens/s (Gemma 3 1B) and ≥ 10 tokens/s (Qwen3 1.7B).

## Non-goals
- No large models (A3B/A4B MoE won't fit in RAM).
- No fine-tuning.
- No multi-step autonomous jobs like "organise my Downloads". That stays agy's job.

## Anti-goals
- Home/launcher slowdown: models load lazily on the first agent message.
- Silent actions beyond the read-only tools listed above.
- Memory pressure kills: unload the model when Draco is backgrounded for > 2 min.

## Left to the builder
The runtime JNI/AAR integration details, prompt templates, the exact quantisation files, and the router keyword lists (tested).

## Decision after speed test (owner, 2026-12-15)
Speed test (S22 Ultra, `.superpowers/phone-brain-bench-report.md`):
- **Qwen3 1.7B on LiteRT-LM GPU:** 634 ms first token (short question), 26 tok/s, tool calls parse.
- **Gemma 3 1B:** llama.cpp CPU gives 21.7 tok/s, but it ignores the tool-call format. The LiteRT build is licence-gated.

**Owner chose Qwen only, on one engine:**
- **Qwen3 1.7B on LiteRT-LM (GPU backend, CPU fallback)** handles everything: chat and tools.
- **Changes from the original design:**
  - No Gemma and no llama.cpp.
  - The router is reduced to: local parser → Qwen.
  - The model stays loaded while Draco is in the foreground, because warm load is 6.6 s and cold load 12 s. It still unloads after 2 min in the background.
  - Show "Loading the phone brain…" on the first message after a cold start.
- **Model:** `litert-community` Qwen3-1.7B `.litertlm` (dynamic wi4/afp32, ~977 MB). The exact file and SHA-256 are in the bench report.

## English only (owner, 2026-12-15)
Owner 2026-12-15: Phone brain replies in English only (Qwen 1.7B Hindi quality too low).
- In an on-phone test, Qwen3 1.7B answered a Hindi question wrongly.
- The system prompt now always asks for English replies. Hindi/Hinglish input is still sent to Qwen unchanged, and the reply comes back in English.
- There is no language routing. The per-script token estimate stays, because it is safer for pasted non-Latin text.
- This supersedes the Hindi/Hinglish routing and same-language replies described above.
