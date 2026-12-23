# Rules for agents working on NovaAgent

NovaAgent is an Android (Kotlin/Compose) and later Apple (SwiftUI) app on a shared Rust core in `packages/` (Cargo workspace at the repo root). The design is Stitch project `5691860027293433438`.

The app was called Draco before. The designs still say "Draco": always write "NovaAgent" in the app. The logo is `designs/logo.jpg` (Stitch file `node_16665601965545526378`; the download script doesn't fetch it).

## Building a screen
1. **Always download the screen again right before building it.** The owner keeps changing the design, so never build from an older copy:
   `python3 scripts/stitch-dl.py 5` (screen number such as `5` or `7e`; no number downloads all). Files go to the `designs/` folder, which is local only (git ignores it; never commit it), with the design system in `designs/design.md`. Read designs only from there, and never edit them by hand: change them in Stitch and download again.
2. If the new copy changes a screen that is already built, update that screen too.
3. Work on one screen at a time. Use a separate worktree for work that is independent of other work in flight (owner decision 2026-12-22: several at once is fine). Never share a worktree between two agents.
4. `agy` writes the code. Claude writes the brief, reviews, builds, and tests on the phone.
5. Test on the phone first. Unit tests come later, when the owner asks.

## Code
- Use `NovaColors`, `NovaType` and `NovaGlow` from `ui/theme/NovaDesign.kt`, and icons from `GlassIcons`. No new dependencies, except the ones listed in `docs/migration/rust-core.md` section 8 (UniFFI, JNA, rusqlite, reqwest, tokio, serde, sha2, tar, llama.cpp, including its `common` chat library and its `mtmd` media library through our own small C wrapper `nova_chat` (cmake and bindgen build tools)).
- Any rule that decides whether something runs, asks or is refused lives in `nova-policy` and nowhere else.
- Rust code: run from the repo root; `cargo fmt`, `cargo clippy -D warnings` and `cargo test` must pass before review.
- Never print or commit `.env`, keys, model files, `*.aar` or `.avm.json`.
- Mac app: `apps/apple/` (SwiftUI, Swift package, no Xcode project); build with `scripts/build-mac-app.sh`.

## On the phone
- Check that NovaAgent is the app on screen before every tap.
- Never tap Allow, Always or "Do it" in automated tests. Tap Deny or Cancel only.
- Don't change the default home app or device settings, uninstall apps, or type credentials.
- Only one agent uses the phone (Galaxy S22 Ultra) at a time. Tell the owner before and after.
- At night (22:00–08:00 phone time) people are sleeping: no phone test may make the phone ring or speak loudly. No alarm or timer requests ("set a timer", "wake me up"), no calls, no media playing. Use silent requests ("hi", "what is the time", "turn on the torch", "save a note") or test those tools on the Mac. (Owner, 2026-12-22.)

## Owner decisions
- **No router** (2026-12-22): the model finds tools with `search_tools` (read-only, runs without asking); there is no routing step. `search_tools` lives in `nova-policy` like every other tool.
- **The runtime is llama.cpp in the Rust core** (2026-12-22, `docs/superpowers/specs/2026-12-22-layered-core-llamacpp-design.md`): LiteRT-LM is removed; layers and rules are those in the spec; vision runs through Omni's projector (2026-12-24).
- **Default model: LFM3-Omni-2B Q4_0 with its projector** (2026-12-24, built-in `lfm3_omni_2b`, `docs/superpowers/specs/2026-12-24-omni-all-in-one-design.md`): one model hears, thinks, sees and speaks. It replaces LFM3-1.7B QAD Q4_0 (2026-12-23), which replaced Qwen3.5-2B Q4_0 (2026-12-22). Users still on the old default move to Omni; users who picked another model keep it. LFM3-1.7B and Qwen3.5 2B and 4B stay built-in text-only options; voice and images need Omni. Omni runs on the CPU (LFM3 on the S22 GPU gave 59/78 right first moves vs 76/78 on the CPU); the per-model GPU switch in Model settings stays.
- **Native tool calling** (2026-12-22, feature 35): llama.cpp's own chat code renders the prompt from the model's GGUF template, constrains tool calls with its grammar and parses them, through our C wrapper `nova_chat` in `packages/runtime-llamacpp/shim/`. There is no hand-written chat format; `format-qwen` is removed.
- **Stable system prompt** (2026-12-22, features 36 and 37): the system prompt holds today's date, not the time, so the model's memory can be reused between turns. The exact time comes from the read-only `get_time` tool. Nothing is added to the user's message: a time line there made the model answer the time instead of the user. The facts stay in the system prompt.
- **The brain runs on the phone.** One exception (2026-12-19, feature 28): one hosted model (Claude with the user's own key, or an OpenAI-compatible server), off by default, typed chat only. It runs the same tool loop under the same `nova-policy` rules; never an outside agent runner.
- **MCP server tools** (2026-12-19, `docs/features/tools.md`) always ask first and taint the turn.
- **Replies are in English only:** small on-device models are too weak in other languages.
- **No Hindi** (2026-12-21): the app listens and speaks in English only; no Hindi voice, no Hindi yes/no words. This replaces "Hindi speech uses Android's built-in voice".
- **Listening is English only. A model with its own voice listens and speaks itself; any other model uses the voice pack** (2026-12-24, `docs/superpowers/specs/2026-12-24-voice-engine-choice-design.md`; replaces "LFM3-Omni listens and speaks itself" of the same day). Voice settings → Voice engine: **Auto** (default) uses the model's own voice when it has one (`LlmModel.nativeVoice`, LFM3-Omni only), otherwise the voice pack; **Voice pack** always uses it. Native: the recording goes straight into the turn, with a short transcript pass for history, the bubble and spoken yes/no, and the reply is spoken whole once complete; the model loads with its projector. Voice pack: Moonshine listens (text only into the turn), Supertonic speaks sentence by sentence, downloaded only when asked; the main model loads text-only, and a photo reloads it with its projector. One engine at a time: going native releases Moonshine and Supertonic. Android's built-in voice fallback stays removed. Silero VAD and the "Hey Nova" keyword spotter are shared (sherpa-onnx runs them and the voice pack).
- **No location permission,** so no Wi-Fi name either.
- **Always ask first** before sending a message (except WhatsApp send and reply, for now), deleting a note, switching a system toggle, opening directions or acting in another app. Once a turn has read files, notes, notifications, the screen, the calendar or the web, every later action in it asks first too. The list is `TOOL_TABLE` in `packages/nova-policy/src/lib.rs`. An action the user saved with ✓✓ always allow skips the question, but only in a turn that has not read any of those.
- **WhatsApp send and reply run without asking, for now** (2026-12-22, feature 39): in every build, whatsapp.send and whatsapp.reply skip the confirm card, also in a tainted turn. Safety returns as send safety (`docs/features/safety.md`). Every other send still asks.
- **Chat and voice bubble are one assistant** (2026-12-20). Both send every request through the same turn loop (`TurnEngine`) with the same history and the same tool cards, and bubble turns are saved in chat history like typed ones. The bubble is voice only; the chat takes text and voice. No bubble-only command parser or second runner. This replaces "code first, Gemma for the rest" (feature 27).
- **The bubble is always there** (2026-12-20): it shows over every other app whenever NovaAgent is not in front, not only after NovaAgent opens an app, and NovaAgent keeps running in the background for it. Only dragging it onto the ✕ closes it, until the user next leaves NovaAgent.
- **In the voice bubble** (2026-12-17) the spoken command is the permission for ordinary taps, typing and scrolling in the app in front. Risky taps (send, pay, post, delete) get a confirm card like any other.
- **Confirm cards** (2026-12-20), in chat and bubble alike: ✓✓ always allow, ✓ allow once, ✗ no. A spoken yes or no counts the same as a tap. ✓✓ saves the tool and its target (message to Mom; a screen tap by app and button), and that same action then runs without asking, except in a turn that has read files, notes, notifications, the screen, the calendar or the web: there it still asks. The always-allow list lives in `nova-policy`.
- **Multi-part requests** (2026-12-20) run in the normal turn loop; each tool call asks or runs by `nova-policy` as usual.
- **Harmless actions run without asking:** alarm, timer, open an app, save a note, flashlight, and (2026-12-19, feature 30) screen brightness and media/alarm volume.
