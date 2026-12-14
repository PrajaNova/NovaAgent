# Agent Launcher Stage 1 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A text-only Android home-screen launcher for the owner's Galaxy S26 Ultra with a built-in agent bar. Simple commands run locally. Other requests go to Gemini Nano on the phone, with Gemini or Claude in the cloud as optional backups.

**Architecture:**
- Single-module Compose app with one Activity registered as `HOME`.
- Requests run through a `CommandRouter`: `LocalParser` first, then Nano, then a cloud backend, then a fallback card. All of these produce `ToolCall`s, validated against one `ToolRegistry`.
- A `ToolExecutor` turns validated calls into Android intents, with confirm and contact-choice steps.
- Dependencies are wired by hand in an `AppGraph` object.

**Tech Stack:** Kotlin, Jetpack Compose (Material 3, used only for primitives), DataStore Preferences, Room, WorkManager, OkHttp + kotlinx.serialization (Gemini REST), `com.anthropic:anthropic-java` (Claude), ML Kit GenAI Prompt API (`com.google.mlkit:genai-prompt`), JUnit4 + Robolectric + MockWebServer + kotlinx-coroutines-test, Baseline Profiles / Macrobenchmark.

**Spec:** `docs/superpowers/specs/2026-12-14-agent-launcher-stage1-design.md`

## Global Constraints

- Package / applicationId: `dev.draco.launcher` (placeholder). App name: "Draco Launcher" (placeholder).
- minSdk 31. compileSdk/targetSdk 36 (installed at `$ANDROID_HOME=/Users/dracorunner/.avm/tools/android/37.2/sdk`). JDK 17.
- Native Kotlin + Jetpack Compose only. No DI framework. No analytics, ads or tracking libraries.
- Activity: `HOME` + `DEFAULT` intent filter, `launchMode="singleTask"`, `excludeFromRecents="true"`, `stateNotNeeded="true"`.
- Permissions are requested at first use, never at startup. Manifest declares: `READ_CONTACTS`, `RECORD_AUDIO`, `POST_NOTIFICATIONS`, `INTERNET`, `EXPAND_STATUS_BAR`, `SET_ALARM`, `QUERY_ALL_PACKAGES` (needed for the full app list; this is a personal sideloaded app).
- Calls and SMS never go out without a user tap: `call` uses `ACTION_DIAL` and `message` uses `ACTION_SENDTO`.
- Max 5 favourites (the dock); this changed from 7 when the glass design was adopted, in Task 13b. Default theme GLASS (spec §6A). BLACK stays pure `#000000`. Tasks 14–15 build their UI from the glass components in Task 13b.
- Timeouts: Nano 8 s, cloud 15 s. Nano invalid output gets one retry.
- Cloud is used only when provider ≠ NONE, the "use cloud" toggle is on, and a key is stored. Every cloud request shows "Asking Claude…" / "Asking Gemini (cloud)…" first.
- Cloud model defaults: `gemini-flash-latest`, and `claude-opus-5-5` with effort `LOW`, server-side refusal fallbacks (`anthropic-beta: server-side-fallback-2026-07-01`, body `fallbacks: "default"`), and no forced `tool_choice`.
- Performance targets (S26 Ultra, release build): app list open < 150 ms; search per keystroke < 16 ms with 300+ apps; local command → action < 100 ms; idle memory < 100 MB; cold start to first frame < 500 ms.
- Out of Stage 1: notification reading, screen time, focus/blocking, accessibility services, AppFunctions, widgets, icon packs, calendar line on home, double-tap-to-lock (dropped: it needs accessibility).

## Review Focus

1. **Apps installed, removed or updated while the launcher is running.** The list, favourites and search update without a restart, and a favourite whose app was uninstalled disappears silently. (Task 3)
2. **Two apps with the same label** (for example a personal and a work "Gmail"). Both are listed, the work one is tagged, and `open_app` by name picks the personal one. (Tasks 2, 8)
3. **The model asks for something that doesn't exist** (an app not installed, a contact not found, a note id that's missing). The card shows a plain message. No crash, and no wrong action. (Task 10)
4. **Odd time phrasings** ("alarm 12am", "wake me at 7", "timer 90 sec", "alarm 25:00"). Valid ones parse correctly; invalid ones fall through to the model and don't crash. (Task 7)
5. **No network with a cloud key set.** After Nano fails, the cloud error is caught and the fallback card with the handoff buttons appears. The card never shows a spinner forever. (Task 11)

---

## File Structure

```
settings.gradle.kts, build.gradle.kts, gradle/libs.versions.toml, gradle.properties, local.properties, .gitignore
app/build.gradle.kts, app/proguard-rules.pro
app/src/main/AndroidManifest.xml
app/src/main/java/dev/draco/launcher/
  LauncherApp.kt            Application; creates AppGraph
  AppGraph.kt               manual wiring of every singleton
  MainActivity.kt           HOME activity, Home-press handling, permission launcher
  apps/AppEntry.kt          app model
  apps/AppSearch.kt         normalize + ranked filter (pure)
  apps/AppRepository.kt     LauncherApps source, cache, package callbacks
  apps/AppLauncher.kt       start app / app info / uninstall
  settings/LauncherSettings.kt   settings model + enums
  settings/SettingsRepository.kt DataStore-backed
  security/ApiKeyStore.kt   Keystore-encrypted key storage
  agent/Tools.kt            ToolSpec, ParamSpec, ToolCall, ModelReply, Source
  agent/ToolRegistry.kt     the 14 tool specs + validate()
  agent/LocalParser.kt      no-AI command grammar
  agent/ModelBackend.kt     interface + NanoStatus
  agent/CommandRouter.kt    fallthrough logic, AgentOutcome
  agent/nano/NanoPrompt.kt  prompt build + JSON reply parse
  agent/nano/NanoBackend.kt ML Kit wrapper
  agent/cloud/AgentSystemPrompt.kt
  agent/cloud/GeminiBackend.kt   REST codec + backend
  agent/cloud/ClaudeBackend.kt   SDK codec + backend
  agent/exec/ToolExecutor.kt     prepare/run, PreparedStep
  agent/exec/ContactResolver.kt
  agent/exec/SystemActions.kt    torch, media keys, status-bar expand, handoff intents
  notes/NotesDb.kt, notes/NotesRepository.kt, notes/ReminderScheduler.kt, notes/ReminderWorker.kt
  voice/VoiceInput.kt
  ui/theme/Theme.kt
  ui/home/HomeViewModel.kt, ui/home/HomeScreen.kt, ui/home/AppListScreen.kt, ui/home/AgentBar.kt, ui/home/AgentCardView.kt, ui/home/AppMenu.kt
  ui/settings/SettingsScreen.kt
app/src/test/java/dev/draco/launcher/...      unit + Robolectric tests mirroring the above
app/src/androidTest/java/dev/draco/launcher/security/ApiKeyStoreTest.kt
baselineprofile/   Macrobenchmark + baseline profile generator module
```

---

### Task 1: Project scaffold that installs as a home app

**Files:**
- Create: everything in the root and `app/` build files, `AndroidManifest.xml`, `LauncherApp.kt`, `AppGraph.kt` (empty object for now), `MainActivity.kt`, `ui/theme/Theme.kt`, `.gitignore` (append Android entries to the existing file; keep its `.avm.local.json` line).

**Interfaces:**
- Produces: `class LauncherApp : Application` exposing `val graph: AppGraph`. `MainActivity` shows a black full-screen `Box` with the text "Draco". `DracoTheme(theme: Theme, fontScale: FontScale, content: @Composable () -> Unit)` (enums come from Task 4; for now define them here in `settings/LauncherSettings.kt` as `enum class Theme { BLACK, DARK, LIGHT }` and `enum class FontScale(val factor: Float) { SMALL(0.9f), MEDIUM(1f), LARGE(1.15f) }`).

- [ ] **Step 1: Set up git and Gradle**
  - `git init` in the project root.
  - If `gradle` isn't on PATH, download the latest stable Gradle `-bin.zip` into the session scratchpad and use its `bin/gradle` once to run `gradle wrapper`. Commit the wrapper.
  - Write `local.properties` with `sdk.dir=/Users/dracorunner/.avm/tools/android/37.2/sdk` and add it to `.gitignore`.
  - Use the latest stable AGP and Kotlin that support compileSdk 36. Enable the Compose compiler plugin and kotlinx.serialization. Keep versions in `gradle/libs.versions.toml`.
  - Unit tests: `testOptions.unitTests.isIncludeAndroidResources = true`.

- [ ] **Step 2: Manifest and activity per Global Constraints.** Edge-to-edge, transparent system bars, `windowBackground` black.

- [ ] **Step 3: Verify the build**
  Run: `./gradlew :app:assembleDebug :app:testDebugUnitTest`
  Expected: `BUILD SUCCESSFUL`

- [ ] **Step 4: Verify on the phone (manual).** Run `adb install -r app/build/outputs/apk/debug/app-debug.apk`, press Home, and choose Draco Launcher. Expected: a black screen with "Draco". Pressing Home returns to it.

- [ ] **Step 5: Commit**
```bash
git add -A && git commit -m "Scaffold Draco Launcher home app"
```
(The spec and this plan go in with this first commit.)

---

### Task 2: App model and fast search

**Files:**
- Create: `apps/AppEntry.kt`, `apps/AppSearch.kt`
- Test: `app/src/test/java/dev/draco/launcher/apps/AppSearchTest.kt`

**Interfaces:**
- Produces:
  - `data class AppEntry(val id: String, val label: String, val packageName: String, val activityName: String, val userSerial: Long, val isWork: Boolean)` with `val searchKey: String = AppSearch.normalize(label)`. `id` = `"$packageName/$activityName#$userSerial"`.
  - `data class AppMatch(val app: AppEntry, val tier: Int)`
  - `object AppSearch`:
    - `fun normalize(s: String): String`: lowercase, NFD with combining marks stripped, non-alphanumerics become a space, spaces collapsed, trimmed.
    - `fun filter(query: String, apps: List<AppEntry>): List<AppMatch>`
  - Tiers: 0 exact, 1 prefix, 2 word-prefix, 3 contains, 4 subsequence. Results are sorted by tier, then by personal before work, then by label (case-insensitive). A blank query returns an empty list.

- [ ] **Step 1: Write failing tests**
```kotlin
@Test fun prefixBeatsContains() { /* apps: "Spotify","Maps","Spark"; filter("sp") → ["Spark","Spotify"] (both tier 1), "Maps" absent… */ }
@Test fun ranksTiers() { // apps: "Calculator","Google Calendar","Cal AI","Local"
  assertEquals(listOf("Cal AI","Calculator","Google Calendar","Local"), AppSearch.filter("cal", apps).map { it.app.label }) } // tiers 1,1,2,3
@Test fun subsequenceMatches() { assertEquals("WhatsApp", AppSearch.filter("wtsp", apps).first().app.label) }
@Test fun accentsIgnored() { assertEquals("Café Coffee", AppSearch.filter("cafe", apps).first().app.label) }
@Test fun duplicateLabelPersonalFirst() { // two "Gmail", one isWork=true
  val r = AppSearch.filter("gmail", apps); assertFalse(r[0].app.isWork); assertTrue(r[1].app.isWork) }
@Test fun blankQueryEmpty() { assertTrue(AppSearch.filter("  ", apps).isEmpty()) }
@Test fun fastWith300Apps() { // 300 generated labels; warm up 50x, then time 200 filter calls of 1–4 char queries
  assertTrue(avgMicros < 2000) }
```
- [ ] **Step 2: Run and see them fail.** `./gradlew :app:testDebugUnitTest --tests '*AppSearchTest'`. Expected: compile failure / FAIL.
- [ ] **Step 3: Implement `AppSearch`.** Match against the precomputed `searchKey`. Use no regex in the hot path.
- [ ] **Step 4: Run the tests.** Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Add app model and ranked search"`

---

### Task 3: App repository (LauncherApps, live updates)

**Files:**
- Create: `apps/AppRepository.kt`, `apps/AppLauncher.kt`
- Modify: `AppGraph.kt` (add `appRepository`, `appLauncher`)
- Test: `app/src/test/java/dev/draco/launcher/apps/AppRepositoryTest.kt`

**Interfaces:**
- Consumes: `AppEntry`.
- Produces:
  - `interface AppSource { fun load(): List<AppEntry>; fun observeChanges(onChange: () -> Unit): () -> Unit /* returns unregister */ }`
  - `class LauncherAppsSource(context: Context) : AppSource`. It uses `LauncherApps.getActivityList(null, profile)` for every profile in `UserManager.userProfiles`. `isWork` is true when the profile isn't `Process.myUserHandle()`. It excludes its own package. It registers `LauncherApps.Callback`.
  - `class AppRepository(source: AppSource, scope: CoroutineScope, io: CoroutineDispatcher)` with `val apps: StateFlow<List<AppEntry>>` (sorted by label, case-insensitive). It loads on `start()`, reloads on `observeChanges` debounced 300 ms, and reloads off the main thread. `fun find(id: String): AppEntry?`.
  - `class AppLauncher(context: Context)`: `fun launch(app: AppEntry)` (`LauncherApps.startMainActivity`), `fun openInfo(app: AppEntry)`, `fun uninstall(app: AppEntry)` (`ACTION_DELETE` with a `package:` URI).

- [ ] **Step 1: Write failing tests** with a `FakeAppSource` (a mutable list plus a stored callback):
```kotlin
@Test fun loadsSorted() { /* source ["b","A","c"] → apps.value labels ["A","b","c"] */ }
@Test fun reloadsOnPackageChange() = runTest { /* start(); source.list += newApp; source.fire(); advanceTimeBy(301); assertTrue(newApp in repo.apps.value) */ }
@Test fun removedAppDisappears() = runTest { /* remove + fire → absent */ }
```
- [ ] **Step 2: Run and see them fail.** `--tests '*AppRepositoryTest'`
- [ ] **Step 3: Implement.** Create `AppRepository` in `AppGraph` and call `start()` from `LauncherApp.onCreate`.
- [ ] **Step 4: Run the tests.** Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Add LauncherApps-backed app repository"`

---

### Task 4: Settings repository

**Files:**
- Modify: `settings/LauncherSettings.kt`
- Create: `settings/SettingsRepository.kt`
- Test: `app/src/test/java/dev/draco/launcher/settings/SettingsRepositoryTest.kt`

**Interfaces:**
- Produces:
  - `enum class CloudProvider { NONE, GEMINI, CLAUDE }`
  - `data class LauncherSettings(val theme: Theme = Theme.BLACK, val fontScale: FontScale = FontScale.MEDIUM, val favorites: List<String> = emptyList(), val hidden: Set<String> = emptySet(), val cloudProvider: CloudProvider = CloudProvider.NONE, val useCloud: Boolean = true)`
  - `class SettingsRepository(dataStore: DataStore<Preferences>)` with:
    - `val settings: Flow<LauncherSettings>`
    - `suspend fun addFavorite(id: String): Boolean`: false if already 7 or already present
    - `removeFavorite(id)`, `moveFavorite(from: Int, to: Int)`, `setHidden(id: String, hidden: Boolean)`, `setTheme`, `setFontScale`, `setCloudProvider`, `setUseCloud`
  - `const val MAX_FAVORITES = 7`. Favourites are stored as one `\n`-joined string so their order is kept.

- [ ] **Step 1: Write failing tests** using `PreferenceDataStoreFactory.create(scope = TestScope(...)) { tmpFile }`:
```kotlin
@Test fun defaults() { assertEquals(LauncherSettings(), repo.settings.first()) }
@Test fun favoritesCappedAtSeven() { repeat(7) { assertTrue(repo.addFavorite("a$it")) }; assertFalse(repo.addFavorite("x")); assertEquals(7, repo.settings.first().favorites.size) }
@Test fun favoritesKeepOrderAndMove() { /* add a,b,c; move(0,2) → [b,c,a] */ }
@Test fun hideUnhide() { /* setHidden("a",true) → in set; false → removed */ }
```
- [ ] **Step 2: Run and see them fail.**
- [ ] **Step 3: Implement.** Add it to `AppGraph` (DataStore name `"launcher_settings"`).
- [ ] **Step 4: Run the tests.** Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Add DataStore settings repository"`

---

### Task 5: Home screen and all-apps list (no agent yet)

**Files:**
- Create: `ui/home/HomeViewModel.kt`, `ui/home/HomeScreen.kt`, `ui/home/AppListScreen.kt`, `ui/home/AgentBar.kt`, `ui/home/AppMenu.kt`, `agent/exec/SystemActions.kt` (only `expandNotifications()` for now)
- Modify: `MainActivity.kt`, `ui/theme/Theme.kt`, `AppGraph.kt`
- Test: `app/src/test/java/dev/draco/launcher/ui/home/HomeViewModelTest.kt`

**Interfaces:**
- Consumes: `AppRepository.apps`, `SettingsRepository`, `AppSearch.filter`, `AppLauncher`.
- Produces:
  - `data class HomeUiState(val favorites: List<AppEntry> = emptyList(), val listApps: List<AppEntry> = emptyList(), val query: String = "", val matches: List<AppMatch> = emptyList(), val drawerOpen: Boolean = false, val card: AgentCard? = null, val settings: LauncherSettings = LauncherSettings())`
  - `sealed interface AgentCard` declared here (variants filled in Task 14; tapping outside a card calls `onCancelCard()`)
  - `class HomeViewModel(...)`, with these functions on it:
    - `val state: StateFlow<HomeUiState>`
    - `fun onQueryChange(q: String)`
    - `fun onSubmit()`. Stage 1 here: open the single match if exactly one; the agent comes in Task 13.
    - `fun openDrawer()`, `fun closeDrawer()`
    - `fun onHomePressed()`: clears query, card and drawer
    - `fun openApp(app: AppEntry)`: launches, then clears query and closes the drawer
    - `fun toggleFavorite(app: AppEntry)`, `fun toggleHidden(app: AppEntry)`
  - Data rules:
    - `favorites` = settings ids mapped through `AppRepository.find`, with missing ones dropped.
    - `listApps` excludes hidden apps.
    - `matches` searches *all* apps, hidden included (the UI marks hidden matches "hidden").
  - `class SystemActions(context: Context)` with `fun expandNotifications(): Boolean`: reflection on `statusbar` service `expandNotificationsPanel`; any `Throwable` → false.

- [ ] **Step 1: Write failing ViewModel tests** with fake repos (`FakeAppSource`, in-memory DataStore) and `StandardTestDispatcher`:
```kotlin
@Test fun favoritesResolvedAndMissingDropped() { /* favorites ["a","gone"] → state.favorites ids ["a"] */ }
@Test fun hiddenExcludedFromListButSearchable() { /* hide "Insta"; listApps lacks it; onQueryChange("ins") → matches contains it */ }
@Test fun singleMatchSubmitOpensApp() { /* query "spoti" → one match; onSubmit() → fakeLauncher.launched == spotify; query == "" */ }
@Test fun homePressResets() { /* openDrawer(); onQueryChange("x"); onHomePressed() → drawerOpen false, query "" */ }
@Test fun uninstalledFavoriteDisappears() { /* remove app from source, fire → favorites empty */ }
```
- [ ] **Step 2: Run and see them fail.**
- [ ] **Step 3: Implement the ViewModel**, then the UI per spec §6.1–6.2:
  - large clock (tap → `AlarmClock.ACTION_SHOW_ALARMS`) and date (tap → `content://com.android.calendar/time` VIEW)
  - favourites as text
  - `AgentBar` pinned above the IME
  - swipe up / tapping the empty bar opens `AppListScreen` with the keyboard up
  - swipe down calls `expandNotifications()`
  - long-press empty area → settings route (placeholder until Task 15)
  - `AppListScreen`: `LazyColumn` with `key = id`, a right-edge letter index that jumps to the first item of each letter, and a "work" tag
  - long-press on any app → `AppMenu`: Add/Remove favourite (disabled at 7), Hide/Unhide, App info, Uninstall
  - `MainActivity.onNewIntent` with `ACTION_MAIN` + `CATEGORY_HOME` → `onHomePressed()`
- [ ] **Step 4: Run the tests and a manual check on the phone.** Run `./gradlew :app:testDebugUnitTest` (expect PASS). Install and confirm:
  - favourites open apps
  - swipe up shows the A–Z list
  - typing filters
  - Enter with one match opens it
  - the long-press menu works
  - Home closes the list
  - swipe down opens the shade, or does nothing (record which in the commit message)
- [ ] **Step 5: Commit.** `git commit -m "Add text home screen and app list"`

---

### Task 6: Tool model and registry

**Files:**
- Create: `agent/Tools.kt`, `agent/ToolRegistry.kt`
- Test: `app/src/test/java/dev/draco/launcher/agent/ToolRegistryTest.kt`

**Interfaces:**
- Produces:
  - `enum class Risk { SAFE, CONFIRM }`
  - `enum class ParamType { STRING, INT, TIME_HHMM, DATETIME, ENUM }`. `TIME_HHMM` is `"HH:mm"` 24h. `DATETIME` is ISO `"yyyy-MM-ddTHH:mm"` local time.
  - `data class ParamSpec(val name: String, val type: ParamType, val description: String, val required: Boolean = true, val enumValues: List<String> = emptyList())`
  - `data class ToolSpec(val name: String, val description: String, val params: List<ParamSpec>, val risk: Risk = Risk.SAFE)`
  - `data class ToolCall(val tool: String, val args: Map<String, String>)`
  - `enum class Source { LOCAL, NANO, CLOUD_GEMINI, CLOUD_CLAUDE }`
  - `sealed interface ModelReply { data class Calls(val calls: List<ToolCall>) : ModelReply; data class Answer(val text: String) : ModelReply; data class Invalid(val reason: String) : ModelReply }`
  - `class ToolRegistry(val specs: List<ToolSpec> = DEFAULT_TOOLS)`:
    - `fun spec(name: String): ToolSpec?`
    - `fun validate(call: ToolCall): String?`: null if valid, else the reason. Checks: unknown tool, missing required param, unknown param, INT not a non-negative integer, TIME_HHMM not 00:00–23:59, DATETIME unparsable, ENUM value not in list. ENUM is case-insensitive and gets lower-cased.
    - `fun normalize(call: ToolCall): ToolCall`
  - `DEFAULT_TOOLS` (exact names and params):
    - `open_app(name)`
    - `call(who)`
    - `message(who, text)` — CONFIRM
    - `set_alarm(time:TIME_HHMM, label?)`
    - `set_timer(seconds:INT, label?)`
    - `add_event(title, start:DATETIME, end?:DATETIME, location?)`
    - `web_search(query)`
    - `navigate(destination, mode?:ENUM[driving,walking,bicycling,transit])`
    - `media(action:ENUM[play,pause,next,previous])`
    - `open_settings(page:ENUM[wifi,bluetooth,display,battery,sound,apps,notifications,location,data])`
    - `flashlight(state:ENUM[on,off])`
    - `note(text)`
    - `list_notes()`
    - `delete_note(id:INT)` — CONFIRM
    - `remind(text, at:DATETIME)`
  - Descriptions: one short sentence each; they are what the models see.

- [ ] **Step 1: Write failing tests**
```kotlin
@Test fun has15Tools() { assertEquals(15, ToolRegistry().specs.size) }
@Test fun validTimer() { assertNull(reg.validate(ToolCall("set_timer", mapOf("seconds" to "600")))) }
@Test fun rejectsUnknownTool() { assertNotNull(reg.validate(ToolCall("hack", emptyMap()))) }
@Test fun rejectsMissingRequired() { assertNotNull(reg.validate(ToolCall("message", mapOf("who" to "mom")))) }
@Test fun rejectsBadTime() { assertNotNull(reg.validate(ToolCall("set_alarm", mapOf("time" to "25:00")))) }
@Test fun rejectsUnknownParam() { assertNotNull(reg.validate(ToolCall("note", mapOf("text" to "x", "evil" to "y")))) }
@Test fun enumCaseInsensitive() { assertEquals("pause", reg.normalize(ToolCall("media", mapOf("action" to "PAUSE"))).args["action"]) }
@Test fun messageIsConfirm() { assertEquals(Risk.CONFIRM, reg.spec("message")!!.risk) }
```
- [ ] **Step 2: Run and see them fail.** → **Step 3: Implement.** → **Step 4: Run the tests. Expected: PASS.**
- [ ] **Step 5: Commit.** `git commit -m "Add tool registry and validation"`

---

### Task 7: Local command parser (no AI)

**Files:**
- Create: `agent/LocalParser.kt`
- Test: `app/src/test/java/dev/draco/launcher/agent/LocalParserTest.kt`

**Interfaces:**
- Consumes: `ToolCall`, `ToolRegistry.validate`, `AppSearch`, `AppEntry`.
- Produces: `class LocalParser(private val apps: () -> List<AppEntry>, private val registry: ToolRegistry)` with `fun parse(input: String, now: LocalDateTime): List<ToolCall>?`. It returns null when the input isn't recognised, or when any produced call fails `registry.validate`. It tries the whole input first. If that fails, it splits on `" and "` and returns calls only if *every* part parses.
- Rules:
  - `open_app` matches only when `AppSearch` gives a tier-0/1 top match. Use the matched app's exact label.
  - A bare app name (the whole input normalises to an app's exact label) → `open_app`.
  - Times without am/pm are read as 24h when > 12. Otherwise they're the next occurrence after `now`.

- [ ] **Step 1: Write the failing table test.** `now = 2026-12-14T09:00`. Apps: Spotify, Maps, Phone, Gmail (personal), Gmail (work).

| input | expected |
|---|---|
| `open spotify` / `Spotify` / `launch spot` | `open_app(name=Spotify)` |
| `open gmail` | `open_app(name=Gmail)` (personal) |
| `call mom` | `call(who=mom)` |
| `text riya i'm late and sorry` | `message(who=riya, text=i'm late and sorry)` |
| `message +919876543210 hi` | `message(who=+919876543210, text=hi)` |
| `timer 10 min` / `set a timer for 10 minutes` | `set_timer(seconds=600)` |
| `timer 90 sec` | `set_timer(seconds=90)` |
| `timer 1 hr 30 min` | `set_timer(seconds=5400)` |
| `alarm 7am` / `wake me at 7` | `set_alarm(time=07:00)` |
| `alarm 6:45 pm` | `set_alarm(time=18:45)` |
| `alarm 12am` | `set_alarm(time=00:00)` |
| `alarm 25:00` | `null` |
| `play` / `pause` / `next` / `previous song` | `media(action=…)` |
| `flashlight on` / `torch off` | `flashlight(state=…)` |
| `note buy milk` | `note(text=buy milk)` |
| `search kotlin flows` / `google weather delhi` | `web_search(query=…)` |
| `navigate to office` / `directions to airport` | `navigate(destination=…)` |
| `wifi settings` / `battery settings` | `open_settings(page=…)` |
| `set a 5 min timer and play music` | `[set_timer(300), media(play)]` |
| `what's the capital of peru` | `null` |
| `open nonexistentapp` | `null` |

- [ ] **Step 2: Run and see it fail.** → **Step 3: Implement** with a small ordered list of `(Regex, (MatchResult) -> List<ToolCall>?)` rules over the trimmed, lower-cased input. Keep the original-case text for `message.text` and `note.text`. → **Step 4: Run the tests. Expected: PASS.**
- [ ] **Step 5: Commit.** `git commit -m "Add local command parser"`

---

### Task 8: Notes and reminders

**Files:**
- Create: `notes/NotesDb.kt` (Room `NoteEntity(id: Long autoGen, text: String, createdAt: Long)`, `NotesDao`, `NotesDb`), `notes/NotesRepository.kt`, `notes/ReminderScheduler.kt`, `notes/ReminderWorker.kt`
- Modify: `AppGraph.kt`
- Test: `app/src/test/java/dev/draco/launcher/notes/NotesRepositoryTest.kt`, `.../ReminderSchedulerTest.kt` (Robolectric + `WorkManagerTestInitHelper`)

**Interfaces:**
- Produces:
  - `data class Note(val id: Long, val text: String, val createdAt: Long)`
  - `class NotesRepository(dao: NotesDao, clock: () -> Long)`: `suspend fun add(text: String): Long`, `suspend fun list(): List<Note>` (newest first), `suspend fun delete(id: Long): Boolean`
  - `class ReminderScheduler(workManager: WorkManager)`: `fun schedule(text: String, at: LocalDateTime, now: LocalDateTime): Boolean`. It returns false for past times. It enqueues a `OneTimeWorkRequest<ReminderWorker>` with the delay and `"text"` input. That's inexact, which the spec accepts.
  - `ReminderWorker` posts a notification on channel `"reminders"` (created on first use) with the text. Tapping it opens the launcher.

- [ ] **Step 1: Write failing tests**
```kotlin
@Test fun addListDelete() { val id = repo.add("milk"); assertEquals("milk", repo.list().first().text); assertTrue(repo.delete(id)); assertFalse(repo.delete(id)) }
@Test fun listNewestFirst() { /* clock 1 then 2 → order [2,1] */ }
@Test fun scheduleFutureEnqueues() { assertTrue(s.schedule("x", now.plusMinutes(10), now)); /* WorkManager has 1 ENQUEUED with initialDelay 600_000 */ }
@Test fun schedulePastRejected() { assertFalse(s.schedule("x", now.minusMinutes(1), now)) }
```
- [ ] **Step 2: Run and see them fail.** → **Step 3: Implement** (in-memory Room in tests). → **Step 4: Run the tests. Expected: PASS.**
- [ ] **Step 5: Commit.** `git commit -m "Add notes and reminders"`

---

### Task 9: System actions and contact resolver

**Files:**
- Modify: `agent/exec/SystemActions.kt`
- Create: `agent/exec/ContactResolver.kt`
- Test: `app/src/test/java/dev/draco/launcher/agent/exec/SystemActionsTest.kt` (Robolectric)

**Interfaces:**
- Produces:
  - `class SystemActions(context: Context)` adds:
    - `fun setTorch(on: Boolean): Boolean`: the first camera with `FLASH_INFO_AVAILABLE`
    - `fun mediaKey(action: String)`: `AudioManager.dispatchMediaKeyEvent` down+up with `KEYCODE_MEDIA_PLAY|PAUSE|NEXT|PREVIOUS`
    - `fun askGemini(): Boolean`: `Intent.ACTION_ASSIST` with `FLAG_ACTIVITY_NEW_TASK`; false if none resolves
    - `fun sendToClaude(text: String): Boolean`: `ACTION_SEND` text/plain with `setPackage("com.anthropic.claude")`. If `text` is blank, or the send doesn't resolve, use the launch intent for that package. False if not installed.
  - `data class ContactOption(val name: String, val number: String, val label: String)`
  - `sealed interface ContactLookup { data class Found(val option: ContactOption) : ContactLookup; data class Ambiguous(val options: List<ContactOption>) : ContactLookup; object NotFound : ContactLookup; object NoPermission : ContactLookup }`
  - `class ContactResolver(context: Context)` with `fun resolve(who: String): ContactLookup`:
    - something that looks like a phone number (`^[+0-9 ()-]{5,}$`) → `Found` directly
    - otherwise, without `READ_CONTACTS` → `NoPermission`
    - otherwise it queries `Phone.CONTENT_FILTER_URI`, where an exact display-name match (case-insensitive) wins: one number → `Found`, several → `Ambiguous`

- [ ] **Step 1: Write failing tests**
```kotlin
@Test fun numberIsFoundWithoutPermission() { assertEquals("+919876543210", (resolver.resolve("+91 98765 43210") as Found).option.number.filter{ it!=' ' }) }
@Test fun nameWithoutPermission() { assertEquals(NoPermission, resolver.resolve("mom")) }
@Test fun askGeminiFiresAssist() { actions.askGemini(); assertEquals(Intent.ACTION_ASSIST, shadowOf(app).nextStartedActivity.action) }
@Test fun sendToClaudeTargetsPackage() { /* register package via ShadowPackageManager; sendToClaude("hi") → started intent package com.anthropic.claude, EXTRA_TEXT "hi" */ }
@Test fun sendToClaudeNotInstalled() { assertFalse(actions.sendToClaude("hi")) }
```
- [ ] **Step 2: Run and see them fail.** → **Step 3: Implement.** → **Step 4: Run the tests. Expected: PASS.**
- [ ] **Step 5: Commit.** `git commit -m "Add system actions, handoff and contact resolver"`

---

### Task 10: Tool executor (prepare, confirm, run)

**Files:**
- Create: `agent/exec/ToolExecutor.kt`
- Modify: `AppGraph.kt`
- Test: `app/src/test/java/dev/draco/launcher/agent/exec/ToolExecutorTest.kt` (Robolectric)

**Interfaces:**
- Consumes: `ToolRegistry`, `ToolCall`, `AppRepository`, `AppLauncher`, `AppSearch`, `ContactResolver`, `SystemActions`, `NotesRepository`, `ReminderScheduler`.
- Produces:
  - `sealed interface PreparedStep`:
    - `data class Ready(val description: String, val needsConfirm: Boolean, val run: suspend () -> String) : PreparedStep`, where `run` returns the done text, e.g. "Timer set for 10 min"
    - `data class ChooseContact(val call: ToolCall, val options: List<ContactOption>) : PreparedStep`
    - `data class Unavailable(val message: String, val permission: String? = null) : PreparedStep`
  - `class ToolExecutor(...)`, with:
    - `suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime): List<PreparedStep>`
    - `suspend fun runAll(steps: List<PreparedStep.Ready>): List<String>`
  - Per-tool rules:
    - `open_app`: no app found → `Unavailable("No app called X")`.
    - `call`: `Found` → Ready(`ACTION_DIAL tel:`, needsConfirm=false). `Ambiguous` → ChooseContact. `NotFound` → Unavailable. `NoPermission` → Unavailable(permission=READ_CONTACTS).
    - `message`: as `call`, but Ready(`ACTION_SENDTO smsto:` + `sms_body`, needsConfirm=true, description `"Text Mom (+91…): <text>"`).
    - `set_alarm`: `ACTION_SET_ALARM` (HOUR, MINUTES, MESSAGE, SKIP_UI=true).
    - `set_timer`: `ACTION_SET_TIMER` (LENGTH, MESSAGE, SKIP_UI=true).
    - `add_event`: `Intent.ACTION_INSERT` on `CalendarContract.Events.CONTENT_URI`. Default end = start + 1h.
    - `web_search`: `ACTION_WEB_SEARCH` with `SearchManager.QUERY`.
    - `navigate`: `google.navigation:q=<enc>&mode=<d|w|b|r>`. If Maps doesn't resolve, use `geo:0,0?q=`.
    - `media`: `SystemActions.mediaKey`.
    - `open_settings`: maps `wifi→ACTION_WIFI_SETTINGS, bluetooth→ACTION_BLUETOOTH_SETTINGS, display→ACTION_DISPLAY_SETTINGS, battery→ACTION_BATTERY_SAVER_SETTINGS, sound→ACTION_SOUND_SETTINGS, apps→ACTION_APPLICATION_SETTINGS, notifications→ACTION_APP_NOTIFICATION_SETTINGS→fallback ACTION_SETTINGS, location→ACTION_LOCATION_SOURCE_SETTINGS, data→ACTION_DATA_USAGE_SETTINGS`.
    - `flashlight`: `setTorch`.
    - `note`, `list_notes`: `list_notes` returns the done text listing up to 10 notes as `"#id text"`.
    - `delete_note`: needsConfirm=true. Unknown id → Unavailable.
    - `remind`: needs `POST_NOTIFICATIONS`, else Unavailable(permission). A past time → Unavailable("That time has passed").
    - Every intent gets `FLAG_ACTIVITY_NEW_TASK`. If an intent doesn't resolve → Unavailable("No app can do that").

- [ ] **Step 1: Write failing tests** (Robolectric, fakes for repo and resolver):
```kotlin
@Test fun timerFiresIntentWithoutConfirm() { val s = exec.prepare(listOf(ToolCall("set_timer", mapOf("seconds" to "600"))), now).single() as Ready; assertFalse(s.needsConfirm); exec.runAll(listOf(s)); val i = nextStarted(); assertEquals(AlarmClock.ACTION_SET_TIMER, i.action); assertEquals(600, i.getIntExtra(AlarmClock.EXTRA_LENGTH, 0)) }
@Test fun messageNeedsConfirmAndPrefills() { /* resolver Found(Mom,+911) → Ready needsConfirm true; run → ACTION_SENDTO data smsto:+911, sms_body text */ }
@Test fun callAmbiguousAsksChoice() { /* resolver Ambiguous(2) → ChooseContact with 2 options */ }
@Test fun contactsPermissionMissing() { /* NoPermission → Unavailable.permission == READ_CONTACTS */ }
@Test fun openMissingAppIsUnavailable() { /* "Netflix" not installed → Unavailable, no activity started */ }
@Test fun deleteUnknownNote() { /* id 99 → Unavailable */ }
@Test fun remindPastTime() { /* at < now → Unavailable("That time has passed") */ }
```
- [ ] **Step 2: Run and see them fail.** → **Step 3: Implement.** → **Step 4: Run the tests. Expected: PASS.**
- [ ] **Step 5: Commit.** `git commit -m "Add tool executor"`

---

### Task 11: Model backend interface and command router

**Files:**
- Create: `agent/ModelBackend.kt`, `agent/CommandRouter.kt`
- Test: `app/src/test/java/dev/draco/launcher/agent/CommandRouterTest.kt`

**Interfaces:**
- Consumes: `LocalParser`, `ToolRegistry`, `ModelReply`, `Source`.
- Produces:
  - `enum class NanoStatus { AVAILABLE, DOWNLOADABLE, DOWNLOADING, UNAVAILABLE }`
  - `interface ModelBackend { val source: Source; suspend fun complete(input: String, now: LocalDateTime): ModelReply }`. Backends may throw; the router catches.
  - `interface NanoModel : ModelBackend { suspend fun status(): NanoStatus; fun download(): Flow<NanoStatus> }`
  - `sealed interface AgentOutcome`:
    - `data class Actions(val calls: List<ToolCall>, val source: Source)`
    - `data class Answer(val text: String, val source: Source, val canAskCloud: Boolean)`
    - `data class Failure(val message: String)`
  - `class CommandRouter(parser: LocalParser, registry: ToolRegistry, nano: NanoModel?, cloud: suspend () -> ModelBackend?, clock: () -> LocalDateTime, nanoTimeoutMs: Long = 8_000, cloudTimeoutMs: Long = 15_000)`, with:
    - `suspend fun route(input: String, onProgress: (Source) -> Unit = {}): AgentOutcome`
    - `suspend fun askCloud(input: String, onProgress: (Source) -> Unit = {}): AgentOutcome`
  - Algorithm (fixed):
    1. Run the parser. A hit → `Actions(LOCAL)`.
    2. If `nano?.status() == AVAILABLE`:
       - Make up to 2 attempts. Before each, call `onProgress(NANO)`, then `withTimeoutOrNull(nanoTimeoutMs)`.
       - `Calls` → validate and normalize each call. Any invalid call counts as Invalid.
       - Valid `Calls` → `Actions(NANO)`. `Answer` → `Answer(NANO, canAskCloud = cloud() != null)`.
       - `Invalid` or an exception → the next attempt.
       - A timeout (null) → skip straight to step 3, no retry.
    3. `cloud()` not null:
       - Call `onProgress(backend.source)`, then `withTimeoutOrNull(cloudTimeoutMs)`.
       - Valid `Calls` → Actions. `Answer` → `Answer(source, false)`.
       - Anything else falls through.
    4. `Failure("I couldn't do that.")`

    `askCloud` runs step 3 only. With no cloud → `Failure("No cloud AI is set up.")`.

- [ ] **Step 1: Write failing tests** with `FakeNano(status, replies: ArrayDeque<Any>)` (where a reply is a `ModelReply`, `Throwable` or a `delay`) and `FakeCloud`, using `runTest` virtual time:
```kotlin
@Test fun localWinsWithoutCallingModels() { route("timer 5 min") is Actions(LOCAL); assertEquals(0, nano.calls) }
@Test fun nanoAnswerHasAskCloudWhenCloudConfigured() { /* Answer(NANO, canAskCloud=true) */ }
@Test fun nanoAnswerNoAskCloudWithoutCloud() { /* cloud() = null → canAskCloud false */ }
@Test fun nanoInvalidRetriesOnceThenCloud() { /* nano: Invalid, Invalid; cloud Answer → nano.calls==2, outcome Answer(CLOUD_CLAUDE) */ }
@Test fun nanoInvalidToolCallCountsAsInvalid() { /* nano Calls(set_alarm 25:00) then Calls(valid) → Actions with the valid one */ }
@Test fun nanoTimeoutSkipsRetry() { /* nano delays 9s → nano.calls==1, cloud called */ }
@Test fun nanoUnavailableGoesToCloud() { /* status DOWNLOADING → nano.calls==0 */ }
@Test fun offlineCloudThrowsGivesFailure() { /* nano Invalid x2, cloud throws IOException → Failure */ }
@Test fun progressReportsCloudSource() { /* onProgress receives [NANO, NANO, CLOUD_GEMINI] */ }
@Test fun askCloudWithoutCloud() { assertEquals(Failure("No cloud AI is set up."), router.askCloud("x")) }
```
- [ ] **Step 2: Run and see them fail.** → **Step 3: Implement.** → **Step 4: Run the tests. Expected: PASS.**
- [ ] **Step 5: Commit.** `git commit -m "Add command router"`

---

### Task 12: Gemini Nano backend

**Files:**
- Create: `agent/nano/NanoPrompt.kt`, `agent/nano/NanoBackend.kt`
- Modify: `app/build.gradle.kts` (add the `com.google.mlkit:genai-prompt` latest version), `AppGraph.kt`
- Test: `app/src/test/java/dev/draco/launcher/agent/nano/NanoPromptTest.kt`

**Interfaces:**
- Consumes: `ToolRegistry`, `ModelReply`, `NanoModel`, `NanoStatus`.
- Produces:
  - `object NanoPrompt`:
    - `fun build(registry: ToolRegistry, input: String, now: LocalDateTime): String`. It lists each tool as `name(param:type[?], …) - description`, states today's date, time and weekday, and requires *only* JSON in exactly one of these shapes: `{"calls":[{"tool":"…","args":{"k":"v"}}]}` or `{"answer":"…"}`. All arg values are strings. Answers are ≤ 3 sentences.
    - `fun parse(raw: String): ModelReply`. It strips code fences, takes the substring from the first `{` to the last `}`, and parses with `Json { ignoreUnknownKeys = true }`. Number/boolean arg values become strings. A shape mismatch or parse error → `Invalid`. Validation happens in the router.
  - `class NanoBackend : NanoModel` wraps ML Kit `Generation.getClient()`:
    - `status()` maps `checkStatus()` to `NanoStatus`
    - `download()` maps the download flow
    - `complete()` = `parse(generateContent(build(...)).text)`
    - `source = NANO`
  - Look up the exact ML Kit class and method names in the current docs at https://developers.google.com/ml-kit/genai/prompt/android when adding the dependency. Keep every ML Kit type inside this file.

- [ ] **Step 1: Write failing tests**
```kotlin
@Test fun promptListsAllToolsAndDate() { val p = NanoPrompt.build(reg, "hi", LocalDateTime.of(2026,12,14,9,0)); reg.specs.forEach { assertTrue(it.name in p) }; assertTrue("2026-12-14" in p && "Monday" in p) }
@Test fun parsesCalls() { assertEquals(Calls(listOf(ToolCall("set_timer", mapOf("seconds" to "600")))), NanoPrompt.parse("""```json
{"calls":[{"tool":"set_timer","args":{"seconds":600}}]}
```""")) }
@Test fun parsesAnswer() { assertEquals(Answer("Lima."), NanoPrompt.parse("""Sure! {"answer":"Lima."}""")) }
@Test fun garbageInvalid() { assertTrue(NanoPrompt.parse("I can't") is Invalid) }
@Test fun wrongShapeInvalid() { assertTrue(NanoPrompt.parse("""{"foo":1}""") is Invalid) }
```
- [ ] **Step 2: Run and see them fail.** → **Step 3: Implement both files.** → **Step 4: Run the tests (expect PASS), then a manual check on the S26 Ultra.** With a temporary debug log, confirm `status()` returns AVAILABLE (or DOWNLOADABLE, then trigger the download) and that "remind me to call dad at 6pm" yields a valid `remind` call. Remove the log.
- [ ] **Step 5: Commit.** `git commit -m "Add Gemini Nano backend"`

---

### Task 13: Cloud backends and API key store

**Files:**
- Create: `security/ApiKeyStore.kt`, `agent/cloud/AgentSystemPrompt.kt`, `agent/cloud/GeminiBackend.kt`, `agent/cloud/ClaudeBackend.kt`
- Modify: `app/build.gradle.kts` (OkHttp, `com.anthropic:anthropic-java` latest, MockWebServer for tests), `app/proguard-rules.pro` (keep rules the Anthropic SDK / Jackson need under R8), `AppGraph.kt`
- Test: `app/src/test/java/dev/draco/launcher/agent/cloud/GeminiBackendTest.kt`, `.../ClaudeBackendTest.kt`, `app/src/androidTest/java/dev/draco/launcher/security/ApiKeyStoreTest.kt`

**Interfaces:**
- Consumes: `ToolRegistry`, `ModelBackend`, `ModelReply`, `CloudProvider`, `SettingsRepository`.
- Produces:
  - `interface ApiKeyStore { fun get(p: CloudProvider): String?; fun set(p: CloudProvider, key: String?) }`
    - `class KeystoreApiKeyStore(context)`: AES-256-GCM key alias `"draco_api_key"` in `AndroidKeyStore`. Stores `base64(iv + ciphertext)` in private SharedPreferences `"keys"`.
  - `object AgentSystemPrompt { fun text(now: LocalDateTime): String }`. It says:
    - you are the agent in a phone launcher
    - use the tools for actions; never invent phone numbers; pass contact names as written
    - plain-text answers of ≤ 3 sentences
    - the current local date, time and weekday
  - `class GeminiBackend(http: OkHttpClient, apiKey: String, registry: ToolRegistry, model: String = "gemini-flash-latest", baseUrl: String = "https://generativelanguage.googleapis.com")`, `source = CLOUD_GEMINI`:
    - It POSTs `$baseUrl/v1beta/models/$model:generateContent` with the header `x-goog-api-key`.
    - Body: `systemInstruction`, `contents:[{role:"user",parts:[{text}]}]`, and `tools:[{functionDeclarations:[{name,description,parameters:{type:"object",properties:{p:{type:"string"|"integer", description, enum?}},required:[…]}}]}]`.
    - Parse `candidates[0].content.parts`: any `functionCall{name,args}` → `Calls` (args stringified), else the joined `text` → `Answer`. A non-2xx status or a missing candidate → throw `IOException`.
  - `class ClaudeBackend(client: AnthropicClient, registry: ToolRegistry, model: String = "claude-opus-5-5")`, `source = CLOUD_CLAUDE`:
    - `MessageCreateParams.builder().model(model).maxTokens(4096L).system(AgentSystemPrompt.text(now)).outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build()).addTool(<one Tool per spec, via Tool.InputSchema.Properties.putAdditionalProperty>).addUserMessage(input).putAdditionalHeader("anthropic-beta","server-side-fallback-2026-07-01").putAdditionalBodyProperty("fallbacks", JsonValue.from("default")).build()`
    - No `thinking` and no `tool_choice` (defaults: adaptive thinking, auto tools).
    - Response handling:
      - `stopReason == refusal` → `Invalid("refused")`
      - any `toolUse` blocks → `Calls` (convert `_input()` JSON object values to strings)
      - otherwise, the joined text blocks → `Answer`
    - Build the client lazily: `AnthropicOkHttpClient.builder().apiKey(key).build()` (tests: `.baseUrl(mockServer.url("/").toString())`).
  - In `AppGraph`: `suspend fun cloudBackend(): ModelBackend?`. It returns a backend for the configured provider only when the provider ≠ NONE, `useCloud` is on, and a key is stored. The instance is cached per provider + key.

- [ ] **Step 1: Write failing tests** (MockWebServer):
```kotlin
// Gemini
@Test fun sendsKeyAndTools() { /* enqueue text reply; complete("hi"); req.getHeader("x-goog-api-key")=="k"; path ends ":generateContent"; body has 15 functionDeclarations, set_timer.seconds type "integer" */ }
@Test fun parsesFunctionCall() { /* parts:[{functionCall:{name:"set_timer",args:{seconds:600}}}] → Calls(set_timer seconds="600") */ }
@Test fun parsesText() { /* → Answer("Lima.") */ }
@Test fun http500Throws() { assertThrows<IOException> { runBlocking { b.complete("x", now) } } }
// Claude
@Test fun sendsModelEffortFallbacksAndTools() { /* body.model=="claude-opus-5-5", body.output_config.effort=="low", body.fallbacks=="default", header anthropic-beta contains "server-side-fallback-2026-07-01", tools.size==15, no "tool_choice" */ }
@Test fun parsesToolUse() { /* content:[{type:"tool_use",id:"t",name:"note",input:{text:"milk"}}], stop_reason:"tool_use" → Calls(note text=milk) */ }
@Test fun parsesText() { /* content:[{type:"text",text:"Lima."}], stop_reason:"end_turn" → Answer */ }
@Test fun refusalIsInvalid() { /* stop_reason:"refusal" → Invalid */ }
// androidTest
@Test fun roundTripsAndClears() { store.set(CLAUDE,"sk-x"); assertEquals("sk-x", store.get(CLAUDE)); store.set(CLAUDE,null); assertNull(store.get(CLAUDE)) }
```
- [ ] **Step 2: Run and see them fail.** → **Step 3: Implement.** → **Step 4: Run** `./gradlew :app:testDebugUnitTest` and `./gradlew :app:connectedDebugAndroidTest --tests '*ApiKeyStoreTest'` (phone connected). Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Add Gemini and Claude cloud backends and key store"`

---

### Task 13b: Glass visual redesign (spec §6A, Stitch)

**Files:**
- Create: `ui/glass/GlassComponents.kt` (`GlassCard`, `GlassPill`, `IconCircle`, `GlassChip`), `ui/glass/Backdrop.kt`, `apps/AppIconLoader.kt`, `apps/LaunchStats.kt`
- Modify: `ui/theme/Theme.kt`, `settings/LauncherSettings.kt`, `settings/SettingsRepository.kt` (MAX_FAVORITES 5, DARK→GLASS fallback, `backgroundUri`), `apps/AppEntry.kt` (+`category: AppCategory`), `apps/AppRepository.kt` (`LauncherAppsSource` fills category), `ui/home/HomeViewModel.kt`, `ui/home/HomeScreen.kt`, `ui/home/AppListScreen.kt`, `ui/home/AgentBar.kt`, `ui/home/AppMenu.kt`, `MainActivity.kt`, `app/build.gradle.kts` (Haze)
- Test: `settings/SettingsRepositoryTest.kt` (update), `apps/LaunchStatsTest.kt`, `ui/home/HomeViewModelTest.kt` (extend)

**Interfaces:**
- Consumes: everything from Tasks 2–5.
- Produces:
  - `enum class Theme { GLASS, BLACK, LIGHT }`, default GLASS. A stored unknown value or "DARK" → GLASS.
  - `LauncherSettings.backgroundUri: String? = null`
  - `SettingsRepository.setBackgroundUri(uri: String?)`
  - `MAX_FAVORITES = 5`
  - `enum class AppCategory { SOCIAL, PRODUCTIVITY, MEDIA, GAMES, MAPS, NEWS, OTHER }` and `fun categoryOf(androidCategory: Int): AppCategory`. AUDIO, VIDEO and IMAGE map to MEDIA.
  - `AppEntry.category` (default OTHER, so existing call sites compile)
  - `class LaunchStats(dataStore)`: `suspend fun record(id: String)`, `val recent: Flow<List<String>>`. `recent` = the top 4 ids by count. Ties go to the more recent launch.
  - `class AppIconLoader(context, cache = LruCache(200))`: `suspend fun icon(app: AppEntry): ImageBitmap?`. It uses `AdaptiveIconDrawable.monochrome` on API 33+, tinted white, rendered off the main thread at 48 dp. It returns null when there is no monochrome layer; the UI then shows the first letter.
  - `HomeUiState` adds:
    - `recent: List<AppEntry>`
    - `chips: List<DrawerChip>`: `All`, `Work` (only if any work app), then a `Category(c)` chip only for categories that have apps
    - `selectedChip: DrawerChip`
    - `gridApps: List<AppEntry>`: hidden excluded, filtered by the chip, A–Z
  - `HomeViewModel.selectChip(c: DrawerChip)`. `openApp` also calls `LaunchStats.record`.
  - Glass components follow `docs/design/stitch/*.png`:
    - GLASS: cards at `Color(0xFF1E2226).copy(alpha=0.55f)`, a 1 dp `White.copy(alpha=0.15f)` border, 24 dp corners, and a Haze blur
    - BLACK: solid `#121212` cards with no blur
    - teal accent `#1F6F78`
    - pill height 40 dp
- Screens (spec §6A):
  - **Home:** clock and date, the dock as an `IconCircle` row with labels (favourites, ≤ 5), the glass agent bar "✦ Ask Draco or search apps…" with a mic. The middle area is reserved for agent cards (Task 14).
  - **Drawer:** a search pill "Filter apps or run an action…" with a spark button. For now the spark button calls `onSubmit()`; Task 14 routes it to the agent. Then the chips, a "Recent" panel, the A–Z grid panel with the letter index, and a results grid while typing.
  - `Backdrop` draws the misty gradient, or the chosen photo (decoded once, downsampled to screen size), or black for the BLACK theme.
- Carried fixes from the Task 5 review (all required):
  - run the search/derive `combine` with `flowOn(Dispatchers.Default)`
  - don't clear the restored text after activity recreation (compare against the last seen reset counter)
  - set the system-bar style from the persisted theme before the first frame, or default to GLASS dark bars
  - clear `menuFor` on Home reset
  - use one hoisted long-press menu, not one per row or tile
  - add `BackHandler` at the root so Back on home is a no-op
  - make the letter index fit its height (weighted rows)
  - show a "work" tag on work apps in the dock and grid

- [ ] **Step 1: Write failing tests**
```kotlin
@Test fun favoritesCappedAtFive() { repeat(5) { assertTrue(repo.addFavorite("a$it")) }; assertFalse(repo.addFavorite("x")) }
@Test fun darkFallsBackToGlass() { /* write "DARK" into the theme key → settings.first().theme == GLASS */ }
@Test fun unknownThemeFallsBackToGlass() { /* "PURPLE" → GLASS */ }
@Test fun recentTop4ByCount() { /* record a×3, b×1, c×2, d×1, e×1 (e last) → size 4, starts [a, c, e], e before b and d */ }
@Test fun categoryMapping() { assertEquals(AppCategory.MEDIA, categoryOf(ApplicationInfo.CATEGORY_AUDIO)); assertEquals(AppCategory.OTHER, categoryOf(-1)) }
@Test fun chipsOnlyForNonEmptyCategories() { /* apps SOCIAL + OTHER, no work → chips [All, Category(SOCIAL)] */ }
@Test fun selectChipFiltersGrid() { /* selectChip(Category(SOCIAL)) → gridApps all SOCIAL, A–Z, hidden excluded */ }
@Test fun openAppRecordsLaunch() { /* openApp(x) → LaunchStats recent contains x.id */ }
```
- [ ] **Step 2: Run and see them fail.** → **Step 3: Implement** the data parts first, then the glass components and screens. → **Step 4: Run** `./gradlew :app:testDebugUnitTest :app:assembleDebug` (expect PASS). Install on the phone and take screenshots of home and the drawer (GLASS and BLACK) with `adb exec-out screencap`. Compare them side by side with `docs/design/stitch/home.png` and `app-drawer.png`, and note the differences in the report. Don't change the phone's default home app.
- [ ] **Step 5: Commit.** `git commit -m "Adopt Stitch glass design for home and drawer"`

---

### Task 14: Agent in the UI (cards, confirm, permissions, handoff)

> **Owner change (2026-12-14), binding for this task. It overrides the card-only wording below.**
> - The home agent bar is a **chat**, like the Gemini or Claude apps. It never shows app suggestions: remove the composer's live app-match list.
> - Each sent message appears as a user bubble. Agent replies are the `AgentCard`s below, rendered as items in a scrolling thread (`LazyColumn`, newest at the bottom, above the bar).
> - The thread closes on Home or on its ✕.
> - The **drawer search pill is apps-only**: remove its spark/agent button. Enter opens the top match.
> - **Context:** add `data class ChatTurn(val fromUser: Boolean, val text: String)`.
>   - Change `ModelBackend.complete(input, now, history: List<ChatTurn> = emptyList())`.
>   - Change `CommandRouter.route(input, history = emptyList(), onProgress)` and `askCloud(input, history = emptyList(), onProgress)` to pass `history.takeLast(6)` to Nano and cloud.
>   - `NanoPrompt.build` includes the turns as a short transcript.
>   - Gemini and Claude send them as prior `contents` / `messages` (alternating roles, merged if needed).
>   - `LocalParser` ignores history.
>   - Update their tests.
> - `HomeUiState` gets `thread: List<ThreadItem>`, where `ThreadItem` is either a `UserMsg(text)` or an `AgentItem(card: AgentCard)`. The old single `card` field becomes "the latest agent item".
> - `onSubmit()` on home always goes to the agent: no single-match app opening. The local parser still handles "open spotify" instantly.
> - Tests:
>   - Home `onSubmit` never opens an app directly.
>   - The thread appends a user bubble, then the agent card.
>   - The history passed to the router is the last 6 turns.
>   - Home press clears the thread.
>   - Drawer Enter opens the top match.


**Files:**
- Modify: `ui/home/HomeViewModel.kt`, `ui/home/AgentBar.kt`, `MainActivity.kt`, `AppGraph.kt`
- Create: `ui/home/AgentCardView.kt`
- Test: `app/src/test/java/dev/draco/launcher/ui/home/HomeViewModelAgentTest.kt`

**Interfaces:**
- Consumes: `CommandRouter.route/askCloud`, `AgentOutcome`, `ToolExecutor.prepare/runAll`, `PreparedStep`, `SystemActions.askGemini/sendToClaude`, `Source`.
- Produces:
  - The `AgentCard` variants:
    - `Working(val label: String)`. Labels: NANO → "Thinking…", CLOUD_CLAUDE → "Asking Claude…", CLOUD_GEMINI → "Asking Gemini (cloud)…", LOCAL → none.
    - `Answer(val text: String, val source: Source, val canAskCloud: Boolean, val cloudName: String?, val input: String)`
    - `Done(val text: String)`
    - `Confirm(val lines: List<String>, val steps: List<PreparedStep.Ready>)`
    - `ChooseContact(val call: ToolCall, val options: List<ContactOption>, val rest: List<ToolCall>)`
    - `NeedsPermission(val permission: String, val message: String, val input: String)`
    - `Fallback(val message: String, val input: String)`
  - New ViewModel functions:
    - `onSubmit()`: a single app match still opens directly. Otherwise, if the query isn't blank, it runs the agent.
    - `onAskCloud()`, `onConfirm()`, `onCancelCard()`, `onPickContact(option: ContactOption)`
    - `onPermissionResult(granted: Boolean)`: re-runs `input` if granted
    - `onAskGemini()`, `onSendToClaude()`
  - Flow after `route`:
    - `Answer` → Answer card.
    - `Failure` → Fallback card.
    - `Actions` → `prepare`. Then:
      - any `Unavailable` with a permission → NeedsPermission (first one)
      - any other `Unavailable` → Fallback(message)
      - any `ChooseContact` → ChooseContact
      - any `Ready.needsConfirm` → Confirm (lists *all* steps)
      - otherwise `runAll` → Done(joined texts)
    - `Done` auto-dismisses after 3 s. The query is cleared after any action runs.
  - `MainActivity` hosts `rememberLauncherForActivityResult(RequestPermission)` and triggers it when the card is `NeedsPermission`.
  - The long-press bar menu has "Ask Gemini" and "Send to Claude".
  - The Fallback card shows a [Ask Gemini] [Send to Claude] button pair.

- [ ] **Step 1: Write failing tests** (fake router/executor):
```kotlin
@Test fun showsCloudLabelWhileWaiting() { /* router emits onProgress(CLOUD_CLAUDE) then suspends → card == Working("Asking Claude…") */ }
@Test fun answerCardOffersAskClaude() { /* Answer(NANO, true) with provider CLAUDE → card.canAskCloud && cloudName=="Claude" */ }
@Test fun askCloudReplacesAnswer() { /* onAskCloud() → router.askCloud(input) called; card Answer(source=CLOUD_CLAUDE) */ }
@Test fun messageRequiresConfirm() { /* prepare → Ready(needsConfirm) → card Confirm; executor.ran empty until onConfirm() */ }
@Test fun cancelDoesNothing() { /* onCancelCard() → executor.ran empty, card null */ }
@Test fun permissionFlowRerunsInput() { /* first prepare NeedsPermission; onPermissionResult(true) → route called again with same input */ }
@Test fun failureShowsFallbackWithHandoff() { /* Failure → Fallback; onSendToClaude() → systemActions.sentText == input */ }
@Test fun doneAutoDismisses() { /* advanceTimeBy(3001) → card null */ }
```
- [ ] **Step 2: Run and see them fail.** → **Step 3: Implement the ViewModel and `AgentCardView`.** Cards use Task 13b's `GlassCard`/`GlassPill` and match `docs/design/stitch/agent-command.png`: a light glass card echoing the request, result cards with a check mark and a title, a teal primary pill ("Do it" / "Ask Claude") and an outlined secondary pill ("Cancel"). The drawer's spark button routes to the agent. → **Step 4: Run the tests (expect PASS), then a manual check on the phone:**
  - "timer 1 min" runs instantly
  - "text mom see you soon" → confirm card → Messages opens prefilled
  - "what's the capital of peru" → a Nano answer
  - with a Claude key set: "Ask Claude" works, and in airplane mode the fallback card appears
  - long-press bar → Ask Gemini opens Gemini
- [ ] **Step 5: Commit.** `git commit -m "Wire agent into home screen"`

---

### Task 15: Voice input and settings screen

**Files:**
- Create: `voice/VoiceInput.kt`, `ui/settings/SettingsScreen.kt`
- Modify: `ui/home/AgentBar.kt`, `ui/home/HomeViewModel.kt`, `MainActivity.kt`
- Test: `app/src/test/java/dev/draco/launcher/voice/VoiceInputTest.kt`, extend `HomeViewModelTest.kt`

**Interfaces:**
- Consumes: `SettingsRepository`, `ApiKeyStore`, `NanoModel.status/download`, `AppRepository`.
- Produces:
  - `class VoiceInput(context: Context)` with `fun start(onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (Int) -> Unit)` and `fun stop()`. It uses `SpeechRecognizer.createOnDeviceSpeechRecognizer` when `isOnDeviceRecognitionAvailable`, else `createSpeechRecognizer`, with `EXTRA_LANGUAGE_MODEL_FREE_FORM` and partial results.
  - `HomeViewModel.onVoiceFinal(text)`: sets the query and calls `onSubmit()`. The mic asks for `RECORD_AUDIO` on first tap (same permission-launcher pattern).
  - `SettingsScreen` per spec §6.4:
    - theme and font
    - favourites list with up/down reorder and remove
    - hidden apps with unhide
    - AI section:
      - Nano status text, plus a Download button when DOWNLOADABLE
      - provider radio (None/Gemini/Claude)
      - a masked key field: save calls `ApiKeyStore.set`, and the field shows "Key saved" rather than the key
      - "Use cloud for hard requests" switch
    - "Set as default home app" → `Settings.ACTION_HOME_SETTINGS`
  - Reached by long-pressing home, or from the bar's long-press menu ("Settings").

- [ ] **Step 1: Write failing tests**
```kotlin
@Test fun voiceFinalSubmits() { vm.onVoiceFinal("timer 2 min"); /* router.route called with "timer 2 min" */ }
@Test fun picksOnDeviceRecognizerWhenAvailable() { /* Robolectric ShadowSpeechRecognizer: onDevice available → created via on-device factory */ }
```
- [ ] **Step 2: Run and see them fail.** → **Step 3: Implement.** → **Step 4: Run the tests (expect PASS), then a manual check on the phone:**
  - voice "set a timer for two minutes" works
  - theme switches apply instantly
  - the key survives an app restart and never shows in clear text
  - the Nano Download button works if needed
- [ ] **Step 5: Commit.** `git commit -m "Add voice input and settings screen"`

---

### Task 16: Performance pass (Baseline Profile, measurements)

**Files:**
- Create: `baselineprofile/` module (`com.android.test` + `androidx.baselineprofile` plugin), `baselineprofile/src/main/java/dev/draco/launcher/baselineprofile/BaselineProfileGenerator.kt`, `.../StartupBenchmark.kt`
- Modify: `settings.gradle.kts`, `app/build.gradle.kts` (apply `androidx.baselineprofile`, add `profileinstaller`, release `isMinifyEnabled = true`, `isShrinkResources = true`, release signed with the debug key for personal use)

**Interfaces:**
- Consumes: the whole app.
- Produces: `app/src/release/generated/baselineProfiles/baseline-prof.txt`. The critical user journey covers: cold start → swipe up → type "sp" → back → open the settings screen.

- [ ] **Step 1: Write the generator and the `StartupBenchmark`** (`StartupMode.COLD`, `StartupTimingMetric`, `FrameTimingMetric` on the swipe-up and typing journey).
- [ ] **Step 2: Generate the profile.** Run `./gradlew :app:generateReleaseBaselineProfile` with the phone connected. Expected: the profile file is created.
- [ ] **Step 3: Measure.** Run `./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest`. Expected:
  - `timeToInitialDisplayMs` median < 500
  - `frameDurationCpuMs` P90 < 16 on the swipe-up and typing journey
- [ ] **Step 4: Manual checks on the S26 Ultra (release build).** Record the numbers in the commit message.
  - **Memory:** `adb shell dumpsys meminfo dev.draco.launcher` TOTAL PSS < 100 MB, after 1 minute idle on home.
  - **App list:** opens in < 150 ms. Use `adb shell am start` timing plus a screen recording frame count.
  - **Local command:** "timer 1 min" → the Clock app timer starts with no perceptible delay.
  - **Home transition:** Home from another app feels no slower than One UI Home (side by side).
  - **Reboot:** the launcher survives a reboot as the default.
  - **R8:** the release build's Claude request still works with R8 on (check that the keep rules are right).
- [ ] **Step 5: Commit.** `git commit -m "Add baseline profile and performance checks"`
