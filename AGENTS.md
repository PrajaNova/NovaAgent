# Rules for agents working on NovaAgent

NovaAgent is a private AI assistant: the language model, listening and speaking run on the device, and it acts on the phone for the user. The app is one Flutter app, `apps/flutter/nova_app` (UI in `apps/flutter/nova_ui`), for Android, iOS and macOS, on one shared Rust core in `packages/`. Its `android/` folder holds the native Kotlin host (services, accessibility, voice, the Compose bubble); `apple/NovaHost/` holds the Swift host that the macOS and iOS runners share. What the product is for and who uses it: `PRODUCT.md`.

The app was called Draco before. Always write "NovaAgent".

## Design
- **The screens** are on the Claude Design canvas **"NovaAgent redesign"** (https://claude.ai/artifact/BNsRzPeW4KoqZhsTp1Fz8P). Every screen has a desktop and a phone version, on pages by user flow: 1 · First run, 2 · Ask and act, 3 · Voice and bubble, 4 · Screen control, 5 · Scheduled rules, 6 · Chats and memory, 7 · Settings.
- **The components** are in the **"NovaAgent design system"** artifact (https://claude.ai/artifact/1TEbsNMPemL7eRtZyyZNaW), which also holds the PrajaNova logo mark.
- **The rules** are in **`DESIGN.md`**: tokens in its frontmatter, with `.impeccable/design.json` as its companion file.

Owner decision 2026-12-24: Stitch is retired. Don't use `scripts/stitch-dl.py` or the old `designs/` folder. `designs/` stays local only and is never committed.

### Building a screen
1. **Read `DESIGN.md` again and open the screen on the canvas right before building it.** The owner keeps changing the design and another Claude edits the canvas, so never build from an older copy. Read the comments on that screen too.
2. If the canvas changes a screen that is already built, update that screen too.
3. Work on one screen at a time. Use a separate worktree for work that is independent of other work in flight (several at once is fine, owner 2026-12-22). Never share a worktree between two agents.
4. `agy` writes the code. Claude writes the brief, reviews, builds, and tests on the phone.
   - Launch it from its worktree with `agy --mode auto --print-timeout 0 --print="$(cat brief.txt)"`.
   - Attach the prompt with `--print=`, and never use `--dangerously-skip-permissions`.
5. Test on the phone first. Unit tests come later, when the owner asks.

### Editing the canvas
- **Saving:** pull the live files right before editing, and edit those live copies. Save only the changed files, against the live version, so a newer edit makes the save fail instead of being overwritten. If the save fails, read the files it names again.
- **Files:** screens are `.dc.html` files under `project/`, and `canvas.json` lists the boards and pages. Each phone version is `<Name>-m.dc.html`.
- **Links:** screens link with `<a href="<Name>.dc.html">`, and a phone screen links to the `-m` file. Never leave a link as `href="#"` when the screen it should open exists.
- **Content:** label sample data "Example", and write `[PLACEHOLDER]` for facts you don't know. No ads, no "Upgrade" buttons, no other companies' logos.

## Commands
Run Rust and `pnpm` commands from the repo root, which is the Cargo workspace root.

| Task | Command |
|---|---|
| Rust format check / lint / tests | `pnpm run core:fmt` / `core:lint` / `core:test`, which run `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings` and `cargo test --workspace` |
| One crate, one test | `cargo test -p nova-policy <test_name>` |
| Crate layering check | `cargo test -p nova-layers` |
| Android debug APK | `cd apps/flutter/nova_app && flutter build apk --debug`, then `adb install -r build/app/outputs/flutter-apk/app-debug.apk` |
| Android unit tests | `cd apps/flutter/nova_app/android && ./gradlew :app:testDebugUnitTest` |
| One Android test class | `./gradlew :app:testDebugUnitTest --tests 'com.prajanova.agent.app.WakeRouterTest'` |
| Android Rust libraries (arm64) | `scripts/build-core-android.sh` (cargo-ndk into `apps/flutter/nova_app/android/app/src/main/jniLibs`) |
| Mac app | `scripts/build-mac-app.sh` (`flutter build macos` in `apps/flutter/nova_app`), then `open apps/flutter/nova_app/build/macos/Build/Products/Release/NovaAgent.app` |
| iOS app (compile check) | `cd apps/flutter/nova_app && flutter build ios --simulator` (or `--no-codesign` for a device build) |
| Apple Rust core alone | `scripts/build-core-flutter-apple.sh [macos\|ios\|ios-sim\|all]` (Xcode's "Build Rust core" phase runs it on every build) |
| End-to-end tests (Appium) | `cd e2e && npm run test:android`. One spec: `npm run test:android -- --spec specs/android/smoke.spec.ts`. Setup is in `e2e/README.md` |
| Trace dashboard | `python3 apps/nova-dash/server.py` (or `pnpm run dash`) |

**Build environment:**
- **cargo:** Gradle's `buildRustCoreHost` task calls `cargo`, which isn't on the agent shell's PATH. Prefix Gradle with `PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$PATH"`; `rustup which cargo` shows the path.
- **cmake:** the APK and Apple builds also need `cmake` for llama.cpp. The Android SDK's `cmake/3.22.1/bin` works; `scripts/build-core-flutter-apple.sh` finds it there.
- **Android SDK and Flutter:** `apps/flutter/nova_app/android/local.properties` (git-ignored) holds `sdk.dir` and `flutter.sdk`; `flutter build apk` writes `flutter.sdk`, so run it (or `flutter pub get` in `nova_app`) once before calling Gradle directly.

**CI and releases:**
- Pushing a tag such as `v0.1.1` runs `.github/workflows/release-apk.yml`: tests, APK, GitHub release.
- `core.yml` runs fmt, clippy and tests on the Rust core.

## Architecture
**Rust core** (`packages/`, one Cargo workspace):
- **Core crates:** `nova-types` (shared types), `nova-ports` (the traits adapters implement), `nova-policy` (the safety rules) and `nova-brain` (prompts, skills, `search_tools`, and the turn loop in `src/turn/`: tools, confirm, taint, history, recall).
- **Adapters:** `runtime-llamacpp` (llama.cpp, with the C wrapper `nova_chat` in `shim/`), `runtime-hosted` (the optional hosted model), `runtime-fake` (for tests), `source-hf` (Hugging Face models), `nova-store` and `nova-net`.
- **`nova-ffi`** is the only crate that wires the adapters together. It exposes the core to Kotlin and Swift through UniFFI, and the Android build generates the Kotlin bindings into `apps/flutter/nova_app/build/app/generated/uniffi`.
- **`nova-layers`** is a test that enforces the layering:
  - `nova-brain` depends only on `nova-types`, `nova-policy` and `nova-ports`;
  - `nova-ports` depends only on `nova-types`;
  - no adapter depends on `nova-brain` or on another adapter;
  - only `nova-ffi` depends on adapters.

**Android host** (`apps/flutter/nova_app/android/app/src/main/java/com/prajanova/agent/`):
- `app/`: the activity (a `FlutterFragmentActivity`), the services, the wiring in `AppGraph.kt`, and the `nova/host` channel to the Flutter UI in `app/flutter/`.
- `core/`: the Kotlin side of the engine, models, stores and settings.
- `host/`: the phone tools the core calls.
- `platform/`: accessibility, apps and attachments.
- `voice/`: listening and speaking.
- `ui/`: the screens, with the theme in `ui/design/NovaDesign.kt`.

**Apple host** (`apps/flutter/nova_app/apple/`, shared by the `macos/` and `ios/` runners):
- `NovaHost/Channel/`: the `nova/host` channels and the bridges (`app.*`, `chat.*`, `models.*`, `hf.*`), with Android's wire shapes.
- `NovaHost/Engine/`: the engine (`NovaEngine`: stores, model slot, turn brain), `ChatController` (turns, confirm cards), `ModelsController`, `HfCatalog`, Keychain.
- `NovaHost/Tools/`: the Mac tools the core calls (notes, files, web, timers, email, ...).
- `NovaCore/` (git-ignored): the built `libnova_ffi.a` per SDK and the UniFFI Swift bindings, from `scripts/build-core-flutter-apple.sh`. `NovaCore.xcconfig` links them. A new Swift file must be added to both Runner targets in Xcode.
- Phone-only methods and topics (`perm.*`, `screen.*`, `rules.*`, `voice.*`, bubble, wake word, contacts, attachments) return `{supported:false}`.

**Skills** are Markdown routines in `packages/skills/`. They are copied into the APK's `assets/skills/` and the Apple app bundle's `Resources/skills/` at build time.

## Code
- Use `NovaColors`, `NovaType` and `NovaGlow` from `ui/design/NovaDesign.kt` (their values come from `DESIGN.md`), and icons from `GlassIcons`.
- No new dependencies beyond UniFFI, JNA, rusqlite, reqwest, tokio, serde, sha2, tar and llama.cpp. llama.cpp includes its `common` chat library, used through `nova_chat`, with the cmake and bindgen build tools.
- Any rule that decides whether something runs, asks or is refused lives in `nova-policy` and nowhere else.
- Rust: `cargo fmt`, `cargo clippy -D warnings` and `cargo test` must pass before review.
- Never print or commit `.env`, keys, model files, `*.aar` or `.avm.json`. The optional `.env` holds `brave_token` for web search. It is built into the APK, so don't share an APK built with your own key.
- Four skills (`documents`, `messaging`, `research`, `summarize_content`) are adapted from Mika (Apache-2.0). Keep its licence and notice with any copy of the app.

## On the phone
- Check that NovaAgent is the app on screen before every tap.
- Never tap Allow, Always or "Do it" in automated tests. Tap Deny or Cancel only.
- Don't change the default home app or device settings, uninstall apps, or type credentials.
- Only one agent uses the phone (Galaxy S22 Ultra) at a time. Tell the owner before and after.
- **At night (22:00–08:00 phone time) people are sleeping** (owner, 2026-12-22):
  - no phone test may make the phone ring or speak loudly;
  - no alarm or timer requests ("set a timer", "wake me up"), no calls, no media playing;
  - use silent requests ("hi", "what is the time", "turn on the torch", "save a note"), or test those tools on the Mac.

## Owner decisions

**Design and models**
- **New design: `DESIGN.md` and the Claude Design canvas** (2026-12-24): the whole UI is redesigned fresh, in a light "Morning Glass" look in PrajaNova's colours. It replaces the Stitch screens.
- **The runtime is llama.cpp in the Rust core** (2026-12-22): LiteRT-LM is removed. Vision is paused until an mmproj adapter exists.
- **Default model: LFM3-1.7B QAD Q4_0** (2026-12-23, built-in `lfm3_1_7b`):
  - It replaces Qwen3.5-2B Q4_0. Users still on the old default move to LFM3; users who picked another model keep it. Qwen3.5 2B and 4B stay built-in options.
  - On the S22, the GPU path gave 59/78 right first moves vs 76/78 on the CPU. The cause: llama.cpp's OpenCL Q4_0 matrix multiply is wrong on the S22's Adreno 730 (perplexity 27.4 vs 21.0 on the CPU). On the S26 Ultra's Adreno 840 it is right.
- **CPU or GPU is the user's choice** (2026-12-24):
  - The code forces no model and no GPU onto the CPU.
  - Model settings warns that on some phones, such as the S22, the GPU gives worse answers.
  - The `GGML_OPENCL_OPFILTER=GATED_DELTA_NET` setting stays, so Qwen3.5 on the S22 GPU is correct, though slow.
- **The brain runs on the phone.** One exception (2026-12-19): one hosted model (Claude with the user's own key, or an OpenAI-compatible server), off by default, typed chat only. It runs the same tool loop under the same `nova-policy` rules; never an outside agent runner.
- **English only** (2026-12-21): replies, listening and speaking are in English only; no Hindi. Moonshine listens and Supertonic 3 speaks.
- **No location permission,** so no Wi-Fi name either.

**Prompt and tools**
- **Tool router** (2026-12-25): a small classifier in `nova-brain` finds the right tools before the main model answers, and adds them to the tools in the system prompt. This replaces the 2026-12-22 "No router" decision. The router only suggests tools, `search_tools` stays as the fallback, and every rule about running or asking stays in `nova-policy`. Training is in `tools/router/`.
- **Native tool calling** (2026-12-22): llama.cpp's own chat code renders the prompt from the model's GGUF template, constrains tool calls with its grammar and parses them, through `nova_chat` in `packages/runtime-llamacpp/shim/`. There is no hand-written chat format.
- **System prompt** (2026-12-25, replaces "Stable system prompt" of 2026-12-22): the router's tools are part of the system prompt, so it changes when they change and the model reads the prompt again (on the S22 CPU, about 9–12 s to a reply instead of 2–3 s). The owner accepted this for the accuracy; making it faster is open work. The prompt still holds today's date, not the time: the exact time comes from the read-only `get_time` tool. Nothing is added to the user's message.
- **MCP server tools** (2026-12-19) always ask first and taint the turn.
- **Multi-part requests** (2026-12-20) run in the normal turn loop; each tool call asks or runs by `nova-policy` as usual.

**Asking first**
- **Always ask first** before sending a message (WhatsApp included), deleting a note, switching a system toggle, opening directions or acting in another app.
  - Once a turn has read files, notes, notifications, the screen, the calendar or the web, every later action in it asks first too.
  - The list is `TOOL_TABLE` in `packages/nova-policy/src/lib.rs`.
  - An action the user saved with ✓✓ always allow skips the question, but only in a turn that has not read any of those.
- **Every send asks first, WhatsApp included** (2026-12-25): this replaces the 2026-12-22 WhatsApp exception. Reading and summarizing (notifications, WhatsApp, files, notes) never ask; sending and deleting always do. ✓✓ for WhatsApp saves the contact. A turn goes on after a read result is shown, so "read my notifications and reply to Rahul" runs both steps, and the reply asks.
- **Confirm cards** (2026-12-20), in chat and bubble alike: ✓✓ always allow, ✓ allow once, ✗ no.
  - A spoken yes or no counts the same as a tap.
  - ✓✓ saves the tool and its target (message to Mom; a screen tap by app and button). The always-allow list lives in `nova-policy`.
- **Harmless actions run without asking:** alarm, timer, open an app, save a note, flashlight, screen brightness and media/alarm volume.

**Chat, bubble and rules**
- **Chat and voice bubble are one assistant** (2026-12-20):
  - Both send every request through the same turn loop (`TurnEngine`) with the same history and tool cards, and bubble turns are saved in chat history.
  - The bubble is voice only; the chat takes text and voice.
  - No bubble-only command parser or second runner.
- **The bubble is always there** (2026-12-20): it shows over every other app whenever NovaAgent is not in front, and NovaAgent keeps running in the background for it. Only dragging it onto the ✕ closes it, until the user next leaves NovaAgent.
- **In the voice bubble** (2026-12-17), the spoken command is the permission for ordinary taps, typing and scrolling in the app in front. Risky taps (send, pay, post, delete) get a confirm card.
- **Scheduled rules use the same turn loop as chat** (2026-12-24):
  - "Do a task" rules let the model find and run tools itself. For now, every tool the model calls runs with no `nova-policy` check, so nothing ever asks. Web searches stay locked to the rule's own request text.
  - One exception (2026-12-25): a scheduled run can never create, change or delete rules. `schedule_task`, `change_rule` and `delete_rule` are refused there (`decide_task_rule_step` in `nova-policy`), so a web page or a model mistake can't edit the user's rules. In chat they still work, with a confirm card.
  - "Write a reply" rules use a reply-writer prompt with up to the last 10 messages of the chat, and code sends the reply to the saved contact.
