# NovaAgent

A private AI assistant for Android. The language model and the speech recognition run on the phone itself, and the assistant can use the phone for you: open apps, set alarms, read files, draft messages and more.

It is an early version (0.1.0), developed and tested on a Galaxy S22 Ultra.

## Download

Get the latest APK from [Releases](https://github.com/PrajaNova/NovaAgent/releases), open it on your phone and allow installing from this source. If an older NovaAgent is installed, uninstall it first: each test build is signed with a different key. Test builds have web search turned off.

## Features

**Chat and models**
- Chat with a model that runs on the phone (llama.cpp): LFM3 1.7B by default, Qwen3.5 2B or 4B, or any `.gguf` model added by link. CPU or GPU is your choice in Model settings; on some phones, such as the Galaxy S22, the GPU gives worse answers.
- Optional hosted model, off by default: Claude with your own key, or an OpenAI-compatible server, for typed chat only. The voice bubble and Talk always stay on the phone.
- A model picker, model settings, and a memory check before a model loads.
- First-run setup: a welcome page, then choose a model to download.
- Chats are saved on the phone: reopen, continue, search, share or delete them.
- Memory of facts you tell it, which you can view and delete.
- Ask about files. Asking about photos is paused until a model that can see is supported again.

**Voice**
- Speech recognition on the phone (Moonshine) and spoken replies (Supertonic 3), in English only.
- Talk mode for hands-free conversation.
- A voice bubble over other apps whenever NovaAgent is not in front. It is the same assistant as the chat, with the same history.

**Phone actions** (the ones marked * ask for your approval first)
- Open apps, links and settings pages; control media; carry out a task inside another app* (in progress).
- Open the dialler; prepare a text or email*; reply to a notification*.
- Alarms, timers, reminders and calendar events; scheduled rules that run a task or write a reply on a schedule.
- Save and list notes; delete a note* or a remembered fact*.
- Find, open, read and create files; delete files*.
- Web search, read a web page, compare routes; open directions or a map search*.
- Battery, storage, Android version, flashlight; system toggles* with [Shizuku](https://shizuku.rikka.app/).
- Read recent notifications.

**Skills**: text files that teach it a routine: Bedtime, Documents, Find my file, Gmail, Maps, Messaging, Morning briefing, Research, Summarize content, WhatsApp and YouTube.

## What you need

- An arm64 phone with Android 12 or later. The default model, LFM3 1.7B, is a 1.0 GB download and needs 6 GB of RAM; Qwen3.5 2B (1.2 GB) also suits 6 GB, and Qwen3.5 4B (2.6 GB) needs 8 GB.
- Flutter, JDK 17, the Android SDK (API 36), a Rust toolchain (`cargo` on PATH) and `cmake` to build.

## Build and install

```sh
cd apps/flutter/nova_app && flutter build apk --debug
adb install -r apps/flutter/nova_app/build/app/outputs/flutter-apk/app-debug.apk
```

To publish a release, push a tag such as `v0.1.1`: the [Release APK](.github/workflows/release-apk.yml) workflow runs the tests, builds the APK and attaches it to a GitHub release. Running the workflow by hand makes a pre-release of the current commit.

The first build downloads the sherpa-onnx speech library and checks its SHA-256. If Gradle can't find the Android SDK, set `sdk.dir` in `apps/flutter/nova_app/android/local.properties`.

On first use, download a model from the Models screen. Voice models are separate downloads in the voice settings.

### Optional keys

Create a `.env` file in the project root. Git ignores it; never commit it.

| Key | Used for |
|---|---|
| `brave_token` | Web search (Brave Search). Without it, the rest of the app still works. |

`brave_token` is built into the APK, so don't share an APK built with your own key.

## Tests

```sh
cd apps/flutter/nova_app/android && ./gradlew :app:testDebugUnitTest
```

## Privacy

- Chats are answered by the model on the phone.
- The app uses the internet for web search, opening web pages it was asked to read, and model downloads (Hugging Face and GitHub). If you connect a hosted model, the typed chats you send to it leave the phone.
- Contacts, calendar, microphone, files, notifications and screen control each need their own Android permission.
- Preparing messages, deleting and controlling other apps ask for your approval first.

## Repository layout

```
apps/
  flutter/nova_app/ The app (Flutter) for Android, iOS and macOS; android/ is its Gradle root with the Kotlin host,
                    apple/ the Swift host for the macos/ and ios/ runners
  flutter/nova_ui/  The Flutter UI package (screens, components, NovaHost client)
  nova-dash/        Local Python live trace dashboard
packages/
  nova-types/  nova-policy/  nova-ports/  nova-brain/  nova-store/  nova-net/
  nova-ffi/  nova-layers/
  runtime-llamacpp/  runtime-hosted/  runtime-fake/  format-qwen/  source-hf/
  skills/           Shared skill Markdown files (not a Cargo crate)
e2e/                Appium 2 + WebdriverIO end-to-end tests
scripts/            Build and check scripts
```

The Cargo workspace root is the repo root (`Cargo.toml`, `Cargo.lock`, `rust-toolchain.toml`). JS/TS scripts live in the root `package.json` / `pnpm-workspace.yaml`:

| Command | Runs |
|---|---|
| `pnpm run core:fmt` | `cargo fmt --check` |
| `pnpm run core:lint` | `cargo clippy --workspace --all-targets -- -D warnings` |
| `pnpm run core:test` | `cargo test --workspace` |
| `pnpm run core:layers` | `cargo test -p nova-layers` |
| `pnpm run android:test` | `cd apps/flutter/nova_app/android && ./gradlew :app:testDebugUnitTest --offline -q` |
| `pnpm run android:build` | `cd apps/flutter/nova_app && flutter build apk --debug` |
| `pnpm run mac:build` | `scripts/build-mac-app.sh` (`flutter build macos`) |
| `pnpm run ios:build` | `cd apps/flutter/nova_app && flutter build ios --simulator` |
| `pnpm run dash` | `pnpm --filter nova-dash start` |

### Android app layout (`apps/flutter/nova_app/`)

| Path | Contents |
|---|---|
| `apps/flutter/nova_app/lib/main.dart` | Dart entry: `NovaApp` (from `nova_ui`) on `ChannelNovaHost` |
| `apps/flutter/nova_app/android/app/src/main/java/com/prajanova/agent/` | Kotlin host (`app/`, `core/`, `host/`, `platform/`, `voice/`, `ui/` for the Compose bubble) |
| `packages/skills/` | Shared skills, copied into APK `assets/skills/` at build time |

Built with Kotlin, Jetpack Compose, llama.cpp (Rust core), sherpa-onnx and Room.

## Mac app

The same Flutter app runs on macOS (and iOS): its Swift host in `apps/flutter/nova_app/apple/NovaHost` sits on the same Rust core, policy rules and stores, and runs llama.cpp on Metal. It keeps its data in `~/Library/Application Support/NovaAgent`.

```sh
./scripts/build-mac-app.sh            # flutter build macos; Xcode builds the Rust core first
open apps/flutter/nova_app/build/macos/Build/Products/Release/NovaAgent.app
cd apps/flutter/nova_app && flutter build ios --simulator   # iOS compile check
```

Needs Xcode, Flutter, rustup (`rustup target add aarch64-apple-ios aarch64-apple-ios-sim` for iOS), cmake and a llama.cpp checkout at `LLAMA_CPP_DIR` (default `~/bench-llamacpp/llama.cpp`).

## Contributing

Read [AGENTS.md](AGENTS.md) first: it has the rules for designs, code and testing on the phone, the commands and the architecture. The design rules are in [DESIGN.md](DESIGN.md), and the product brief is in [PRODUCT.md](PRODUCT.md).

## Third-party material

Four skills (`documents`, `messaging`, `research`, `summarize_content`) are adapted from [Mika](https://github.com/wangzan101/Mika), Copyright 2026 wangzan101, Apache-2.0. Include its licence and notice with any copy of the app you share.

The bundled embedding model `bge-small-en-v1.5-q8_0.gguf` is quantized from [BAAI/bge-small-en-v1.5](https://huggingface.co/BAAI/bge-small-en-v1.5) via [ggml-org/bge-small-en-v1.5-Q8_0-GGUF](https://huggingface.co/ggml-org/bge-small-en-v1.5-Q8_0-GGUF), Copyright (c) BAAI, MIT License:

> Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:
>
> The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
