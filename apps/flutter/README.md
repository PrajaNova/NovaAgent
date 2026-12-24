# NovaAgent Flutter UI

- `nova_ui/`: the whole UI as a package: tokens and theme (`src/theme`), components (`src/widgets`), line icons and logo (`src/icons`), Markdown (`src/markdown`), the `NovaHost` client (`src/host`), the shell and route table (`src/app`) and the screens (`src/screens/flowN`). Everything is exported from `package:nova_ui/nova_ui.dart`.
- `nova_app/`: the app for Android, iOS and macOS. Runs `NovaApp` on `ChannelNovaHost`; `--dart-define=FAKE_HOST=true` runs it on `FakeHost`'s example data; `--dart-define=ROUTE=Chat` opens one route. `nova_app/android/` is the whole Android build: the Kotlin host (`AppGraph`, services, accessibility, voice, the Compose bubble, the `nova/host` channel in `app/flutter/`), the Rust/UniFFI tasks and the unit tests. `nova_app/apple/NovaHost/` is the Swift host the `macos/` and `ios/` runners share (same channel and wire shapes as Android), on the Rust core that `scripts/build-core-flutter-apple.sh` builds into `nova_app/apple/NovaCore/` (Xcode's "Build Rust core" phase runs it).
- `SPEC.md`: the `nova/host` channel API (methods and topics).

No Dart packages beyond the Flutter SDK and its Material library (`material_ui`).

## Check

```sh
cd apps/flutter/nova_ui && flutter analyze && flutter test
cd apps/flutter/nova_app && flutter build macos --dart-define=FAKE_HOST=true
cd apps/flutter/nova_app && flutter build macos                # Mac app on the real host: build/macos/Build/Products/Release/NovaAgent.app
cd apps/flutter/nova_app && flutter build ios --simulator       # iOS compile check (or --no-codesign)
cd apps/flutter/nova_app && flutter build apk --debug          # Android APK: build/app/outputs/flutter-apk/app-debug.apk
cd apps/flutter/nova_app/android && ./gradlew :app:testDebugUnitTest   # Kotlin host unit tests
```

## Screenshots

```sh
cd apps/flutter/nova_ui && flutter test test/shots
```

Writes `build/shots/<Route>-m.png` (phone, 390x844 at 2x) and `build/shots/<Route>.png` (desktop, 1280x800) for every route in `NovaRoutes`, with the real fonts, `FakeHost` example data and the clock at 18:30. Shots are not committed.

- Some routes: `ROUTES=Main,Chat,Gallery flutter test test/shots` (or `--dart-define=ROUTES=...`).
- One size: `SIZES=m` (phone) or `SIZES=d` (desktop).
- `Gallery` shows every component.

Route names are the design canvas board names (`Main`, `Chat`, `Working`, `BubbleIdle`, ...). Many boards are states of one real screen: such a route uses the same screen and a `preview` that puts `FakeHost` into that state.
