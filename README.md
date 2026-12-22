# NovaAgent

A private AI assistant for Android. The language model and the speech recognition run on the phone itself, and the assistant can use the phone for you: open apps, set alarms, read files, draft messages and more.

It is an early version (0.1.0), developed and tested on a Galaxy S22 Ultra. See [FEATURES.md](FEATURES.md) for what works and what doesn't yet.

## Download

Get the latest APK from [Releases](https://github.com/PrajaNova/NovaAgent/releases), open it on your phone and allow installing from this source. If an older NovaAgent is installed, uninstall it first: each test build is signed with a different key. Test builds have web search turned off.

## Demo

Recorded on a Galaxy S22 Ultra, everything running on the phone. Tap a picture to play the video (with sound).

| Remember a fact, then ask about it by voice | Open YouTube and play music by voice |
|---|---|
| [<img src="docs/demo/memory-chat.jpg" width="240" alt="Talk mode: NovaAgent says it will remember that your favourite food is pizza">](docs/demo/memory-chat.mp4) | [<img src="docs/demo/youtube-voice.jpg" width="240" alt="YouTube opened by NovaAgent from a voice request">](docs/demo/youtube-voice.mp4) |

### Screens

From the app's designs; the text and model names in them are examples.

| Answers | Attachments | Asks before acting |
|---|---|---|
| <img src="docs/demo/screen-answer.jpg" width="240" alt="An answer with a comparison table"> | <img src="docs/demo/screen-attachments-in-composer.jpg" width="240" alt="A PDF and two photos attached to a message"> | <img src="docs/demo/screen-confirm-action.jpg" width="240" alt="A drafted text message waiting for Send or Cancel"> |
| **Models** | **Scheduled tasks** | **Saved chats** |
| <img src="docs/demo/screen-models.jpg" width="240" alt="The Models screen with downloads"> | <img src="docs/demo/screen-scheduled.jpg" width="240" alt="Scheduled tasks with a morning briefing"> | <img src="docs/demo/screen-sidebar.jpg" width="240" alt="The sidebar with saved chats"> |

## Features

The full list, with what is only a screen so far and what comes next, is in [FEATURES.md](FEATURES.md).

**Chat and models**
- Chat with a model that runs on the phone: Gemma 4 E2B by default, Qwen3 1.7B, or any `.gguf` model added by link.
- A model picker, model settings, and a memory check before a model loads.
- First-run setup: a welcome page, then choose a model to download.
- Chats are saved on the phone: reopen, continue, search, share or delete them.
- Memory of facts you tell it, which you can view and delete.
- Ask about photos, files and scanned paper (photos need a model that can see, such as Gemma 4 E2B).

**Voice**
- Speech recognition on the phone (Whisper) in English and Hindi.
- Spoken replies with Pocket TTS in English, Android's voice for Hindi.
- Talk mode for hands-free conversation.

**Phone actions** (the ones marked * ask for your approval first)
- Open apps, links and settings pages; control media; carry out a task inside another app* (in progress).
- Open the dialler; prepare a text or email*; reply to a notification*.
- Alarms, timers, reminders and calendar events; scheduled tasks*.
- Save and list notes; delete a note* or a remembered fact*.
- Find, open, read and create files; delete files*.
- Web search, read a web page, compare routes; open directions or a map search*.
- Battery, storage, Android version, flashlight; system toggles* with [Shizuku](https://shizuku.rikka.app/).
- Read recent notifications.

**Skills**: text files that teach it a routine: Bedtime, Documents, Find my file, Gmail, Maps, Messaging, Morning briefing, Research, Summarize content, WhatsApp and YouTube.

## What you need

- An arm64 phone with Android 12 or later. The default model, Gemma 4 E2B, is a 2.5 GB download and needs 8 GB of RAM. Qwen3 1.7B (977 MB) suits phones with 6 GB.
- JDK 17 and the Android SDK (API 36) to build.

## Build and install

```sh
cd apps/android && ./gradlew :app:assembleDebug
adb install -r apps/android/app/build/outputs/apk/debug/app-debug.apk
```

To publish a release, push a tag such as `v0.1.1`: the [Release APK](.github/workflows/release-apk.yml) workflow runs the tests, builds the APK and attaches it to a GitHub release. Running the workflow by hand makes a pre-release of the current commit.

The first build downloads the sherpa-onnx speech library and checks its SHA-256. If Gradle can't find the Android SDK, set `sdk.dir` in `local.properties`.

On first use, download a model from the Models screen. Voice models are separate downloads in the voice settings.

### Optional keys

Create a `.env` file in the project root. Git ignores it; never commit it.

| Key | Used for |
|---|---|
| `brave_token` | Web search (Brave Search). Without it, the rest of the app still works. |
| `sticth_key` | Downloading designs with `scripts/stitch-dl.py`. The spelling is what the script expects. |

`brave_token` is built into the APK, so don't share an APK built with your own key.

## Tests

```sh
cd apps/android && ./gradlew :app:testDebugUnitTest
```

## Privacy

- Chats are answered by the model on the phone.
- The app uses the internet for web search, opening web pages it was asked to read, and model downloads (Hugging Face and GitHub).
- Contacts, calendar, microphone, files, notifications and screen control each need their own Android permission.
- Preparing messages, deleting and controlling other apps ask for your approval first.

## Repository layout

```
apps/
  android/          Android Gradle root (Kotlin/Compose app)
  nova-dash/        Local Python live trace dashboard
packages/
  nova-types/  nova-policy/  nova-ports/  nova-brain/  nova-store/  nova-net/
  nova-ffi/  nova-layers/
  runtime-llamacpp/  runtime-hosted/  runtime-fake/  format-qwen/  source-hf/
  skills/           Shared skill Markdown files (not a Cargo crate)
e2e/                Appium 2 + WebdriverIO end-to-end tests
scripts/            Build and check scripts
docs/               Feature designs, migration notes, and plans
experiments/        Standalone spikes (excluded from the Cargo workspace)
```

The Cargo workspace root is the repo root (`Cargo.toml`, `Cargo.lock`, `rust-toolchain.toml`). JS/TS scripts live in the root `package.json` / `pnpm-workspace.yaml`:

| Command | Runs |
|---|---|
| `pnpm run core:fmt` | `cargo fmt --check` |
| `pnpm run core:lint` | `cargo clippy --workspace --all-targets -- -D warnings` |
| `pnpm run core:test` | `cargo test --workspace` |
| `pnpm run core:layers` | `cargo test -p nova-layers` |
| `pnpm run android:test` | `cd apps/android && ./gradlew :app:testDebugUnitTest --offline -q` |
| `pnpm run android:build` | `cd apps/android && ./gradlew :app:assembleDebug --offline -q` |
| `pnpm run dash` | `pnpm --filter nova-dash start` |

### Android app layout (`apps/android/`)

| Path | Contents |
|---|---|
| `apps/android/app/src/main/java/com/prajanova/agent/` | Kotlin/Compose app (`app/`, `core/`, `host/`, `platform/`, `voice/`, `ui/`) |
| `packages/skills/` | Shared skills, copied into APK `assets/skills/` at build time |
| `designs/` | Screens downloaded from Stitch with `scripts/stitch-dl.py`. Local only, not in git |
| `docs/features/` | Feature designs and build order |

Built with Kotlin, Jetpack Compose, llama.cpp (Rust core), sherpa-onnx and Room.

## Contributing

Read [AGENTS.md](AGENTS.md) first: it has the rules for designs, code and testing on the phone. The build order is in [docs/features](docs/features/README.md).

## Third-party material

Four skills (`documents`, `messaging`, `research`, `summarize_content`) are adapted from [Mika](https://github.com/wangzan101/Mika), Copyright 2026 wangzan101, Apache-2.0. Include its licence and notice with any copy of the app you share.
