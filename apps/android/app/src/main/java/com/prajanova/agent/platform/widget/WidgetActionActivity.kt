package com.prajanova.agent.platform.widget

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Intent
import android.os.Bundle
import android.provider.CalendarContract
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.app.MainActivity
import kotlinx.coroutines.launch

/**
 * Handles a tap on a Today widget row, then closes without showing anything. Rows in a widget list share one tap
 * target, and an activity (not a broadcast) may open another app or NovaAgent from the Home screen.
 */
class WidgetActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val i = intent
        when (i?.getStringExtra(EXTRA_ACTION)) {
            ACTION_TICK -> i.getStringExtra(EXTRA_KEY)?.let { key ->
                val app = applicationContext
                AppGraph.bgScope.launch {
                    runCatching { AppGraph.widgets.toggleTick(key) }
                    TodayWidget.update(app)
                }
            }
            ACTION_EVENT -> {
                val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, i.getLongExtra(EXTRA_EVENT_ID, 0))
                val view = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    startActivity(view)
                } catch (_: ActivityNotFoundException) {
                    startActivity(appIntent(null))
                }
            }
            ACTION_OPEN -> startActivity(appIntent(i.getStringExtra(EXTRA_ROUTE)))
        }
        finish()
    }

    private fun appIntent(route: String?): Intent =
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .apply { if (route != null) putExtra(MainActivity.EXTRA_ROUTE, route) }

    companion object {
        private const val EXTRA_ACTION = "widget_action"
        private const val EXTRA_KEY = "tick_key"
        private const val EXTRA_EVENT_ID = "event_id"
        private const val EXTRA_ROUTE = "route"
        private const val ACTION_TICK = "tick"
        private const val ACTION_EVENT = "event"
        private const val ACTION_OPEN = "open"

        fun tickIntent(tickKey: String): Intent =
            Intent().putExtra(EXTRA_ACTION, ACTION_TICK).putExtra(EXTRA_KEY, tickKey)

        fun openAppIntent(): Intent = Intent().putExtra(EXTRA_ACTION, ACTION_OPEN)

        /** What tapping [item]'s row opens: the event in the calendar app, the task in NovaAgent, or NovaAgent. */
        fun openIntent(item: TodayItem): Intent = when (item.kind) {
            TodayKind.EVENT -> Intent()
                .putExtra(EXTRA_ACTION, ACTION_EVENT)
                .putExtra(EXTRA_EVENT_ID, item.id.substringBefore('-').toLongOrNull() ?: 0L)
            TodayKind.TASK -> openAppIntent().putExtra(EXTRA_ROUTE, "scheduled_task:${item.id}")
            TodayKind.REMINDER -> openAppIntent()
        }
    }
}
