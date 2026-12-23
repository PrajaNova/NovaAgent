package com.prajanova.agent.platform.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.widget.RemoteViews
import com.prajanova.agent.R
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.app.MainActivity
import com.prajanova.agent.host.phone.CalRange
import com.prajanova.agent.host.phone.CalendarReader
import com.prajanova.agent.host.phone.calendarWindow
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The "Today" Home screen widget: today's calendar events, scheduled tasks and reminders, each with a tick. */
class TodayWidget : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> refresh(context)
            else -> super.onReceive(context, intent)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) = refresh(context)

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val pending = goAsync()
        AppGraph.bgScope.launch {
            try {
                appWidgetIds.forEach { runCatching { AppGraph.widgets.removeWidget(it.toLong()) } }
            } finally {
                pending.finish()
            }
        }
    }

    private fun refresh(context: Context) {
        val pending = goAsync()
        AppGraph.bgScope.launch {
            try {
                update(context.applicationContext)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val DEFAULT_TEMPLATE = """{"kind":"today","title":"Today","sources":["calendar","tasks","reminders"]}"""
        private val HEADER_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM", Locale.getDefault())

        /** Redraws every placed Today widget, in the background. Safe to call when none is placed. */
        fun refreshAll(context: Context) {
            val app = context.applicationContext
            AppGraph.bgScope.launch { runCatching { update(app) } }
        }

        internal suspend fun update(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, TodayWidget::class.java))
            if (ids.isEmpty()) return
            val store = AppGraph.widgets
            val zone = ZoneId.systemDefault()
            val now = LocalDateTime.now()
            val today = now.toLocalDate()
            val startOfDay = today.atStartOfDay(zone).toInstant().toEpochMilli()
            val endOfDay = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

            store.pruneTicks(":$today")
            store.pruneReminders(today.minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())

            val calendar = CalendarReader.create(context)
            val (from, to) = calendarWindow(CalRange.TODAY, now, zone)
            val items = todayItems(
                events = calendar.events(from, to),
                tasks = AppGraph.taskScheduler.tasks.first(),
                reminders = store.remindersBetween(startOfDay, endOfDay),
                ticks = store.ticks().toSet(),
                now = now,
                zone = zone,
            )
            val askCalendar = !calendar.hasPermission()

            ids.forEach { id ->
                if (store.template(id.toLong()) == null) store.setTemplate(id.toLong(), DEFAULT_TEMPLATE)
                manager.updateAppWidget(id, views(context, id, items, askCalendar, today.format(HEADER_DATE)))
            }
        }

        private fun views(
            context: Context,
            appWidgetId: Int,
            items: List<TodayItem>,
            askCalendar: Boolean,
            dateText: String,
        ): RemoteViews {
            val root = RemoteViews(context.packageName, R.layout.widget_today)
            root.setTextViewText(R.id.today_date, dateText)
            root.setOnClickPendingIntent(
                R.id.today_logo,
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            // Collection rows can only tap through one template; WidgetActionActivity reads what each row filled in.
            root.setPendingIntentTemplate(
                R.id.today_list,
                PendingIntent.getActivity(
                    context,
                    appWidgetId,
                    Intent(context, WidgetActionActivity::class.java),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            val collection = RemoteViews.RemoteCollectionItems.Builder()
                .setHasStableIds(true)
                .setViewTypeCount(1)
            if (askCalendar) {
                collection.addItem(Long.MIN_VALUE, allowCalendarRow(context))
            }
            items.forEach { collection.addItem(it.tickKey.hashCode().toLong(), row(context, it)) }
            root.setRemoteAdapter(R.id.today_list, collection.build())
            root.setEmptyView(R.id.today_list, R.id.today_empty)
            return root
        }

        private fun row(context: Context, item: TodayItem): RemoteViews {
            val row = RemoteViews(context.packageName, R.layout.widget_today_row)
            val dim = context.getColor(R.color.nova_on_surface_variant)
            row.setTextViewText(R.id.row_time, item.timeText)
            val title = SpannableString(item.title)
            if (item.ticked) title.setSpan(StrikethroughSpan(), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            row.setTextViewText(R.id.row_title, title)
            row.setTextColor(R.id.row_title, if (item.past || item.ticked) dim else context.getColor(R.color.nova_on_surface))
            row.setCompoundButtonChecked(R.id.row_tick, item.ticked)
            row.setOnCheckedChangeResponse(
                R.id.row_tick,
                RemoteViews.RemoteResponse.fromFillInIntent(WidgetActionActivity.tickIntent(item.tickKey)),
            )
            row.setOnClickFillInIntent(R.id.row_root, WidgetActionActivity.openIntent(item))
            return row
        }

        private fun allowCalendarRow(context: Context): RemoteViews {
            val row = RemoteViews(context.packageName, R.layout.widget_today_row)
            row.setTextViewText(R.id.row_time, "")
            row.setTextViewText(R.id.row_title, context.getString(R.string.widget_today_allow_calendar))
            row.setTextColor(R.id.row_title, context.getColor(R.color.nova_accent))
            row.setViewVisibility(R.id.row_tick, android.view.View.INVISIBLE)
            row.setOnClickFillInIntent(R.id.row_root, WidgetActionActivity.openAppIntent())
            return row
        }
    }
}
