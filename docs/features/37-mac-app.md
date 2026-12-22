# Feature 37: NovaAgent for macOS (SwiftUI on the Rust core) — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

Status: **built** (2026-12-22; Mac test: pending). Branch: `macos` (from `main` at `96e003f`), worktree `../NovaAgent-macos`. Builder: `agy`. Claude writes the brief, reviews, builds and tests on the Mac (AGENTS.md).

**Goal:** A native macOS app, `NovaAgent.app`, that runs the same assistant as the Android app: the same Rust core (`nova-ffi`), the same turn loop (`TurnBrain`), the same ask-first rules (`nova-policy`), the same stores and downloads, with llama.cpp running the model on the Mac (Metal). This is phase 7 of `docs/migration/rust-core.md`, macOS first; iOS comes later on the same Swift package.

**There is no design yet.** The owner will add Stitch screens later. Until then build a clean, plain macOS look (standard SwiftUI controls, sidebar + detail, system colours, dark and light). Keep every view small and in its own file so it can be restyled when the design lands. Always write "NovaAgent", never "Draco".

**Why it's built this way:**
- **No Xcode project file.** A hand-written `.xcodeproj` is fragile for agents and noisy in git. The app is a Swift package (`apps/apple/Package.swift`) with an executable SwiftUI target, built with `swift build`, and `scripts/build-mac-app.sh` wraps the binary into `NovaAgent.app` (Info.plist, icon, skills, ad-hoc signature). An Xcode project can be added later for iOS / App Store.
- **One Swift package for both Apple apps.** `NovaCore` (generated UniFFI Swift + the static Rust library) is its own library target, so the iOS app later only adds a second executable/app target.
- **The core is unchanged.** Every Rust API the Mac needs already exists (`TurnBrain.run_turn`, `ModelSlot`, `ChatsStore`, `NotesStore`, `MemoryStore`, `TasksStore`, `TracesStore`, `NetClient`, `Core`). The Mac app is a host, like `apps/android/app/.../core/PhoneBrain.kt`: it implements `PhoneHost`, `SlotHost`, `TurnListener`, `TokenSink`.
- **Metal on the Mac.** `runtime-llamacpp/build.rs` already links `ggml-metal` and `ggml-blas` on macOS, and `arch::gpu_unsafe` only forces the CPU on Android. Task 2 checks Qwen3.5 (delta-net) gives correct text on Metal; if it doesn't, the same CPU rule is extended to macOS in `arch.rs` (one line, with a test).
- **Only tools the Mac can run are offered.** The host passes `TurnConfig.specs` = `all_tool_specs()` filtered by a Mac allow-list (below). Phone-only tools (calls, WhatsApp, notifications, screen control, flashlight, toggles) are simply not offered. No rule about *asking* lives in Swift: `run_step(…, require_confirm)` tells the host when to show a card, and that comes from `nova-policy`.

**Tech Stack:** Swift 6 / SwiftUI (macOS 15+), Swift Package Manager, UniFFI 0.33 Swift bindings, Rust `nova-ffi` built as a static library for `aarch64-apple-darwin` with `--features runtime-llamacpp`, llama.cpp at `8fc9d4a` (Metal).

## Layout

```
apps/apple/
  Package.swift                 products: NovaCore (library), NovaAgentMac (executable)
  Sources/
    NovaCoreFFI/                generated: nova_ffiFFI.h + module.modulemap (git-ignored)
    NovaCore/                   generated nova_ffi.swift (git-ignored) + small hand-written helpers
    NovaAgentMac/
      App/        NovaAgentApp.swift (@main), AppModel.swift (one core per process, like CoreHolder)
      Host/       MacHost.swift (PhoneHost), MacSlotHost.swift (SlotHost), Keychain.swift, MacTools/*.swift (one file per tool)
      Chat/       ChatListView, ChatView, MessageBubble, ToolCardView, Composer, ChatViewModel
      Models/     ModelsView, ModelsViewModel (download, pick, load state)
      Notes/      NotesView, MemoryView
      Settings/   SettingsView (Settings scene, ⌘,)
  Resources/      Info.plist template, AppIcon (from designs/logo.jpg at build time, not committed)
  Tests/NovaAgentMacTests/  (only when the owner asks; not in this plan)
scripts/
  build-core-apple.sh           cargo build (aarch64-apple-darwin, release, runtime-llamacpp) + uniffi-bindgen --language swift
  build-mac-app.sh              build-core-apple.sh → swift build -c release → apps/apple/build/NovaAgent.app
```

Generated files are not committed: add `/apps/apple/Sources/NovaCoreFFI/*.h`, `/apps/apple/Sources/NovaCoreFFI/module.modulemap`, `/apps/apple/Sources/NovaCore/nova_ffi.swift`, `/apps/apple/build/`, `/apps/apple/.build/` to `.gitignore`.

Data folder: `~/Library/Application Support/NovaAgent/` (`notes.db`, `memory.db`, `tasks.db`, `chats.db`, `traces.db`, `models/llm_<id>/…`). Secrets (Claude key, OpenAI-compatible key, Brave token) in the macOS Keychain, passed into the core per call exactly like Android; never written to disk by Rust or Swift.

## Mac tools (first cut)

| Tool | Mac implementation | Asks? (from `nova-policy`, not Swift) |
|---|---|---|
| `search_tools`, `device_info` | core / `ProcessInfo`, `Host` | no |
| `note`, `list_notes`, `delete_note`, `forget` | `NotesStore` / `MemoryStore` (same as Android) | per policy |
| `web_search`, `fetch_page` | `NetClient` (same as Android) | per policy |
| `open_app` | `NSWorkspace` open by name; `apps()` lists `/Applications`, `/System/Applications`, `~/Applications` `.app` bundles | no |
| `open_link` | `NSWorkspace.open(url)` (http/https only) | per policy |
| `set_timer`, `remind` | `UNUserNotificationCenter` local notification (asks for notification permission on first use) | per policy |
| `schedule_task` | `TasksStore` + a timer while the app runs (no background agent in this plan) | per policy |
| `find_files`, `read_file`, `open_file`, `create_file` | `FileManager` limited to `~/Documents`, `~/Desktop`, `~/Downloads` | per policy |
| `send_email` | `mailto:` compose in Mail (never sends by itself) | asks |
| `skill_read` | bundled `packages/skills/` copied into the app's Resources | per policy |

Not offered on Mac in this plan: `phone_call`, `message`, `send_whatsapp`, `read_whatsapp_chat`, `read_notifications`, `reply_notification`, `read_screen`, `use_app`, `screen_confirm`, `flashlight`, `toggle`, `set_alarm`, `navigate`, `compare_routes`, `open_settings`, `display_sound`, `media`, `play_youtube`, `search_youtube`, `add_event`, `read_calendar`. Calendar (EventKit), volume/brightness and media come in a later feature once the basics work. `run_screen_task` returns `None`.

## Global Constraints

- AGENTS.md applies. No new dependencies: Swift uses only the SDK (SwiftUI, AppKit, Foundation, Security, UserNotifications) and the generated UniFFI bindings. No SwiftPM packages from the internet.
- `nova-policy` untouched in this plan. Swift never decides run / ask / refuse; it shows a card exactly when `run_step` gets `require_confirm = true`.
- Confirm cards: **✓ allow once** and **✗ no**. ✓✓ always allow is not shown yet: the saved always-allow list is not in `nova-policy` today (the Android `always_allow` key is retired), and it must not be built in Swift. Leave a `// TODO(always-allow): needs nova-policy` at the card.
- Chat only (typed). Voice (Moonshine / Supertonic) is a later feature. No bubble on Mac.
- Hosted model (feature 28): off by default, typed chat only, same `FfiHostedConfig` path as Android.
- Replies in English only (the prompts already say so; don't change them).
- Rust: if any Rust file changes, from the repo root `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace` must pass, plus `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp cargo clippy -p runtime-llamacpp --features native --all-targets -- -D warnings`. `scripts/build-core-android.sh` must still build (the Android app must not break).
- Toolchain PATH: `$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin`. llama.cpp checkout: `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp` (never edit it).
- Swift: `swift build` must finish with **no warnings** in hand-written code (Swift 6 strict concurrency). The UniFFI foreign-trait callbacks arrive on Rust worker threads: hop to `@MainActor` for UI state; never block the main thread waiting on Rust (see `docs/features` fix-main-thread-freeze and `RustSync.kt` for why).
- Commit after each task on `macos`. Never push, merge or touch `main`. Never commit model files (`*.gguf`), generated bindings, `designs/`, keys, `.env`, `*.aar`, `.avm.json`.
- `agy` does not drive the Mac UI for testing; Claude does that after review.

## Review Focus

1. **Main-thread freeze:** a Rust callback (`run_step` waiting for a card answer, `SlotHost`) must never wait on the main thread while the main thread waits on Rust. Turns run on a background `Thread`/`Task.detached`; cards are answered through a continuation/semaphore filled from the UI.
2. **Confirm cards:** every `require_confirm = true` shows a card and waits; ✗ or closing the window returns `Declined`; a timeout returns `TimedOut`. Nothing runs before ✓.
3. **Files tools** never leave the three allowed folders (resolve symlinks and `..` before checking).
4. **Secrets** only in the Keychain; never in logs, traces or `UserDefaults`.
5. **Delta-net on Metal** gives correct text (Task 2), else CPU.

---

### Task 1: Build the core for macOS and generate Swift bindings

**Files:** Create `scripts/build-core-apple.sh`, `apps/apple/Package.swift`, `apps/apple/Sources/NovaCore/NovaCore.swift` (a tiny hand-written file so the target is never empty), modify `.gitignore`.

- [x] **Step 1:** `scripts/build-core-apple.sh` (mirror `build-core-android.sh`): `cargo build --release -p nova-ffi --features runtime-llamacpp --target aarch64-apple-darwin`; then `cargo run -p nova-ffi --features bindgen-cli --bin uniffi-bindgen -- generate --library target/aarch64-apple-darwin/release/libnova_ffi.dylib --language swift --out-dir <tmp>`; move `nova_ffi.swift` → `Sources/NovaCore/`, `nova_ffiFFI.h` → `Sources/NovaCoreFFI/include/`, write `module.modulemap` there (rename the generated `nova_ffiFFI.modulemap`). Copy `libnova_ffi.a` to `apps/apple/build/lib/`.
- [x] **Step 2:** `Package.swift` (swift-tools 6.0, `.macOS(.v15)`): system/C target `NovaCoreFFI`, target `NovaCore` (depends on it, `linkerSettings`: `-L build/lib`, `-lnova_ffi`, `c++`, frameworks `Metal`, `MetalKit`, `Foundation`, `Accelerate`, `Security`, `SystemConfiguration`), executable `NovaAgentMac` (depends on `NovaCore`). If `unsafeFlags` blocks the build, use a `.binaryTarget` xcframework made with `xcodebuild -create-xcframework -library … -headers …` instead, and note which under "## Builder notes".
- [x] **Step 3:** A throwaway `main` in `NovaAgentMac` that calls `Core().decide(tool: "set_alarm", …)` and `Core().decide(tool: "send_email", …)` and prints both → `Run` and `AskFirst`. `swift run NovaAgentMac` prints them.
- [x] **Step 4:** `swift build` clean, `scripts/build-core-android.sh` still builds. Commit `Apple: build the Rust core and Swift bindings for macOS`.

### Task 2: llama.cpp on Metal for Qwen3.5

**Files:** maybe `packages/runtime-llamacpp/src/arch.rs`.

- [x] **Step 1:** Run the existing native ignored tests on the Mac with the GPU path: `LLAMA_CPP_DIR=… NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/Qwen3.5-4B-Q4_0.gguf cargo test -p runtime-llamacpp --features native -- --ignored --test-threads=1`. Record pass/fail and decode speed (Metal vs `cpu_only`) under "## Builder notes".
- [x] **Step 2:** Only if Metal gives wrong text for delta-net: change `gpu_unsafe` to `cfg!(any(target_os = "android", target_os = "macos"))` with a unit test, and run all Rust checks. Commit `runtime-llamacpp: …` (or skip the commit when nothing changed).

### Task 3: App shell and one core per process

**Files:** `App/NovaAgentApp.swift`, `App/AppModel.swift`, `Settings/SettingsView.swift`, `scripts/build-mac-app.sh`, `Resources/Info.plist`.

- [x] **Step 1:** `@main` SwiftUI `App` with a `WindowGroup` (`NavigationSplitView`: sidebar = chat list + "Models", "Notes", "Memory"; detail = the selected screen) and a `Settings` scene. Window title "NovaAgent". Min size 800×560.
- [x] **Step 2:** `AppModel` (`@MainActor @Observable`, created once): opens the stores under Application Support, makes `Core` (policy, prompts, specs), `TurnBrain`, `NetClient`, `TracesStore`, the `ModelSlot` with `MacSlotHost`. Store open errors show a message and **never delete a file** (rust-core.md section 7).
- [x] **Step 3:** `scripts/build-mac-app.sh`: runs `build-core-apple.sh`, `swift build -c release --package-path apps/apple`, assembles `apps/apple/build/NovaAgent.app` (`Contents/MacOS/NovaAgent`, `Info.plist` with `CFBundleIdentifier com.prajanova.agent`, `CFBundleName NovaAgent`, `LSMinimumSystemVersion 15.0`; `Resources/skills/` from `packages/skills/`; `AppIcon.icns` made with `sips` + `iconutil` from `designs/logo.jpg` when it exists), then `codesign --force --deep -s - NovaAgent.app`.
- [x] **Step 4:** `open apps/apple/build/NovaAgent.app` shows the empty window. Commit `Mac: app shell`.

### Task 4: Models — download, pick, load

**Files:** `Models/*`, `Host/MacSlotHost.swift`.

- [x] **Step 1:** Same built-in list as Android (`apps/android/app/.../core/LlmModel.kt`, `BuiltInModels`: Qwen3.5 2B Q4_0 default, Qwen3.5 4B). Copy ids, URLs and SHA-256 exactly. If the list can move into Rust cheaply (one function in `nova-ffi` returning the built-ins), prefer that and make Kotlin use it too, but only if Android keeps building and behaves the same; otherwise copy and note it.
- [x] **Step 2:** Download with `NetClient` + `DownloadListener` (progress, cancel, resume, SHA-256), into `models/llm_<id>/`.
- [x] **Step 3:** `MacSlotHost` implements `SlotHost` (model file, memory gate using `ProcessInfo.physicalMemory`, state → `@MainActor` UI). Background unload: on app hide/deactivate, call `on_background`; on activate `on_foreground` (same as Android).
- [x] **Step 4:** Models screen: list, size, progress bar, "Use this model", current state (not loaded / loading / ready / error). Commit `Mac: models`.

### Task 5: Chat — one turn loop, streaming, confirm cards

**Files:** `Chat/*`, `Host/MacHost.swift`, `Host/MacTools/*.swift`.

- [x] **Step 1:** `MacHost: PhoneHost` mirroring `core/PhoneBrain.kt`: `now_local` (same format as Android), `apps`, `options`, `model_id`, `known_context` (facts from `MemoryStore` via the core's fact functions, like `FactFinder.kt`), `run_step` → dispatch to one file per tool in `MacTools/` (table above; unknown tool → error result), `run_screen_task` → `nil`, `after_turn`, `trace`.
- [x] **Step 2:** `ChatViewModel`: starts each turn with `TurnBrain.run_turn` off the main thread, `TurnListener` events → message text (streamed), status line, error with retry. Stop button → `TurnHandle.cancel()`. History from / saved to `ChatsStore` like `ChatPersistence.kt`.
- [x] **Step 3:** `ToolCardView`: shown when `run_step` has `require_confirm`; shows the tool and its arguments in plain words; ✓ allow once / ✗ no; the waiting `run_step` resumes with the answer (Review Focus 1–2).
- [x] **Step 4:** Chat list in the sidebar: new chat (⌘N), search, delete (asks with a dialog first). Composer: Return sends, Shift-Return new line. Markdown in replies via `AttributedString(markdown:)`.
- [x] **Step 5:** Build the app. Commit `Mac: chat on the shared turn loop`.

### Task 6: Notes, memory, settings

**Files:** `Notes/*`, `Settings/*`, `Host/Keychain.swift`.

- [x] Notes and memory lists (view, delete with a confirm dialog). Settings: theme follows the system; Brave token, hosted model (provider, URL, key, model; off by default) stored in the Keychain; context size per model like Android. Commit `Mac: notes, memory, settings`.

### Task 7: Docs

- [x] `docs/features/README.md`: add row 37. This file: Status → **built**, "Mac test: pending". `README.md`: a "Mac app" section with `scripts/build-mac-app.sh`. `docs/migration/rust-core.md` section 3: the Apple app lives in `apps/apple/` (not `apple/`). AGENTS.md: add a line under "Code": "Mac app: `apps/apple/` (SwiftUI, Swift package, no Xcode project); build with `scripts/build-mac-app.sh`." Commit `Docs: Mac app`.

### Task 8 (Claude, not agy): Review and Mac test

- [ ] Review against Review Focus. Build with `scripts/build-mac-app.sh`, open the app, and check: "set a timer for 1 minute" runs without a card and the notification fires; "email bob@example.com hi" shows a card (tap ✗ only); "read my notes then search the web for X" shows a card for the search (✗); a reply streams; Stop cancels; a chat survives quitting and reopening.

## Builder notes

- **Task 1 (`Package.swift`):** Used `.unsafeFlags(["-L", "build/lib", "-lnova_ffi"])` in `NovaCore` rather than an xcframework; SwiftPM builds and links cleanly in the root package with Swift 6.4.4. Added a tiny `Sources/NovaCoreFFI/empty.c` so SwiftPM accepts `NovaCoreFFI` as a C target exporting `include/nova_ffiFFI.h` and `include/module.modulemap` (which declares `module nova_ffiFFI`). No Swift compiler warnings; `ld` emits version warnings because `libnova_ffi.a` was built with the host SDK (27.0/27.3) while `Package.swift` targets `.macOS(.v15)`.
- **Task 1 smoke test:** `swift run --package-path apps/apple NovaAgentMac` printed `set_alarm -> run` and `send_email -> askFirst`. `scripts/build-core-android.sh` also succeeded.
- **Task 2 (Metal vs CPU on `Qwen3.5-4B-Q4_0.gguf`):**
  - Existing ignored tests in `runtime-llamacpp` pass `cpu_only = true` (`load_opts(2048, true)`): all 10 `NOVA_TEST_GGUF` tests passed (`arch::real_file::reads_real_gguf` requires `NOVA_GGUF` instead of `NOVA_TEST_GGUF`). **CPU:** `load_ms=1288–1410`, prefill `54.4–65.2 tok/s` (prompt 326–376), decode `17.6–23.4 tok/s`.
  - **Metal (GPU)** tested via `NovaCore.ModelSlot` (`cpu_only = false`, `ctx=8192`): `backend=GPU`, `load_ms=7312`. Tool call (`prompt_tokens=306`): prefill `241.9 tok/s`, decode `29.7 tok/s`, reply `<tool_call>\n{"name":"set_timer","arguments":{"seconds":60,"label":"60 second timer"}}\n</tool_call>`. Plain text (`prompt_tokens=22`): prefill `207.5 tok/s`, decode `35.2 tok/s`, reply `"The capital of France is Paris."`.
  - Delta-net works correctly on Metal and is ~4× faster at prefill and ~1.5× faster at decode than CPU, so `arch.rs` was left unchanged and no Task 2 commit was made.
- **Task 3 (App shell):** Built and ad-hoc signed `apps/apple/build/NovaAgent.app` via `scripts/build-mac-app.sh` (did not launch/drive the Mac UI per constraints; `codesign --verify` passed). `designs/logo.jpg` is absent in this worktree so `AppIcon.icns` is skipped until present.
- **Task 4 (Models):** Copied the two built-in model entries (`qwen3_5_2b`, `qwen3_5_4b`) verbatim from `LlmModel.kt` into `BuiltInModels.swift` rather than adding a new `nova-ffi` export and modifying Android. `MacSlotHost` holds a lock-protected snapshot of the active model and context tokens so Rust callbacks (`modelFile`, `gate`, `scheduleUnload`) never block waiting on `@MainActor`. Available memory uses Mach `host_statistics64` (free + inactive + purgeable pages) alongside `ProcessInfo.processInfo.physicalMemory`.
- **Task 5 (Chat & Tools):** `MacHost.afterTurn` is currently a no-op so it does not compete with the active turn on the local `ModelSlot`; `MemoryStore` reading (via `core.factStems`), `forget`, and UI management work normally. `MacTools.loadSkills` skips skills whose `tools` list is empty after filtering to the Mac allow-list. `schedule_task` stores rows in `TasksStore` and fires a local notification via an in-process `Timer` while the app is running. `read_file` uses `PDFKit` and `create_file` renders PDFs with CoreGraphics (`CTFramesetter`). `Keychain.swift` was added in Task 5 so `web_search` and hosted config never read secrets from `UserDefaults`.
