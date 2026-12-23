# Today widget (Home screen)

## Intent
The owner wants a Home screen widget that shows what to do today, with NovaAgent's help. It is the first NovaAgent widget, and later widgets (world news, flight tracker, other lists) reuse its parts, so it is built on a small template description rather than as a one-off. It shows NovaAgent's own scheduled tasks from the same store the app uses, not a copy.

## Goals
- One resizable widget, "Today", that lists today's items sorted by time:
  - calendar events for today (`CalendarRead.kt`, `CalRange.TODAY`)
  - NovaAgent scheduled tasks that run today (`nova-store` `tasks.rs`, enabled, today's weekday in `days`)
  - NovaAgent reminders due today (new: saved in `nova-store`, see below)
- Each row has a time, a title and a tick. Ticks are saved and reset at midnight.
- Tapping a row opens its source: an event opens in the calendar app, a task opens in Settings > Scheduled, a reminder opens NovaAgent.
- The widget refreshes when a task or reminder is added, changed or deleted, when the date changes, after a reboot, and every 30 minutes.
- If calendar permission is missing, the widget shows a row "Allow calendar" that opens NovaAgent to grant it. The other sources still show.
- Empty day: one calm line, "Nothing planned today".

## Non-goals
- Making widgets from chat (`create_widget`). That comes next, built on the template below.
- News, flights or any web data.
- Any model call. The widget never loads the model.
- Running tools from the widget. A tick only marks an item done; it does not complete, delete or change the event, task or reminder.

## Anti-goals
- A second copy of scheduled tasks or reminders that can drift from the app.
- Anything that wakes the phone more often than every 30 minutes.
- New dependencies. No Glance.

## Constraints
- minSdk 31: use platform `AppWidgetProvider` + `RemoteViews` with `RemoteViews.RemoteCollectionItems` (API 31) for the list, and the API 31 checkbox in RemoteViews. No `RemoteViewsService` needed.
- Colors and type from `NovaColors` / `NovaType` values (as XML resources or set in code); no hard-coded new colors.
- Always write "NovaAgent", never "Draco".
- Rust changes pass `cargo fmt`, `cargo clippy -D warnings`, `cargo test` from the repo root.
- `nova-policy` is not involved: the widget runs no tool and decides nothing about asking. Reading the calendar here happens outside any turn, so it taints nothing.

## Approaches
- **A. Fixed Today widget, code only (chosen).** Code reads the three sources, merges and sorts them, and renders a checklist. A small JSON template describes it so the chat tool can create others later. Fast, reliable, no model.
- B. Widget shows the text answer of a morning "plan my day" scheduled task. Reuses everything but is slow, uses the model each run, and gives no tickable items.
- C. Full template engine plus a `create_widget` chat tool now. Most flexible, but builds the general engine before the first widget is proven on the phone.

The owner picked A.

## Design
### Template (`nova-store`, table `widgets`)
One row per placed widget: `app_widget_id`, `template` (JSON). For now the only template is:
```json
{"kind": "today", "title": "Today", "sources": ["calendar", "tasks", "reminders"]}
```
A widget placed from the launcher gets this default. Kotlin reads `kind` and `sources` and ignores unknown fields, so later templates add fields without a migration.

### Reminders saved (`nova-store`, table `reminders`)
`ReminderScheduler.schedule` also inserts `(key, text, at)`. `ReminderWorker` keeps the row after it fires (so a past reminder still shows today, greyed). Rows older than 2 days are deleted at refresh.

### Ticks (`nova-store`, table `widget_ticks`)
Key `kind:id:yyyy-mm-dd` (for example `task:12:2026-12-24`, `event:<eventId>:2026-12-24`). Ticking toggles the row. Old dates are deleted at refresh, so ticks reset at midnight.

### Rows
- Time on the left (`HH:mm`, or "All day"), title on one line with ellipsis, a tick on the right.
- Past items (time before now and not all-day) are dimmed; ticked items get a strike-through and are dimmed.
- Header: "Today", the date, and a NovaAgent logo button that opens the app.

### Refresh
- `TaskScheduler` add/update/delete/setEnabled and `ReminderScheduler.schedule` call `TodayWidget.refreshAll(context)`.
- `updatePeriodMillis` 30 min in the widget's XML; `ACTION_DATE_CHANGED` / `ACTION_TIMEZONE_CHANGED` and boot (the existing `TaskAlarmReceiver` path) also refresh.
- Calendar changes are seen at the next 30-minute refresh (no content observer).

## Left to the builder
- File and class names, layout XML details, how `NovaColors` become widget resources.
- Exact widget sizes (suggest 4x2 default, resizable down to 2x2).

## Open with the owner
- Stitch has no widget screen. The widget is built from `NovaDesign` colors and type unless the owner adds a widget screen in Stitch first.
