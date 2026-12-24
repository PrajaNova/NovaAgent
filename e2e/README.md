# NovaAgent e2e

Appium 2 + WebdriverIO (Mocha, TypeScript) end-to-end suite for NovaAgent on Android.

## One-time setup

1. Build the debug APK (needs `cargo` on PATH, e.g. `/opt/homebrew/opt/rustup/bin`):
   ```bash
   cd apps/flutter/nova_app && flutter build apk --debug
   ```
2. Install Node dependencies, Appium UiAutomator2 driver, and download the cached model (`~2.4 GB`):
   ```bash
   cd e2e
   npm install
   npm run appium:setup
   npm run fetch-model
   ```

## Running tests

Run all Android specs (runs `prepare:android` automatically in `onPrepare`):
```bash
cd e2e
npm run test:android
```

Run a single spec:
```bash
cd e2e
npm run test:android -- --spec specs/android/smoke.spec.ts
```

Run only the device preparation script:
```bash
cd e2e
npm run prepare:android
```

## What `prepare-android.sh` does

1. Verifies `e2e/models/gemma-4-E2B-it-gpu.litertlm` exists and matches its SHA-256.
2. Checks `apps/flutter/nova_app/build/app/outputs/flutter-apk/app-debug.apk` exists.
3. Ensures one Android device is attached (or uses `ANDROID_SERIAL`).
4. Installs the debug APK (`adb install -r`), clears app data (`pm clear com.prajanova.agent`), pushes the model to `/data/local/tmp`, copies it into `files/voice/llm_gemma4_e2b/` with `.verified` via `run-as`, and deletes the `/data/local/tmp` copy.

## Adding a spec

- Add one `*.spec.ts` file per feature under `specs/android/`.
- Start it with `before(ensureOnboarded);`: each spec file gets a fresh session with the app restarted, and files may run in any order after `smoke.spec.ts`.
- Reuse `byText`, `byExactText`, `byDesc`, `tapIfPresent`, `openMarketplace` and `allowPermissionIfAsked` from `specs/android/helpers.ts`.
- Use `say()` from `specs/android/helpers.ts` for voice-bubble specs (requires a debug build with `BubbleSayReceiver`).
- The app is cleared once per run, not per file: a spec that changes state (installs, settings) must undo it or not rely on it.
- Never tap **Allow**, **Always**, or **Do it** on app action confirms—tap **Deny** or **Cancel** only. **Allow** is only for Android runtime permission dialogs (`allowPermissionIfAsked`).
