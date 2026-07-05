package com.venom.grindmate.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.venom.grindmate.MainActivity
import com.venom.grindmate.R
import com.venom.grindmate.memory.LockInMemory
import com.venom.grindmate.service.GrindForegroundService

/**
 * Home-screen widget: today's monitored-app usage with a progress bar, ACTIVE/IDLE state,
 * a monitoring toggle, and a "Talk" button that summons KRIX on demand.
 *
 * Button taps are delivered as broadcasts to [WidgetActionReceiver] (non-exported, see the
 * security note there), so they do their job WITHOUT opening the app. Only tapping the KRIX
 * name/usage opens the app. Updates are pushed from [GrindForegroundService] on state change,
 * on the system's periodic update, and when the app is opened.
 *
 * This provider itself must stay `exported="true"` (the launcher delivers APPWIDGET_UPDATE
 * to it), which is exactly why it now contains NO action handling, rendering only.
 */
class KrixWidgetProvider : AppWidgetProvider() {

    companion object {

        /** Re-renders every placed instance of the widget. Safe to call from anywhere. */
        fun refresh(context: Context) {
            val mgr = AppWidgetManager.getInstance(context) ?: return
            val ids = mgr.getAppWidgetIds(
                ComponentName(context, KrixWidgetProvider::class.java)
            )
            for (id in ids) updateWidget(context, mgr, id)
        }

        private fun updateWidget(context: Context, mgr: AppWidgetManager, id: Int) {
          try {
            val views = RemoteViews(context.packageName, R.layout.widget_krix)
            val running = GrindForegroundService.isRunning
            val memory = LockInMemory(context.applicationContext)
            val usedMin = (memory.getTodayUsageMs() / 60_000L).toInt()
            val limit = memory.dailyLimitMinutes
            val reached = usedMin >= limit

            views.setTextViewText(R.id.widget_usage, "${usedMin}m / ${limit}m today")
            views.setTextViewText(
                R.id.widget_subtitle,
                if (reached) "Limit spent" else "${(limit - usedMin).coerceAtLeast(0)}m left"
            )
            views.setProgressBar(R.id.widget_progress, limit.coerceAtLeast(1), usedMin, false)
            views.setTextViewText(
                R.id.widget_status,
                context.getString(if (running) R.string.hero_status_active else R.string.hero_status_idle)
            )
            views.setTextViewText(
                R.id.widget_toggle,
                context.getString(if (running) R.string.widget_toggle_on else R.string.widget_toggle_off)
            )
            views.setInt(
                R.id.widget_status_dot, "setBackgroundResource",
                if (running) R.drawable.bg_status_granted else R.drawable.bg_status_denied
            )

            views.setOnClickPendingIntent(
                R.id.widget_toggle,
                broadcast(context, WidgetActionReceiver.ACTION_TOGGLE, 101)
            )
            views.setOnClickPendingIntent(
                R.id.widget_talk,
                broadcast(context, WidgetActionReceiver.ACTION_TALK, 102)
            )
            // Only the title/usage area opens the app.
            val openApp = PendingIntent.getActivity(
                context, 100,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            views.setOnClickPendingIntent(R.id.widget_header, openApp)

            mgr.updateAppWidget(id, views)
          } catch (t: Throwable) {
            android.util.Log.e("KrixWidget", "updateWidget failed: ${t.message}", t)
          }
        }

        /** Button taps go to the NON-EXPORTED [WidgetActionReceiver] (does NOT open the app). */
        private fun broadcast(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, WidgetActionReceiver::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                context, requestCode, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }

    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        for (id in ids) updateWidget(context, mgr, id)
    }
}
