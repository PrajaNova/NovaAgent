# Migration: native UI (Kotlin + Swift) on a shared Rust core

Status: plan, 2026-12-18. Owner decision: keep Kotlin/Compose for Android, add SwiftUI for iOS and macOS, and move the shared logic into one Rust core.

## 1. The goal in one picture

```
 Android app (Kotlin)          iOS + macOS app (Swift)
 Compose UI                    SwiftUI
 Android-only features         Apple-only features
 (no model engine in Kotlin)   (no model engine in Swift)
        \                         /
         \   UniFFI bindings     /        generated, never edited by hand
          \                     /
           Rust core: brain, ask-first rules, parsers, prompts,
           storage, web, model downloads, llama.cpp runtime
```

- **Rust core** holds every rule that must be the same on every system. It never calls an OS API itself.
- **Each app** draws its own screens and owns what only its OS can do.
- **UniFFI** (Mozilla's binding generator) turns one Rust crate into a Kotlin library and a Swift package. Rust `async fn` becomes a Kotlin `suspend fun` and a Swift `async` function.
- When the core needs the phone (set an alarm, read a contact), it calls a **host trait**. A host trait is an interface that Rust defines and Kotlin or Swift implements. On-device model execution runs inside the Rust core through llama.cpp (LiteRT-LM was removed; see `docs/superpowers/specs/2026-12-22-layered-core-llamacpp-design.md`).

Why not Flutter: we keep the 15k lines of Compose UI and all Android-only code, and the app keeps working after every step. Why not Kotlin Multiplatform: Rust also gives us one tested safety core, and the Apple side gets a plain Swift package.

## 2. What moves and what stays

| Today (`app/src/main/java/com/prajanova/agent/…`) | Goes to | Why |
|---|---|---|
| `agent/Tools.kt` (ToolSpec, ToolCall, Risk) | Rust `nova-types` | Shared plain types |
| Ask-first lists in `brain/PhoneBrain.kt:611-619`, `ui/home/HomeViewModel.kt:1711`, `Risk` in each tool spec, each tool's `needsConfirm` | Rust `nova-policy` | One table instead of four lists (audit findings 1–5) |
| `brain/ScreenTask.kt` risky-tap words | Rust `nova-policy` | Same rule for every screen-control host |
| `brain/ToolCallParser.kt`, `ToolWire.kt`, `ThinkFilter.kt`, `Prompts.kt` | Rust `nova-brain` | Pure text logic |
| `agent/LocalParser.kt`, `agent/ToolRegistry.kt`, the `spec`/`triggers`/`core` part of each `agent/tools/*.kt` | Rust `nova-brain` | Pure logic. The `prepare()` part that touches the phone stays as host code. |
| `brain/PhoneBrain.kt` (the turn loop), `agent/AgentEngine.kt` | Rust `nova-brain` | The heart of the app |
| `memory/FactFinder.kt`, `memory/ChatMemory.kt` | Rust `nova-brain` + `nova-store` | Logic + storage |
| `brain/llm/LocalLlm.kt` (interface), `ModelSlot.kt`, `MemoryGate.kt`, `GenTiming.kt` | Rust `nova-brain` (`llm` module) | Lease, evict and memory checks are shared rules |
| `brain/llm/LiteRtLlm.kt`, `NativeTools.kt` | **Removed** (replaced by Rust `runtime-llamacpp`) | LiteRT-LM was removed; llama.cpp runs in the Rust core on Android and Apple |
| `brain/models/LlmModels.kt`, `ModelRegistry.kt`, `voice/models/ResumableFetch.kt`, `ModelManager.kt` (download + verify + unpack) | Rust `nova-net` | Downloads, SHA-256, resume and tar safety |
| `agent/tools/BraveSearch.kt`, `PageFetch.kt` | Rust `nova-net` | HTTP is the same everywhere |
| `chats/`, `memory/MemoryDb.kt`, `notes/NotesDb.kt`, `notes/NotesRepository.kt`, `schedule/ScheduledTask.kt` (Room) | Rust `nova-store` (SQLite) | Same files, see section 7 |
| `skills/SkillCatalog.kt` | Rust `nova-brain`; skill text files move to `packages/skills/` | Both apps ship the same skills |
| `voice/VoiceController.kt` policy (spoken-confirm phrases, talk end phrases, barge-in gate, `SpeechText`) | Rust `nova-brain` (`voice` module), later | Shared rules; audio stays native |
| `voice/audio`, `voice/asr/WhisperStt.kt`, `voice/vad/SileroVad.kt`, `voice/tts/*` | **Stays Kotlin** for now | Mic, audio out and native engines. Revisit after phase 5. |
| `agent/NovaAccessibilityService.kt`, `agent/bubble/*`, `ui/bubble/*`, `agent/NovaNotificationListener.kt`, `agent/TurnService.kt`, `agent/exec/*`, Shizuku, `apps/`, `attach/AttachmentStore.kt`, `notes/Reminder*`, `schedule/TaskScheduler.kt`, `TaskWorker.kt`, `security/` | **Stays Kotlin** for good | Android-only. Apple doesn't allow most of it. |
| `ui/*` | **Stays Kotlin** | Native UI |
| `apps/AppIconLoader.kt`, `IconCoverage.kt`, `LaunchStats.kt`, the app-drawer state in `HomeViewModel` | **Deleted** | Launcher leftovers nobody reads (audit finding 17) |

## 3. Target repo layout

```
NovaAgent/
  Cargo.toml  Cargo.lock  rust-toolchain.toml   Rust workspace root
  package.json  pnpm-workspace.yaml             JS/TS workspace scripts (apps/*, e2e)
  packages/
    nova-types/
    nova-policy/
    nova-ports/
    nova-brain/
    nova-store/
    nova-net/
    nova-ffi/                the only crate UniFFI sees
    nova-layers/
    runtime-llamacpp/  runtime-hosted/  runtime-fake/  format-qwen/  source-hf/
    skills/                  skill text files, shared by both apps
  apps/
    android/                 Gradle root
      app/
      settings.gradle.kts  build.gradle.kts  gradle/  gradlew
    apple/                   Swift package (macOS app now; iOS later)
      Package.swift
      Sources/NovaCore/      generated Swift bindings + helpers
      Sources/NovaCoreFFI/   generated C header + modulemap
      Sources/NovaAgentMac/  SwiftUI macOS app
    nova-dash/               local Python live trace dashboard
  e2e/                       Appium 2 + WebdriverIO end-to-end tests
  scripts/
    build-core-android.sh    cargo ndk … → apps/android/app/src/main/jniLibs + generated Kotlin
    build-core-apple.sh      cargo build (aarch64-apple-darwin) + uniffi-bindgen → apps/apple/
    build-mac-app.sh         build-core-apple.sh → swift build -c release → NovaAgent.app
    stitch-dl.py
  docs/  designs/ (git-ignored)  AGENTS.md  README.md  FEATURES.md
```

Generated binding code (Kotlin and Swift) is **not committed**. The build scripts make it, and `.gitignore` lists it.
Apple bundle ID will be `com.prajanova.agent`.

## 4. Rust crates: one job each

Dependencies only point down. Nothing points up or sideways except where shown.

```
UI (Compose / SwiftUI)
  ──► nova-ffi  (composition root: picks adapters by Cargo feature, no logic)
        ──► nova-brain  ──► nova-policy ──► nova-types
              │
              └──► nova-ports ──► nova-types
        ──► adapters (each its own crate, implements one port):
              runtime-llamacpp, runtime-hosted, runtime-fake
              format-qwen, source-hf, nova-store (store-sqlite)
```

| Crate | One job | May depend on | Must not |
|---|---|---|---|
| `nova-types` | Plain data: `ToolSpec`, `ToolCall`, `Risk`, `ParamSpec`, `LlmTurn`, `LlmRequest`, error enums | `serde` | Any I/O |
| `nova-policy` | Decide "run, ask first, or refuse" for a tool call or a screen tap. Holds the one rule table and the taint rules. | `nova-types` | Any I/O, any async |
| `nova-ports` | Interfaces (traits) only: `ModelRuntime`, `ChatFormat`, `ModelSource`, `ToolHost`, `Store`, `TurnListener` | `nova-types` | Logic or I/O |
| `nova-brain` | Turn loop, `search_tools`, prompts, tool-call parsing, think filter, local parser, tool registry, skills, memory facts, model slot, memory gate | `nova-types`, `nova-policy`, `nova-ports` (nothing else in the workspace) | OS APIs, adapters, `nova-net`, `nova-store` |
| `runtime-llamacpp` | On-device llama.cpp adapter implementing `ModelRuntime` (pinned at `8fc9d4a`, OpenCL/KleidiAI); renders, constrains and parses with llama.cpp `common` through `nova_chat` | `nova-types`, `nova-ports`, llama.cpp, including its `common` chat library through our own small C wrapper `nova_chat` (`cmake` and `bindgen` build tools; spike results 2026-12-22) | `nova-brain` or another adapter |
| `runtime-hosted` | Hosted model adapter (Claude / OpenAI-compatible) implementing `ModelRuntime` | `nova-types`, `nova-ports`, HTTP libs | `nova-brain` or another adapter |
| `runtime-fake` | Test double implementing `ModelRuntime` | `nova-types`, `nova-ports` | `nova-brain` or another adapter |
| `source-hf` | Hugging Face GGUF `ModelSource` adapter (list, size probe, resumable download, SHA-256 check, unpack) | `nova-types`, `nova-ports`, `reqwest` (rustls), `tar`, `sha2` | `nova-brain` or another adapter |
| `nova-store` | SQLite (`store-sqlite`): chats, memory, notes, scheduled tasks. Owns the table layout and migrations. | `nova-types`, `rusqlite` (bundled) | Business rules |
| `nova-net` | HTTP: web search, page fetch with the local-address guard | `nova-types`, `reqwest` (rustls) | Business rules |
| `nova-ffi` | Composition root (`compose.rs`) and public API for the apps: UniFFI exports, the host traits, the async runtime | everything above (the only crate that depends on adapters), `uniffi`, `tokio` | Logic of its own. It only wires things together. |

Layer rules (enforced by `packages/nova-layers/tests/layers.rs` using `cargo metadata`):
- `nova-brain` may depend on `nova-types`, `nova-policy`, `nova-ports` and nothing else in the workspace.
- An adapter may depend on `nova-types`, `nova-ports` and its own libraries; never on `nova-brain` or another adapter.
- `nova-ffi` is the only crate that depends on adapters. Choosing one is a `[features]` entry plus one `match` in `compose.rs`.
- `nova-ports` depends only on `nova-types`.

Rules:
- Only `nova-ffi` mentions UniFFI. Every other crate is plain Rust with plain `cargo test`.
- Make a crate only when its phase starts. Don't create empty crates early.
- No `unsafe`, no `unwrap()` on input from the model, the user or the web.
- Every crate's tests run on the laptop with `cargo test`. No phone needed.

## 5. Kotlin packages after the move (`apps/android/app/src/main/java/com/prajanova/agent/`)

```
app/        NovaApp (was LauncherApp), MainActivity, AppGraph
core/       Glue to Rust: CoreHolder (one Core per process), Flow adapters for core events
host/       Kotlin implementations of the Rust host traits
  llm/      (removed with LiteRT-LM; replaced by Rust runtime-llamacpp)
  phone/    AndroidPhoneHost: runs prepared steps (alarms, intents, contacts, files, calendar)
platform/   Android-only features. Nothing here is shared.
  accessibility/  NovaAccessibilityService, screen reading and taps
  bubble/         BubbleController, ScreenCommandRunner
  notifications/  NovaNotificationListener
  shizuku/
  apps/           AppRepository, AppLauncher, AppSearch
  schedule/       TaskScheduler, TaskWorker, ReminderScheduler (exact alarms)
  attach/         AttachmentStore (Uri, PdfRenderer, ImageDecoder)
  security/       KeystoreSecretStore
voice/      Mic, Whisper, VAD, TTS, VoiceController (until its rules move to Rust)
ui/         One folder per screen
  design/   NovaDesign (NovaColors, NovaType, NovaGlow), GlassComponents, GlassIcons, Theme
  chat/  talk/  models/  settings/  library/  onboarding/  bubble/
```

Import rules (check them with a grep in review):
- `ui` may import `core`, `platform` and `voice`. Nothing imports `ui`.
- `voice` and `platform` never import `ui`. Today `VoiceController` imports `ui.home.PERMISSION_ARM_MS` and `ui.chat.Markdown`: move those into `voice/`.
- `host` implements traits from the generated bindings. It holds no rules of its own.

Split the three big classes by job while moving them:
- `HomeViewModel` → `ChatViewModel` (thread and streaming), `ToolCardQueue` (approval cards), `ChatPersistence` (save and open), `HomeVoiceHost`.
- `VoiceController` → `VoiceEngines`, `Listener`, `Speaker` (with barge-in). The controller keeps only state and policy calls.
- `BubbleController` → `ScreenCommandRunner` and the bubble host and state.

## 6. The bridge (UniFFI API sketch)

```rust
// nova-ffi: what the apps see. Names are a starting point, not final.
#[derive(uniffi::Object)]
pub struct Core { /* brain, store, net, policy */ }

#[uniffi::export(async_runtime = "tokio")]
impl Core {
    #[uniffi::constructor]
    pub fn new(config: CoreConfig, host: Arc<dyn PhoneHost>, llm: Arc<dyn LlmEngine>) -> Result<Arc<Self>, CoreError>;
    pub async fn start_turn(&self, chat_id: String, text: String, listener: Arc<dyn TurnListener>) -> Arc<TurnHandle>;
    pub fn decide(&self, call: ToolCall, ctx: TurnContext) -> Decision;   // nova-policy, also used by the bubble
    pub fn tap_risk(&self, label: String) -> TapRisk;                    // risky-tap words
    pub async fn chats(&self) -> Vec<ChatSummary>;
    // notes, memory, tasks, models, downloads …
}

#[derive(uniffi::Object)]
pub struct TurnHandle;               // cancel(), answer_card(card_id, approved)

#[uniffi::export(with_foreign)]      // Kotlin/Swift implement these
pub trait LlmEngine: Send + Sync {
    fn load(&self, path: String, opts: LlmOptions) -> Result<(), LlmError>;
    fn generate(&self, req: LlmRequest, sink: Arc<dyn TokenSink>) -> Result<(), LlmError>;
    fn cancel(&self);
    fn unload(&self);
}

#[uniffi::export(with_foreign)]
pub trait PhoneHost: Send + Sync {
    fn run_step(&self, step: PreparedStep) -> StepResult;   // alarms, intents, files, calendar …
    fn capabilities(&self) -> Capabilities;                 // what this OS can do
    fn now_local(&self) -> LocalTime;                       // clock and time zone come from the host
}

#[uniffi::export(with_foreign)]
pub trait TurnListener: Send + Sync { fn on_event(&self, e: TurnEvent); }
```

Decisions:
- **Capabilities.** The host reports what it can do, for example `screen_control`, `notifications` or `toggles`. The brain offers the model only those tools. iOS simply says no to screen control.
- **Errors** are UniFFI enums (`CoreError`, `LlmError`), never strings to parse.
- **Threads.** `LlmEngine::generate` blocks on a host thread and pushes tokens to `TokenSink`. The core calls it from `spawn_blocking`. If the chosen UniFFI version supports async foreign traits, switching later is fine; don't depend on it in phase 1.
- **One `Core` per process.** `CoreHolder` creates it in `NovaApp.onCreate`, the way `AppGraph.init` works today.
- **Secrets** (the Brave token) stay in each OS's key store. The host passes them in `CoreConfig`. Rust never writes them to disk.
- **Time.** The core works in `LocalDateTime` plus the zone name from the host. Alarms and reminders are armed by the host with the OS's exact alarm API (audit findings 10 and 11).

## 7. Moving storage without losing anyone's data

Room databases are plain SQLite files, so Rust can open the same files.

1. **One database at a time**, in this order: notes, memory, scheduled tasks, chats.
2. For each one: copy the table layout from Room's schema, turn on `exportSchema = true` first so the layout is in git, and write the same layout in `nova-store`.
3. In the release where Rust takes over a file, Kotlin stops opening it with Room in the same build. The two must never open one file at once.
4. `nova-store` reads `PRAGMA user_version` and Room's `room_master_table`. It upgrades from the last Room version with its own migration and leaves Room's table alone.
5. A test opens a real Room-made file (kept under `packages/nova-store/tests/fixtures/`) and checks that every row survives.
6. Never delete a database file on a failed migration. Show an error and keep the file.

DataStore settings (`settings/`, `launcher_settings`) stay in Kotlin. They are UI preferences, not shared logic. Keep the `launcher_settings` file name, or saved settings are lost.

## 8. Build and CI

**Allowed dependencies:**
- Rust core: `uniffi`, `rusqlite`, `reqwest`, `tokio`, `serde`, `sha2`, `tar`, and llama.cpp, including its `common` chat library through our own small C wrapper `nova_chat` (`cmake` and `bindgen` build tools; spike results 2026-12-22). LiteRT-LM is removed and replaced by llama.cpp in the Rust core.
- Android: `net.java.dev.jna:jna:<ver>@aar` (required by UniFFI Kotlin bindings).

**One-time tools on the Mac:**
- `rustup` (Homebrew's `rust` can't add Android or iOS targets): `brew uninstall rust && brew install rustup && rustup-init`.
- `rustup target add aarch64-linux-android aarch64-apple-ios aarch64-apple-ios-sim aarch64-apple-darwin`
- `cargo install cargo-ndk`
- NDK: already at `~/.avm/tools/android/37.2/sdk/ndk/27.1.12297006`.

**Android:**
- `scripts/build-core-android.sh` runs `cargo ndk -t arm64-v8a -o apps/android/app/src/main/jniLibs build --release -p nova-ffi --features runtime-llamacpp`.
- It then runs `uniffi-bindgen generate --language kotlin` into `apps/android/app/build/generated/uniffi/`.
- A Gradle task (`buildRustCore`) runs the script before `preBuild`, the same way `fetchSherpaAar` works today. The generated folder is added to the Kotlin source set.
- Only arm64 is built, matching `abiFilters`. Add `x86_64` only if an emulator is ever needed.
- The Kotlin bindings use JNA. Add `net.java.dev.jna:jna:<ver>@aar` and keep it in `proguard-rules.pro`. That is the one new Android dependency, and AGENTS.md must allow it.

**Apple:**
- `scripts/build-core-apple.sh` builds the static libraries for the three Apple targets.
- It runs `xcodebuild -create-xcframework` and generates the Swift files into `apple/Packages/NovaCore/`.

**CI (`.github/workflows/`):**
- A new `core.yml` runs `cargo fmt --check`, `cargo clippy -D warnings` and `cargo test` on every push.
- `release-apk.yml` installs rustup, the Android target and cargo-ndk before `./gradlew`.
- Apple CI comes in phase 7, on `macos-latest`.

## 9. Phases

Each phase ends with the app on the S22 and every test passing. Nothing from a later phase starts early. `main` always ships.

| # | Phase | Done when |
|---|---|---|
| 0 | **Fix the audit's must-fix findings 1–12 in Kotlin** (on `main`, separate from this branch) | The ask-first gaps are closed in the app people install |
| 1 | **Scaffold + policy.** Move the Gradle root to `apps/android/`. Create the Rust workspace with `nova-types`, `nova-policy` and `nova-ffi`. Get the Android build pipeline working. Port the ask-first table and risky-tap words. Kotlin calls `Core.decide()` and `tap_risk()`, and the four Kotlin lists and the `ScreenTask` word list are deleted. | `cargo test` passes, including a test that walks every tool. `./gradlew :app:testDebugUnitTest` passes. On the phone, "set an alarm" runs without a card, while "message Ravi", "take me to office" and a web search after "read my notes" all show a card. |
| 2 | **Pure brain pieces** to `nova-brain`: ToolCallParser, ToolWire, ThinkFilter, Prompts, LocalParser, tool specs and triggers, FactFinder, skills | **done:** `nova-brain` holds `tool_call_parser`, `tool_wire`, `think_filter`, `prompts`, `local_parser`, `app_search`, `native_tools`, `fact_finder`, `tool_specs`, `tool_registry`, `skills` (65 Rust tests pass). `packages/skills/` holds shared skill files and Gradle packs them into `assets/skills/`. Kotlin tools pull specs via `CoreHolder.spec(...)`, `ToolRegistry` and `SkillCatalog` delegate to Rust, and ported Kotlin tests were deleted. |
| 3 | **The turn loop.** `PhoneBrain` and `AgentEngine` move to Rust. `LiteRtLlm` (later removed and replaced by `runtime-llamacpp`) becomes the Kotlin `LlmEngine`, and each tool's `prepare()` becomes `PhoneHost.run_step`. ModelSlot and MemoryGate move too (fix audit finding 9 in the port). | **done:** `nova-brain::turn` (`TurnBrain`, `PhoneHost`, `TurnListener`, `TokenSink`, `TurnConfig`, `estimated_prompt_tokens`, `schedule_without_when`, taint/attachment LRU), `nova-brain::llm` (`ModelSlot`, `SlotLlmEngine`, `ModelEngine`, `SlotHost`, `memory_need`, `memory_check`, `below_min_ram`, `likely_too_big`; 7 new Rust tests pass), and `nova-ffi` (`TurnBrain`, `TurnHandle`, `ModelSlot`, `CancelToken`, foreign traits `ModelEngine`, `SlotHost`, `PhoneHost`, `TurnListener`, `TokenSink`) run the turn loop, model slot state machine, and memory gate in Rust. Kotlin `PhoneBrain`, `ModelSlot`, and `MemoryGate` are thin adapters; `LiteRtLlm` (later removed), `ScreenTask`, `AgentEngine` lifecycle plumbing, and tools' I/O stay in Kotlin. |
| 4 | **Storage** to `nova-store`, one database per step (section 7) | **done:** 4a (`notes.db`, `memory.db` → `NotesStore`, `MemoryStore`) and 4b (`tasks.db` with v1→v2 migration, `chats.db` with FK cascade → `TasksStore`, `ChatsStore`) moved to `nova-store`, exposed via `nova-ffi`, Room schemas exported under `apps/android/app/schemas/`, fixture + v1-upgrade + WAL + migration-safety tests in `nova-store`, `NotesDb`/`MemoryDb`/`ChatDb`/`ScheduledTaskDb` and Room/KSP dependencies deleted. |
| 5 | **Network** to `nova-net`: web search, fetch page, model and voice downloads | **done:** `nova-net` (`brave_search`, `page_fetch` with SSRF/DNS/redirect local-address guard and `http->https` upgrade, `resumable_fetch` with Range/If-Range `.part` resume and `X-Linked-Size` probing, `models` with SHA-256 verification and tar-slip-safe `.tar.bz2` extraction; 30 Rust tests pass) wired through `nova-ffi` (`NetClient`, `DownloadListener`, `FfiDownloadError`, `CancelToken`). `ResumableFetch.kt` deleted; `BraveSearch`, `PageFetcher`, `ModelManager`, and `LlmModels` delegate to `nova-net`; OkHttp and commons-compress removed from main dependencies. |
| 6 | **Kotlin clean-up.** Delete the launcher leftovers, put the packages in section 5's layout, split the three big classes | **6a done:** deleted `AppIconLoader`, `IconCoverage`, `LaunchStats` and `HomeViewModel`/settings launcher leftovers; renamed `LauncherApp` → `NovaApp` and `LiteRtLlm` → `LiteRtEngine` (later removed and replaced by `runtime-llamacpp`); moved main and test sources into section 5 packages; added `scripts/check-kotlin-imports.sh` (clean). **6b done:** `HomeViewModel` → `ChatViewModel` (turns and streaming) with `ChatCards`, `ChatThread` (thread state and card changes), `ReplyMarkdown` (streamed text and throttled parse), `ToolCardQueue`, `ChatPersistence` and `HomeVoiceHost`; `VoiceController` → state and policy with `VoiceEngines`, `Listener`, `Speaker`, `VoiceChatHost` and `SpokenPhrases`; `BubbleController` → bubble host and state with `ScreenCommandRunner`. Each class is under 600 lines, with no behaviour change. `RustSync` stays: the Rust worker blocks on Kotlin callbacks, and its park/idle lockstep is what keeps the `TestDispatcher` tests deterministic. |
| 7 | **Apple app.** SwiftUI for iOS and macOS on the same core: chat, talk, models, notes and settings. The engine is MLX or llama.cpp behind `LlmEngine`. | It runs on an iPhone and a Mac with the same ask-first behaviour, checked by the same Rust tests |

## 10. AGENTS.md changes (make them in phase 1)

- "NovaAgent is a Kotlin/Compose Android app" → "Android (Kotlin/Compose) and later Apple (SwiftUI) apps on a shared Rust core in `packages/` (Cargo workspace at the repo root)."
- "No new dependencies" → add: "except the ones listed in `docs/migration/rust-core.md` section 8 (UniFFI, JNA, rusqlite, reqwest, tokio, serde, sha2, tar)."
- New rule: "Any rule that decides whether something runs, asks or is refused lives in `nova-policy` and nowhere else."
- New rule: "Rust code: `cargo fmt`, `cargo clippy -D warnings` and `cargo test` must pass before review."
- "No worktrees" → "Worktrees only for the migration branch, one at a time."

## 11. Risks and open questions

- **Async foreign traits.** Check the UniFFI version you pin before using async host traits. The plan works with blocking calls on host threads.
- **JNA size.** It adds about 1 MB to the APK.
- **Native crashes.** A Rust panic must not cross the bridge. UniFFI turns panics into errors; keep `panic = "unwind"` in the release profile.
- **Two apps.** Each screen is built twice. Apple starts small (phase 7), and skips the bubble, screen control and notifications, which Apple doesn't allow.
- **Model engine on Apple.** llama.cpp in the Rust core (LiteRT-LM was removed; MLX remains an optional future adapter).
