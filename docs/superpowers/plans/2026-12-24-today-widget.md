# Today Widget Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. In this repo `agy` writes the code from a brief per task; Claude reviews, builds and tests on the phone (AGENTS.md).

**Goal:** A resizable "Today" Home screen widget listing today's calendar events, NovaAgent scheduled tasks and NovaAgent reminders by time, each with a tick that resets at midnight.

**Architecture:** A new `WidgetsStore` in `nova-store` (own file `widgets.db`) keeps each placed widget's JSON template, saved reminders and ticks, exported through `nova-ffi`. A pure Kotlin function merges the three sources into rows; a platform `AppWidgetProvider` renders them with `RemoteViews.RemoteCollectionItems`. Changes to tasks, reminders, the date and a 30-minute period refresh it.

**Tech Stack:** Rust (rusqlite, UniFFI), Kotlin, Android `AppWidgetProvider` / `RemoteViews` (API 31+). No new dependencies.

**Spec:** `docs/superpowers/specs/2026-12-24-today-widget-design.md`

## Global Constraints
- minSdk 31; platform `RemoteViews` only, no Glance, no new dependencies.
- Colors from `NovaColors` values (`ui/design/NovaDesign.kt`), copied into `res/values/widget_colors.xml` with the same names; no new colors.
- Always "NovaAgent", never "Draco". Logo: `res/drawable-nodpi/nova_logo.jpg`.
- `nova-policy` is not touched: the widget runs no tool.
- Rust: from the repo root, `cargo fmt`, `cargo clippy -D warnings` (`cargo clippy --all-targets -- -D warnings`), `cargo test` pass before review.
- Test on the phone first; no new unit tests unless the owner asks (AGENTS.md). Existing tests must still pass.
- Widget refresh never more often than every 30 minutes on a timer.

## Review Focus
- Midnight passes while the widget sits on screen: yesterday's rows and ticks must go and today's appear (date-change refresh plus prune). Checked in Task 6, step 4.
- Calendar permission missing or revoked: the other two sources still show, plus one "Allow calendar" row. Task 6, step 3.
- A scheduled task that is disabled, or does not run on today's weekday, must not show. Task 6, step 2.
- A reminder set for tomorrow must not show today; a fired reminder from today still shows, dimmed. Task 6, step 2.
- Two widgets placed at once both update, and removing one deletes only its template row. Task 6, step 5.

---

### Task 1: `WidgetsStore` in Rust and FFI

**Files:**
- Create: `packages/nova-store/src/widgets.rs`
- Modify: `packages/nova-store/src/lib.rs` (add `mod widgets; pub use widgets::{ReminderRecord, WidgetsStore};`)
- Modify: `packages/nova-ffi/src/lib.rs` (UniFFI `WidgetsStore` object and `ReminderRecord` record, same pattern as `TasksStore`)

**Interfaces:**
- Produces (Kotlin, `uniffi.nova_ffi`):
  - `WidgetsStore.open(path: String)`, `WidgetsStore.openInMemory()`
  - `setTemplate(appWidgetId: Long, template: String)`, `template(appWidgetId: Long): String?`, `removeWidget(appWidgetId: Long)`
  - `addReminder(key: String, text: String, atMillis: Long)` (upsert on key), `remindersBetween(fromMillis: Long, toMillis: Long): List<ReminderRecord>` (sorted by `atMillis`), `pruneReminders(beforeMillis: Long)`
  - `toggleTick(key: String): Boolean` (returns the new state), `ticks(): List<String>`, `pruneTicks(keepSuffix: String)` (deletes every key not ending in `keepSuffix`, e.g. `":2026-12-24"`)
  - `ReminderRecord(key: String, text: String, atMillis: Long)`

- [ ] **Step 1: Write `widgets.rs`** with one `SchemaSpec` version 1 (any fixed 32-hex `identity_hash`, `migrate: None`) and three tables:
  - `widgets` (`appWidgetId` INTEGER PRIMARY KEY NOT NULL, `template` TEXT NOT NULL)
  - `reminders` (`key` TEXT PRIMARY KEY NOT NULL, `text` TEXT NOT NULL, `atMillis` INTEGER NOT NULL)
  - `ticks` (`key` TEXT PRIMARY KEY NOT NULL)
  Follow `tasks.rs` for `open`, `open_in_memory` and the `Mutex<Connection>`.
- [ ] **Step 2: Export through `nova-ffi`** as listed above.
- [ ] **Step 3: Verify.** Run from the repo root: `cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test`. Expected: all pass.
- [ ] **Step 4: Commit** `nova-store: add WidgetsStore for widget templates, reminders and ticks`.

### Task 2: Save reminders and give calendar events an id

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/app/AppGraph.kt` (open `WidgetsStore` at `getDatabasePath("widgets.db")`, expose `val widgets: WidgetsStore`, pass it to `ReminderScheduler`)
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/platform/schedule/ReminderScheduler.kt`
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/host/phone/CalendarRead.kt`

**Interfaces:**
- Consumes: Task 1 `WidgetsStore.addReminder`.
- Produces: `ReminderScheduler(context, workManager, widgets: WidgetsStore)`; `CalEvent.id: Long` (default `0`, so existing callers and tests compile), filled from `CalendarContract.Instances.EVENT_ID`.

- [ ] **Step 1:** In `schedule`, after the work is enqueued, call `widgets.addReminder(key, text, triggerAt)` with the existing `keyFor` key, then `TodayWidget.refreshAll(context)` (Task 4; until Task 4 lands, leave the call out and add it there).
- [ ] **Step 2:** Add `EVENT_ID` to the instance query projection and map it to `CalEvent.id`.
- [ ] **Step 3: Verify.** `./gradlew :app:assembleDebug` (with cargo on PATH, see memory note on `buildRustCoreHost`). Expected: BUILD SUCCESSFUL; existing `./gradlew :app:testDebugUnitTest` still passes.
- [ ] **Step 4: Commit** `Save reminders and calendar event ids for the Today widget`.

### Task 3: Merge today's items

**Files:**
- Create: `apps/android/app/src/main/java/com/prajanova/agent/platform/widget/TodayItems.kt`

**Interfaces:**
- Consumes: `CalEvent` (with `id`), `ScheduledTask` (`selectedDays()`, `time`, `enabled`, `request`), `ReminderRecord`.
- Produces:
  ```kotlin
  enum class TodayKind { EVENT, TASK, REMINDER }
  data class TodayItem(
      val kind: TodayKind,
      val id: String,          // event: "<eventId>-<startMillis>", task: "<taskId>", reminder: its key
      val title: String,
      val timeText: String,    // "HH:mm" or "All day"
      val sortKey: Long,       // epoch millis; all-day events sort first (start of day)
      val past: Boolean,       // time before now and not all-day
      val ticked: Boolean,
  ) { val tickKey: String }    // "${kind.name.lowercase()}:$id:$date" (date = yyyy-MM-dd)
  fun todayItems(
      events: List<CalEvent>, tasks: List<ScheduledTask>, reminders: List<ReminderRecord>,
      ticks: Set<String>, now: LocalDateTime, zone: ZoneId,
  ): List<TodayItem>
  ```
- Rules: tasks only if `enabled` and `now.dayOfWeek in selectedDays()`, at `LocalTime.parse(time)` today; reminders only if `atMillis` falls on today in `zone`; events as given (the caller passes `calendarWindow(CalRange.TODAY, now, zone)`). Sorted by `sortKey`, then title.

- [ ] **Step 1: Write `todayItems`** as above (pure, no Android types besides the data classes).
- [ ] **Step 2: Verify.** `./gradlew :app:compileDebugKotlin`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 3: Commit** `Add Today widget item merge`.

### Task 4: The widget

**Files:**
- Create: `apps/android/app/src/main/java/com/prajanova/agent/platform/widget/TodayWidget.kt` (`AppWidgetProvider`)
- Create: `apps/android/app/src/main/res/layout/widget_today.xml`, `widget_today_row.xml`
- Create: `apps/android/app/src/main/res/xml/widget_today_info.xml`
- Create: `apps/android/app/src/main/res/values/widget_colors.xml`, `widget_strings.xml`
- Modify: `apps/android/app/src/main/AndroidManifest.xml` (receiver with `APPWIDGET_UPDATE`, `DATE_CHANGED`, `TIMEZONE_CHANGED`, `TIME_SET`, and the widget's own tick action; `exported="true"` only as `AppWidgetProvider` needs)
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/platform/schedule/TaskScheduler.kt` (call `TodayWidget.refreshAll(context)` at the end of `add`, `update`, `setEnabled`, `delete`, `armAll`)
- Modify: `ReminderScheduler.kt` (add the refresh call from Task 2, step 1)

**Interfaces:**
- Consumes: Task 1 store, Task 2 `CalEvent.id`, Task 3 `todayItems`.
- Produces: `TodayWidget.refreshAll(context: Context)` (off the main thread; safe to call when no widget is placed); `MainActivity.EXTRA_ROUTE` (Task 5) used in row taps.

- [ ] **Step 1: Widget info XML:** `updatePeriodMillis="1800000"`, `targetCellWidth="4"`, `targetCellHeight="2"`, `minResizeWidth`/`minResizeHeight` for 2x2, `resizeMode="horizontal|vertical"`, `widgetCategory="home_screen"`, preview layout = `widget_today`, `description` = "What's on today".
- [ ] **Step 2: Layouts.** Header: "Today", the date (`EEE d MMM`, locale), `nova_logo` image button (opens NovaAgent). Body: a `ListView` filled with `setRemoteAdapter(id, RemoteCollectionItems)`; empty view text "Nothing planned today". Row: time (tabular), title (`maxLines=1`, ellipsize end), a `CheckBox` (API 31 RemoteViews `setCompoundButtonChecked`). Background `surfaceContainer`, text `onSurface`, time and dimmed rows `onSurfaceVariant`, tick tint `accent`, corner radius from `@android:dimen/system_app_widget_background_radius`.
- [ ] **Step 3: `onUpdate`/`refreshAll`:** on each id, `setTemplate(id, """{"kind":"today","title":"Today","sources":["calendar","tasks","reminders"]}""")` if `template(id)` is null; `pruneTicks(":$today")`; `pruneReminders(startOfYesterday)`; read the three sources; build rows with `todayItems`; set past/ticked rows' text color to `onSurfaceVariant` and ticked titles with `Paint.STRIKE_THRU_TEXT_FLAG` (via a `SpannableString` with `StrikethroughSpan`). If `!calendar.hasPermission()`, add a first row "Allow calendar" whose tap opens NovaAgent.
- [ ] **Step 4: Taps.** Row fill-in intents on one template `PendingIntent` (mutable, required for collection fill-in):
  - tick: broadcast to `TodayWidget` with action `com.prajanova.agent.widget.TICK` and `tickKey`; handler calls `toggleTick` then `refreshAll`. Use `setOnCheckedChangeResponse` with `RemoteResponse.fromFillInIntent`.
  - event row: `ACTION_VIEW` `content://com.android.calendar/events/<eventId>`.
  - task row: `MainActivity` with `EXTRA_ROUTE = "scheduled_task:<id>"`.
  - reminder and "Allow calendar" rows: `MainActivity`.
- [ ] **Step 5: `onDeleted`:** `removeWidget(id)` for each id. `DATE_CHANGED` / `TIMEZONE_CHANGED` / `TIME_SET` in `onReceive` call `refreshAll`.
- [ ] **Step 6: Verify.** `./gradlew :app:assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 7: Commit** `Add the Today Home screen widget`.

### Task 5: Open a scheduled task from outside the app

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/app/MainActivity.kt`
- Modify: `AndroidManifest.xml` only if `MainActivity` needs `launchMode="singleTop"` for `onNewIntent` (check the current value first; keep it if already single-top or single-task).

**Interfaces:**
- Produces: `MainActivity.EXTRA_ROUTE = "com.prajanova.agent.ROUTE"`; a value is one of the existing back-stack strings (`"scheduled_task:<id>"`).

- [ ] **Step 1:** Read `EXTRA_ROUTE` in `onCreate` and `onNewIntent` into a state the composable watches. For `"scheduled_task:<id>"` set the back stack to `[AppRoute.Settings, AppRoute.Scheduled, AppRoute.ScheduledTask(id)]` (check `Scheduled` is reached from `Settings` today and match that path). Reuse the string-to-route mapping that `BackStackSaver.restore` already has: move it into a `fun routeFromString(entry: String): AppRoute?` and call it from both places. Clear the extra after use, so rotation does not reopen it.
- [ ] **Step 2: Verify.** `./gradlew :app:assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 3: Commit** `Open a scheduled task from an outside link`.

### Task 6: Phone test (Galaxy S22 Ultra)

Tell the owner before and after. Check NovaAgent or the launcher is on screen before every tap. Silent requests only between 22:00 and 08:00 phone time. Never tap Allow / Always / "Do it".

- [ ] **Step 1:** Install the debug build, long-press the Home screen, add "NovaAgent · Today". Expected: header "Today" with today's date and the logo; rows or "Nothing planned today".
- [ ] **Step 2:** In NovaAgent: make a scheduled task for today at a later time, one for another weekday only, and one disabled; set a reminder ("remind me in 2 minutes to stretch") and one for tomorrow. Expected: only today's enabled task and today's reminder appear, in time order, within a few seconds; after 2 minutes the reminder row is dimmed but still there.
- [ ] **Step 3:** With calendar permission granted, today's events show with "All day" first. Revoke it in the app's own permission screen only if the owner agrees; otherwise check the "Allow calendar" row with a build where the permission was never granted. Tasks and reminders still show.
- [ ] **Step 4:** Tick a row: it is crossed out and dimmed, and stays so after a widget refresh. Do not change the phone's date (a device setting). Instead force a refresh with `adb shell am broadcast -a android.appwidget.action.APPWIDGET_UPDATE -n <package>/.platform.widget.TodayWidget` and check today's ticks stay; confirm the next morning that they reset.
- [ ] **Step 5:** Tap a task row: NovaAgent opens on that task in Settings > Scheduled. Edit its time: the widget moves the row. Tap an event row: the calendar app opens that event. Add a second Today widget, then remove it: the first keeps working.
- [ ] **Step 6:** Report to the owner with screenshots of the widget in small (2x2) and default (4x2) sizes.
