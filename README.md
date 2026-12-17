<p align="center"><img src="docs/logo.jpg" alt="NovaAgent logo" width="160"></p>

# NovaAgent

A private AI assistant for Android. The language model and the speech recognition run on the phone itself, and the assistant can use the phone for you: open apps, set alarms, read files, draft messages and more.

It is an early version (0.1.0), developed and tested on a Galaxy S22 Ultra. See [FEATURES.md](FEATURES.md) for what works and what doesn't yet.

## What you need

- An arm64 phone with Android 12 or later. The built-in model, Qwen3 1.7B, is a 977 MB download and suits phones with 6 GB of RAM or more.
- JDK 17 and the Android SDK (API 36) to build.

## Build and install

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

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
./gradlew :app:testDebugUnitTest
```

## Privacy

- Chats are answered by the model on the phone.
- The app uses the internet for web search, opening web pages it was asked to read, and model downloads (Hugging Face and GitHub).
- Contacts, calendar, microphone, files, notifications and screen control each need their own Android permission.
- Preparing messages, deleting and controlling other apps ask for your approval first.

## Project layout

| Path | Contents |
|---|---|
| `app/src/main/java/dev/nova/agent/agent/` | Turns, tools (one file each in `tools/`), notifications, screen control |
| `.../brain/` | On-device model, prompts, memory checks, model downloads |
| `.../voice/` | Listening, speech recognition, speaking |
| `.../attach/` | Attachments and document search |
| `.../memory/`, `notes/`, `schedule/` | Memory, notes and reminders, scheduled tasks |
| `.../ui/` | Compose screens and theme |
| `app/src/main/assets/skills/` | Skills, as text files |
| `designs/` | Screens downloaded from Stitch with `scripts/stitch-dl.py`. Local only, not in git |
| `docs/` | Feature designs, plans and specs |

Built with Kotlin, Jetpack Compose, LiteRT-LM, sherpa-onnx and Room.

## Contributing

Read [AGENTS.md](AGENTS.md) first: it has the rules for designs, code and testing on the phone. The build order is in [docs/features](docs/features/README.md).

## Third-party material

Four skills (`documents`, `messaging`, `research`, `summarize_content`) are adapted from [Mika](https://github.com/wangzan101/Mika), Apache-2.0. Its licence and notice are in [docs/licenses/mika](docs/licenses/mika).
