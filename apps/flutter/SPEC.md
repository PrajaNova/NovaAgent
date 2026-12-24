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
15. `chat.search` rows carry `snippet` (the newest message that contains the query) when a message matched; title-only matches and `chat.list` rows have none.
16. `chat.rename {chatId?, title}` → null (no `chatId`: the open chat). The title (whitespace collapsed, at most 80 chars) is kept by later saves (`chats.customTitle`, schema v6) and `chat.list` updates. Errors: `badArgs` (empty title), `notFound` (chat not saved yet).
17. `screen.state`: `frontLabel` (the front app's launcher label, null if not a launchable app); `task` is null or `{label, step?, app, goal, handBack}` while a screen task runs (`label` the last thing it did, or "Waiting for your OK in NovaAgent" while its tap card waits; `step` from 1, absent before the first action; `handBack` is null or `{reason, title, message}` where `reason` is `"SignIn"` | `"Code"` | `"Payment"` while paused for the user, cleared when it continues or ends). `screen.state` pushes immediately when a task starts, pauses, resumes or ends (plus a 1 s poll for the front app). `screen.resume {continue: bool}` → `{resumed: bool}` answers the paused hand-back through `ScreenTaskState.answer` (`true` = Continue, `false` = Stop task), or fails with `PlatformException("notPaused")` when nothing is paused (`badArgs` if `continue` is missing or not a bool).
18. `activity.list` rows come from recorded turns (`TracesStore`, last 7 days / 200 turns) and rule runs, and all carry `source` ("chat" | "bubble" | "rule") and `steps` (each tool's own words, e.g. "Torch on"; "(failed)" appended on errors; `search_tools` left out). Turn rows: `result` is "Done" | "Stopped" | "Failed", `title` the request; `chatId` only when a chat was saved within 10 min after the turn started (the newest such turn). Rule rows keep `result`/`text`/`ruleId`, `title` is the rule's `name` or its description, and `steps` come from its rule turn, else `[text]`.
19. `models.memoryCheck` adds `freeBytes`: available memory less the gate's reserve, so `fits` is `needBytes <= freeBytes` (when the minimum RAM is met).
20. `voice.model` sends `total` (the catalog's approximate download size) while `Missing`.
21. `models.cancel` keeps the `.part` file (and its ETag/Last-Modified validator): the next `models.download` resumes with a `Range` request. The row shows `NotDownloaded` until the resumed download reports progress.
22. Settings keys `voiceBubble` (default true; off: `Bridge.showBubble` and `appOpened` don't show it and turning it off closes it now; the wake word still opens it), `keepModelLoaded` (default true; off: the bubble no longer keeps the model loaded in the background, only an active bubble conversation does), `replyStats` (default true; off: stream cards carry no `stats`) and `hostedTypedChats` (default false; stored and sent only) are in `settings`, `settings.get` and `settings.set`.
23. `perm.request {permission:"shizuku"}` (or Shizuku's permission name) shows Shizuku's dialog and returns `{granted, openedSettings:false}`; `granted:false` at once when Shizuku isn't running.
24. `voice.setMuted {muted}` → null; `voice.state.muted`. Muting a Talk or bubble conversation stops listening (a reply still plays) and the loop waits idle (no silence timeout) until unmuted; it does nothing outside a loop and is cleared when the loop ends. `voice.state` has no `stableChars` or `spokenChars`: partials re-decode a rolling window (no part is final), and TTS speaks a cleaned-up copy of the reply, so its offsets don't map to the Markdown text.
25. A finished stream card has `undo: {label}` when its last action with a safe inverse really changed the phone ("Undo torch", "Undo Wi-Fi"); nova-policy `undo_for` decides (torch and on/off toggles only; alarms, timers, brightness and volume have none). `chat.undo {turnId}` → null runs the inverse through the normal tool path (a toggle's undo shows its confirm card; Stop works), then appends "Undone: …" / "Not undone." / "Couldn't undo: …" to the reply. `PlatformException("refused")` when there is nothing to undo or the turn is running.
26. Stream cards always carry `digest` (empty unless filled): after a catch-up `notifications` call (`summary` or `read` without `who`, what "what did I miss" runs) it holds the notifications read: `{kind:"messages", title:"Messages", items}` first for those that can be answered (`replyTo` the sender), then one `{kind:"notifications", title:<app>, items}` per app; at most 20 items. Not saved with the chat.
27. Scheduled rules have `name` (empty when none): in `Task`, `rules.add`/`rules.update` args (an update without `name` keeps the saved one) and `rules.check` args (copied onto the checked task). Tasks schema v5.
28. `hosted.test {url, model, apiKey?}` → `{ok:true}` or `{ok:false, error}`: lists the server's models (OpenAI-compatible: the model must be listed) or reads Claude's model info; no chat prompt. Without `apiKey` the saved key is used.

## As built on Apple (macOS + iOS)

1. Scheduled rules (`rules.get`, `rules.check`, `rules.add`, `rules.update`, `rules.setEnabled`, `rules.delete`, `rules.runNow`, `rules.sendWaiting`, `rules.suggested`, and topics `rules.list`, `rules.runs`) are implemented in `NovaHost/Engine/RulesScheduler.swift` and `RulesBridge` over the Rust core's `TasksStore` (`tasks.db`) and `Core.ruleFromArgs` / `describeRule` / `ruleActionKey`, with the same wire shapes as Android (including `name`).
2. Timed "Do a task" / "Send me a brief" rules (`trigger:"time"`, `action:"agent"`, `deliver:"notify"`) run through `TurnBrain.runTurn` with `source:.task`, `learns:false`, `hosted:nil`, no confirm card, and `web_search` locked to the rule's own request text.
   - **macOS:** runs on a timer while the app is open, checks for missed due rules on foreground/activation, and posts a local notification via `UserNotifications` when done.
   - **iOS:** no background execution yet; due timed rules run when the app is opened or foregrounded.
3. Messaging and reply rules (`action:"write_reply"`, `action:"send_text"`, `trigger:"message"`, or `deliver` other than notify/me) are unavailable on Apple because messaging sends and reading notifications aren't supported; `rules.check` returns `{supported:false, ask:<reason>}` so the existing editor shows the reason without throwing `NovaUnsupported`. `rules.sendWaiting` throws `notFound` for missing rules, `refused` when the rule doesn't send, and returns `{supported:false}` otherwise.
4. `rules.add` and `rules.update` do not block on notification permission on Apple (authorization is requested when posting a run notification). A baseline timestamp per rule in `UserDefaults` (`nova.rules.baselines`) prevents newly added, edited, or re-enabled rules from firing immediately for earlier times on the same day.
5. `attach.pick` (`photo`/`file`, plus `camera` on iOS; `camera` returns `{supported:false}` on macOS), `attach.remove`, `attach.summarise`, `chat.state` attachment fields, `contacts.names` (prompts via Contacts when undetermined and returns `needsPermission` when denied/restricted), `text.share` and `files.share` match the Android shapes. In Dart, `user:<turnId>.attachment` accepts a filename string (as Android `HostCodec` sends it) as well as a `ChatAttachment` map.
6. `perm.status` (method and topic, pushed on foreground) returns only the keys that exist on Apple: `contacts` (Contacts framework), `microphone` (AVCaptureDevice), `showNotifications` (UNUserNotificationCenter), and `files` (`true` on macOS; omitted on iOS). `calendar` (no Apple tool reads EventKit), `screenControl`, `readNotifications`, and `shizuku` are omitted so Dart `PhoneControls` hides those rows (and `Notifications` binds to `showNotifications` when `readNotifications` is absent). `perm.request {permission}` shows the system prompt when status is undetermined, else opens System Settings (macOS) / app settings (iOS), returning `{granted, openedSettings}` (or `{supported:false}` for omitted keys).
7. `activity.list` matches Android's `ActivityRows` wire shapes: recorded turns from `TracesStore.recentTurns(200)` (`kind:"turn"`, `source:"chat"|"bubble"`, `result:"Done"|"Stopped"|"Failed"`, `steps`, matched `chatId?`) and rule runs from `RulesScheduler` (`kind:"rule"`, `source:"rule"`, `title` = rule name or description, `result`, `text`, `ruleId`, `steps` from the matched rule turn or `[text]`), filtered by `before`, sorted newest first, and capped to 1..500.
8. On-device voice (`VoiceBridge` over `VoiceController`, `VoiceModelManager`, `SherpaEngines`, and `VoiceAudio`) uses `sherpa-onnx` 2.0.4 Apple xcframeworks (fetched into git-ignored `apple/Sherpa/` by `scripts/fetch-sherpa-apple.sh`, pinned in `apple/sherpa-apple.properties`): Silero VAD, Moonshine v2 base EN, and Supertonic 3 EN with the same URLs, sizes, and SHA-256 hashes as Android. `voice.tapMic`, `voice.startTalkMode`, `voice.endTalkMode`, `voice.holdStart`, `voice.holdEnd`, `voice.bargeIn`, `voice.stop`, `voice.setMuted`, `voice.clearMessage`, `voice.previewVoice`, `voice.readAloud`, `voice.voices`, `voice.pack.download`, `voice.pack.delete`, `voice.model.download`, `voice.model.cancel` (new on Apple; stops an in-flight download), `voice.model.delete`, and topics `voice.state`, `voice.levels`, `voice.pack`, `voice.model` match Android's shapes. Audio I/O uses `AVAudioEngine` (16 kHz mono capture with optional voice processing, streaming Float32 playback).
9. Wake word (`voice.setWakeWord`, `voice.model.download`/`cancel`/`delete` for `KWS_EN`) and the voice bubble stay Android-only and return `{supported:false}` (topic `voice.model` for `KWS_EN` emits `{id:"KWS_EN", state:"Missing", supported:false}`).
