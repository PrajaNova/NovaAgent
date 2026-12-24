# NovaAgent Flutter UI: architecture and the NovaHost API

Owner decision 2026-12-24: one Flutter UI (Dart) for Android, iOS and macOS, built from the Claude Design canvas "NovaAgent redesign" and `DESIGN.md`.

## Shape

- **Flutter is the UI only.** The engine (Rust core through UniFFI), services, scheduled rules, voice and every OS hook stay native. On Android `AppGraph` (a Kotlin `object`) stays the owner of all state.
- **One API, `NovaHost`**, between Dart and native: MethodChannel `nova/host` and EventChannel `nova/host/events`, StandardMethodCodec (maps, lists, String, int, double, bool, null, Uint8List). No pigeon, no flutter_rust_bridge, no new Dart packages.
- **Streams are watched:** Dart calls `host.watch({topic, args}) -> subId` and `host.unwatch({subId})`; each event on the EventChannel is `{topic, sub, data}`. Native collects a Flow only while it is watched and never starts lazy objects (`voiceController`, `modelManager`, `modelSlot`, `bubbleController`) just because a topic is watched. Until they exist it sends the idle state.
- **Errors:** `PlatformException(code, message)`. A topic or method that a platform doesn't have returns `{supported:false}` (iOS/macOS: `perm.*`, `screen.*`, Shizuku, bubble, wake word).
- **Secrets never reach Dart:** the hosted API key and the HF token are only ever sent *to* native; native returns `hasKey` / `isSet`.
- **The voice bubble stays native Compose** (`ui/bubble`, `ui/design` kept for it, restyled to the new design).
- **Android:** `MainActivity` becomes a `FlutterFragmentActivity` (keep the class name; services start it). It is the Flutter app's own activity: `apps/flutter/nova_app/android` is the Android build (no add-to-app module). The FlutterEngine is created lazily on the first `MainActivity` and kept in `FlutterEngineCache`; never pre-warmed in `Application.onCreate`. Lifecycle hooks stay in `MainActivity` (`onResume`: hide bubble, `vm.onResumed()`, voice foreground; `onStop`: show bubble, `AppGraph.onAppBackground()`; `onStart`: foreground, wake service).
- **iOS / macOS:** `apps/flutter/nova_app` (iOS + macOS runners) uses the same `nova_ui` package. Its Swift `NovaHost` sits on the UniFFI Swift bindings and returns the same shapes.
- **Dart code layout:** `apps/flutter/nova_ui` holds everything: `lib/src/theme` (tokens from DESIGN.md), `lib/src/widgets` (components), `lib/src/icons` (1.8px line icons drawn with `CustomPainter`/`Path`), `lib/src/host` (`NovaHost` client, models, `FakeHost` with "Example" data), `lib/src/screens/<flow>/`, `lib/src/app` (shell, routes, sidebar/drawer at 860px).

## Safety rules that move layers

- The 600 ms tap arm (`PERMISSION_ARM_MS`) and the `shownAtMs` re-stamp on resume live in the Compose cards today. Dart re-implements the arm; native also checks `cardId` and `shownAtMs` in `chat.confirm`, `chat.pickContact` and `chat.requestPermission`, so a stale tap can't approve the wrong card.
- **Always allow** doesn't exist in code yet. It needs a saved allow-list keyed by tool and target in `nova-policy`, used by `ToolCardQueue.resolveToolStep`, and never applied in a tainted turn. Deleting never offers Always allow.

## Methods (`nova/host`)

Paths are under `apps/flutter/nova_app/android/app/src/main/java/com/prajanova/agent/`.

### App and first run
| Method | Args | Returns | Kotlin today |
|---|---|---|---|
| `app.bootstrap` | – | `{onboardingDone, settings, platform, sdk, totalRamBytes, appVersion}` | `SettingsRepository.settings`, `AppGraph.totalRamBytes` |
| `app.finishOnboarding` | – | null | `SettingsRepository.setOnboardingDone` |
| `app.startupCheck` | – | `{missingRuntime:[perm], showScreenControlPrompt}` | `app/StartupPermissions.kt` |
| `app.requestStartupPermissions` | – | `{granted:{perm:bool}}` | `StartupPermissions.kt` |
| `app.dismissScreenControlPrompt` | – | null | `StartupPermissions.dismissedScreenControlThisProcess` |
| `app.licenses` | – | `[{name, license, text}]` | `ui/settings/LicensesScreen.kt`, `VoiceSettings.licenses` |

### Settings
| `settings.get` | – | `Settings` (every field of `LauncherSettings`) | `settingsRepository.settings.first()` |
|---|---|---|---|
| `settings.set` | `{key, value}`: `fontScale`, `theme`, `voiceReply`, `voiceHandsFree`, `voiceSpeakerId`, `voiceSpeed`, `voicePacing`, `voiceListenSensitivity`, `voiceNoiseReduction`, `wakeScreenOff`, `talkHintShown` | null | `SettingsRepository.set*` |
| `settings.dismissTalkHint` | – | null | `ChatViewModel.dismissTalkHint` |

### Chat (`ChatViewModel`, kept native)
| `chat.setQuery` | `{text}` | null | `onQueryChange` |
|---|---|---|---|
| `chat.submit` | `{text?}` | `{turnId?}` | `onSubmit`, `submitHome` |
| `chat.stop` / `chat.cancelCard` | `{turnId}` | null | `onCancelCard` |
| `chat.confirm` | `{turnId, cardId, choice:"once"\|"always"}` | `{accepted}` | `onConfirm`, `ToolCardQueue.onConfirm` |
| `chat.pickContact` | `{turnId, option:{name, number, label}}` | null | `onPickContact` |
| `chat.requestPermission` | `{turnId, permission}` | null | the router in `MainActivity.kt`, then `vm.onPermissionResult` |
| `chat.retry` | `{turnId}` | null | `onRetry` |
| `chat.failureAction` | `{action:"OPEN_PHONE_BRAIN_SETTINGS"\|"USE_DEFAULT_MODEL"}` | null | `onFailureAction` |
| `chat.setBrain` | `{brain:"phone"\|"hosted"}` | null | `setChatBrain` |
| `chat.new` | – | null | `closeThread` + `voice.stop()` |
| `chat.open` | `{chatId}` | null | `openChat` |
| `chat.delete` | `{chatId?}` | null | `deleteChat` |
| `chat.search` | `{q}` | `[ChatEntry]` | `searchChats`, `ChatStore.search` |
| `allowList.list` / `allowList.remove` | `{}` / `{key}` | `[{key, tool, target, label}]` / null | **new** (nova-policy) |

### Attachments and files
| `attach.pick` | `{source:"photo"\|"file"\|"camera"}` | `{picked}` | `AttachUi.kt` pickers, `vm.attach(uri)` |
|---|---|---|---|
| `attach.remove` / `attach.summarise` | – | null | `removeAttachment` / `summariseAttachment` |
| `files.open` / `files.share` | `{path, mime, name?}` | `{ok}` | `platform/attach/FileHelpers.kt` |
| `files.thumbnail` | `{path, maxPx}` | `{bytes?, status:"ok"\|"tooLarge"\|"invalid"\|"needsPermission"}` | `MediaCards.kt` |
| `text.share` | `{text}` | null | share chooser (copy uses Flutter `Clipboard`) |

### Voice
| `voice.tapMic` | – | `{needsSetup?}` | `VoiceController.tapMic` (needs pack Ready) |
|---|---|---|---|
| `voice.startTalkMode` / `voice.endTalkMode` / `voice.holdStart` / `voice.holdEnd` / `voice.bargeIn` / `voice.stop` / `voice.clearMessage` / `voice.previewVoice` | – | null | `VoiceController` |
| `voice.readAloud` | `{turnId, text}` | null | `VoiceController.readAloud` |
| `voice.voices` | – | `{count}` | `SupertonicVoices` |
| `voice.pack.download` / `voice.pack.delete` | – | null | `ModelManager` |
| `voice.model.download` / `voice.model.delete` | `{id}` | null | `ModelManager` |
| `voice.setWakeWord` | `{enabled}` | `{ok, needs?:"mic"\|"screenControl"\|"download"}` | `WakeToggleController`, `VoiceService` |

### Models (`core/PhoneBrainSettings.kt`)
| `models.download` / `models.cancel` / `models.delete` / `models.use` / `models.load` | `{id}` | null | `onDownload` … `onLoad`, `AppGraph.useModel` |
|---|---|---|---|
| `models.confirmPrompt` / `models.dismissPrompt` / `models.confirmRemove` | – | null | |
| `models.add` | `{url, name?, token?, minRamGb?, sizeBytes?, sha256?, maxContextTokens?}` | `{added:Model}` or `{invalid:reason}` | `ModelRegistry.add` |
| `models.edit` | `{id, name, token:{keep}\|{clear}\|{set}}` | null | `onEdit` |
| `models.remove` | `{id}` | null | `onRemove` |
| `models.options.get` | `{id}` | `{contextTokens, cpu, temperature, thinkingTokens, min, max}` | `SettingsRepository.brainFor` |
| `models.options.set` | `{id, contextTokens, cpu, temperature, thinkingTokens}` | null | `AppGraph.setBrainOptions` |
| `models.memoryCheck` | `{id, contextTokens, sizeBytes?}` | `{fits, needBytes, likelyTooBig, belowMinRam}` | `MemoryGate` |
| `hf.ensureLoaded` / `hf.refresh` / `hf.loadMore` | – | null | `HfCatalogRepository` |
| `hf.search` | `{text, sort, author?, maxParameters?, recommendedOnly}` | null | `search(HfQuery)` |
| `hf.chooseFile` | `{id, fileName}` | null | |
| `hf.lookupRepo` / `hf.fetchFileInfo` | `{repoId}` / `{id}` | `HfEntry?` | |
| `hf.prefetchFileInfo` | `{ids}` | null | moves native from `MarketplaceScreen.kt` |
| `hfToken.set` | `{token?}` | null | `HfTokenStore.set` |

### Hosted model
| `hosted.get` | – | `{url, model, hasKey}` | settings + `secretStore` |
|---|---|---|---|
| `hosted.save` | `{url, model, apiKey?}` | null | `secretStore.set`, `setHostedConnection` |
| `hosted.remove` | – | null | `AppGraph.removeHostedConnection` |

### Memory, skills, contacts, rules, permissions, activity
| `memory.forget` | `{key}` | null | `ChatMemory.forget` |
|---|---|---|---|
| `memory.add` | `{text}` | null | **new** (AddMemory screen) |
| `skills.list` | – | `[{id, name, description, tools}]` | `AppGraph.skills.skills` |
| `contacts.names` | – | `[str]` or error `needsPermission` | `ContactResolver.allNames` |
| `rules.get` | `{id}` | `Task?` | `TaskScheduler.get` |
| `rules.check` | `RuleForm` fields | `{task}` or `{ask}` | `RuleForm.toArgs`, `ScheduleTask.check` |
| `rules.add` / `rules.update` | `Task` | `{id}` / null | `TaskScheduler.add` / `update` (POST_NOTIFICATIONS gate) |
| `rules.setEnabled` | `{id, enabled}` | null | |
| `rules.delete` / `rules.runNow` | `{id}` | null | |
| `rules.sendWaiting` | `{id, atMs, text}` | `{result}` | `AskMeReceiver.sendAskMe` |
| `rules.suggested` | – | `[{title, request?, time, days}]` | `SUGGESTED_TASKS` |
| `perm.status` | – | `{contacts, calendar, microphone, files, showNotifications, readNotifications, screenControl, shizuku?}` | `readPhoneControlsStatus` |
| `perm.request` | `{permission}` | `{granted, openedSettings}` | `PhoneControlsScreen.kt` logic |
| `perm.openSettings` | `{page:"accessibility"\|"notificationListener"\|"allFiles"\|"writeSettings"\|"dnd"\|"appNotifications"\|"appDetails"}` | null | `SettingsUi.kt` |
| `activity.list` | `{limit, before?}` | `[{atMs, kind:"turn"\|"rule"\|"tool", title, result}]` | **new** (`TracesStore`, `TaskScheduler.runs`) |
| `screen.state` / `screen.stop` | – | `{enabled, connected, frontPackage?, task?}` / null | `NovaAccessibilityService.Bridge` |

## Event topics (`watch`)

| Topic | `data` | Source |
|---|---|---|
| `chat.state` | `ChatState` | `ChatViewModel.state` (diff by `turnId`: `{order, upserts}` after the first full `items`) |
| `chat.inputReset` | `{seq}` | `inputResets` |
| `chat.list` | `[ChatEntry]` | `ChatViewModel.chats` |
| `nav.openModels` | `{}` | `openPhoneBrainSettings` |
| `settings` | `Settings` | `SettingsRepository.settings` |
| `voice.state` | `{phase:"Idle"\|"Listening"\|"Thinking"\|"Speaking", partial, talkMode, message?, readingAloud, bubbleConversation}` | `VoiceController` |
| `voice.levels` | `{in, out}` (0..1, ~30 Hz) | `level`, `outputLevel` |
| `voice.pack` | `{state:"Missing"\|"UpdateAvailable"\|"Downloading"\|"Ready"\|"Failed", bytes?, total?, error?}` | `ModelManager.pack` |
| `voice.model` (arg `{id}`) | `{id, state, bytes?, total?, reason?, retryable?}` | `ModelManager.state(id)` |
| `models.rows` | `[Row]` | `PhoneBrainSettings.rows` |
| `models.slot` | `{state:"Unloaded"\|"Loading"\|"Ready"\|"Failed", backend?, error?, status}` | `slot`, `status` |
| `models.loadingIds` | `[id]` | |
| `models.prompt` | null or `{kind:"LowSpace"\|"MaybeTooBig"\|"MeteredWarning"\|"ConfirmRemove", id?}` | `PhoneBrainPrompt` |
| `models.notice` | `str?` | |
| `hf.state` | `{entries, loading, loadingMore, error?, query, nextCursor?}` | `HfCatalogRepository.state` |
| `hfToken.isSet` | `bool` | |
| `memory.list` | `[{key, text, updatedAt}]` | `ChatMemory.memories` |
| `rules.list` | `[Task]` | `TaskScheduler.tasks` |
| `rules.runs` (arg `{id}`) | `[{atMs, status, label, text, canSend}]` | `TaskScheduler.runs` + `historyEntries` |
| `perm.status` | as `perm.status` | pushed on every `onResume` |
| `screen.state` | as `screen.state` | accessibility bridge |
| `app.lifecycle` | `{resumed}` | Activity callbacks |

### Payloads
- **ChatState:** `{chatId?, chatBrain, actionableTurnId?, toolCardPending, phoneBrainNudge, query, attaching, attachError?, attachment?:{name, kind:"PICTURE"|"PDF"|"TEXT", pages?, label}, attachmentIsNew, items:[Item]}`.
- **Item:** `{type:"user", turnId, text, attachment?}` or `{type:"agent", turnId, card:Card}`.
- **Card** (`type` field): `working{label, canStop}`, `answer{text, input, moreOnScreen}`, `done{text, collapsed}`, `status{text}`, `confirm{id, title, lines:[str], verb, target, alwaysLabel?, danger, cancelPrimary, voiceConfirmable, shownAtMs}`, `chooseContact{options, shownAtMs, cancelPrimary}`, `needsPermission{permission, message, requestSeq, shownAtMs}`, `fallback{message, input}`, `stream{input, text, status?, running, tainted, fromFile, moreOnScreen, queuedTools, steps:[{label, state:"done"|"running"|"todo"}], toolCard?:Card, toolCardShownAtMs, failed?:{message, retryable, action?}, media:[{name, sizeLabel, mime, path}], stats?:{rounds, promptTokens, reusedTokens, outTokens, prefillMs, decodeMs}}`.
- **Row:** `{model:Model, row:{state:"NotDownloaded"|"Downloading"|"Ready"|"Error", percent?, message?}, active, maybeTooBig, hasToken, memoryNeedBytes?, downloadedBytes, totalBytes}`.
- **Model:** `{id, name, url, sizeBytes?, builtIn, minTotalRamGb?, maxContextTokens?, summary?, vision, tools, architecture?, parameterCount?}`.
- **Task:** `ScheduledTask` fields plus `describe`, `whenText`, `actionKey`, `nextRunMs`.
- **ChatEntry:** `{id, title, updatedAt, brain}`.
- Reply text arrives as Markdown text; Dart renders it (a port of `voice/Markdown.kt`), so every platform renders the same.

## As built on Android (these override the tables above)

1. Watch methods are `watch` / `unwatch` (`host.watch` / `host.unwatch` also accepted).
2. Every item has `key` (`user:<turnId>` or `agent:<turnId>`). After the first full `items`, a `chat.state` event carries `order` (all keys, in order) and `upserts` (changed items only) instead of `items`.
3. `confirm`, `chooseContact` and `needsPermission` cards have a string `id` (the `cardId`): `confirm:<turn>:<n>`, `contact:<turn>:<n>`, `perm-req:<turn>:<seq>`; inside a stream the same with a `stream-` prefix. A stream's `toolCard.shownAtMs` equals its `toolCardShownAtMs`.
4. `chat.confirm` returns `{accepted, saved?, reason?}`, `reason` one of `NOT_ACTIONABLE`, `STALE_CARD`, `WRONG_KIND`, `NOT_ARMED`.
5. `chat.pickContact` and `chat.requestPermission` take an optional `cardId`; a refused tap is `PlatformException("refused", reason)`.
6. `voice.levels` is `{in, out}` doubles. `voice.model` ids: `VAD`, `ASR_MOONSHINE_BASE_EN`, `TTS_SUPERTONIC_EN`, `KWS_EN`; states include `Extracting`.
7. `voice.pack` failure: `{state:"Failed", error, message}`.
8. `rules.runs` items: `{atMs, status:"Done"|"Waiting"|"Failed", label, text, canSend}`.
9. `rules.suggested` items also have `description`.
10. `perm.request` takes the `perm.status` keys (`contacts`, `calendar`, `microphone`, `showNotifications`, `files`, `screenControl`, `readNotifications`) or raw Android permission names.
11. `activity.list` rows also carry `chatId`, or `ruleId` and `text`.
12. `chat.submit` without `text` sends the current query.
13. `confirm.verb` is "Allow" when the card has no single tool call.
14. `confirm.alwaysLabel` is set only when the action can be always-allowed (from `Core.canAlwaysAllow`); absent means show no Always allow button.
