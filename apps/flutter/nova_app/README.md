# nova_app

NovaAgent for Android, iOS and macOS: `NovaApp` from `../nova_ui` on `ChannelNovaHost` (`lib/main.dart`).

- `android/`: the Android build and its Kotlin host.
- `apple/NovaHost/`: the Swift host shared by `macos/` and `ios/` (the `nova/host` channels on the Rust core).
- `apple/NovaCore/` (git-ignored): `libnova_ffi.a` per SDK and the UniFFI Swift bindings, written by
  `scripts/build-core-flutter-apple.sh`; Xcode's "Build Rust core" phase runs that script, and
  `apple/NovaCore.xcconfig` links the result.

```sh
flutter build macos                 # then open build/macos/Build/Products/Release/NovaAgent.app
flutter build ios --simulator       # or --no-codesign
flutter build apk --debug
```

`--dart-define=FAKE_HOST=true` runs on `FakeHost`'s example data; `--dart-define=ROUTE=Chat` opens one route.
A new Swift file in `apple/NovaHost` must be added to the Runner target of both Xcode projects.
