# Appium e2e suite — design

## Why
Every new feature should get real test cases that run on the test phone (Galaxy S22 Ultra), from a clean app, with a real model.

## Goals
- One tidy `e2e/` folder; all Appium config in `e2e/config/` (Android now, iOS stub).
- Every run: clear the app, put the model on the phone, then run all specs.
- Easy to add a spec per feature.

## Non-goals (for now)
iOS beyond a stub config, CI, reports/screenshots, unit tests.

## Approaches
- **A. Download the model through the app every run.** Tests the real flow; minutes per run, needs network. Rejected.
- **B. Cache the model on the Mac in `e2e/models/`, push it each run.** Seconds per run. One spec covers the download flow without finishing it. **Picked by the owner.**

Client stack (Claude's call): WebdriverIO + Mocha (TypeScript) on Appium 2 + UiAutomator2. Standard Appium JS setup, Node already installed, per-platform config files fit `config/`. Python/pytest was the alternative.

## Design
```
e2e/
  package.json            appium, uiautomator2 driver, wdio; scripts: setup, test:android
  config/
    wdio.shared.conf.ts
    wdio.android.conf.ts  S22 caps, debug apk path, appPackage com.prajanova.agent
    wdio.ios.conf.ts      stub
  models/                 gitignored; cached .litertlm
  scripts/
    fetch-model.sh        download BuiltInModels.DEFAULT (Gemma 4 E2B) once, verify sha256
    prepare-android.sh    install debug apk, pm clear, push model, launch
  specs/android/
    smoke.spec.ts         app opens, onboarding passed, model ready
    model-download.spec.ts start a download, see progress, cancel
  README.md
```

- Model URL and sha256 come from `android/app/src/main/java/com/prajanova/agent/core/LlmModel.kt` (`GEMMA_E2B`).
- The app reads models from `files/voice/llm_gemma4_e2b/<file>.litertlm` in its private storage. Push with `adb push` to `/data/local/tmp`, then `run-as com.prajanova.agent` copy (debug build only). No app code change expected; if the app needs more than the file to treat the model as installed, the builder finds out and reports.
- `prepare-android.sh` runs once before all specs (wdio `onPrepare`).

## Rules
- Specs tap only Deny/Cancel on the app's action confirms (send, delete, "Do it").
- Allow is tapped only on permission prompts (owner OK for the S22, 2026-12-19).
- `pm clear` wipes the app's data on the test phone; that's intended.
- Never commit `e2e/models/`, `node_modules/`, apks.

## Left to the builder
Exact selectors (prefer Compose test tags / content descriptions already in the app), wdio versions, how onboarding is passed.
