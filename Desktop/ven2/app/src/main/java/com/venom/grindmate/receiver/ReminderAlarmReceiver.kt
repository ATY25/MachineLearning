package com.venom.grindmate.receiver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.venom.grindmate.MainActivity
import com.venom.grindmate.R
import com.venom.grindmate.memory.LockInMemory
import com.venom.grindmate.memory.LockInReminder
import com.venom.grindmate.service.GrindForegroundService

/**
 * Fired by AlarmManager exactly when a reminder is due (see ReminderScheduler).
 *
 * Delivery:
 *  - Service running → hand off to GrindForegroundService, which announces it in KRIX's voice
 *    (and falls back to a notification itself if the speech pipeline is unavailable).
 *  - Service not running → post a notification directly. Reminders now ALWAYS deliver, even
 *    when monitoring is off — previously they silently never fired.
 */
class ReminderAlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "ReminderAlarm"
        const val ACTION_REMINDER_DUE = "com.venom.grindmate.ACTION_REMINDER_DUE"
        const val EXTRA_REMINDER_ID = "reminder_id"
        const val CHANNEL_ID = "krix_reminders"

        /** Creates the reminders channel (no-op if it already exists). */
        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "KRIX reminders", NotificationManager.IMPORTANCE_HIGH
                ).apply { description = "Timed reminders you asked KRIX to keep" }
            )
        }

        /** Posts the reminder as a heads-up notification. Shared fallback for all paths. */
        fun postNotification(context: Context, reminder: LockInReminder) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID, "KRIX reminders", NotificationManager.IMPORTANCE_HIGH
                    ).apply { description = "Timed reminders you asked KRIX to keep" }
                )
            }
            val open = PendingIntent.getActivity(
                context, reminder.id.hashCode(),
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_grind)
                .setContentTitle("We remember.")
                .setContentText(reminder.task)
                .setStyle(NotificationCompat.BigTextStyle().bigText(reminder.task))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
            // Without POST_NOTIFICATIONS the call is a silent no-op on 13+; nothing else we can do.
            runCatching { nm.notify(reminder.id.hashCode(), notif) }
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_REMINDER_DUE) return
        val id = intent.getStringExtra(EXTRA_REMINDER_ID) ?: return
        val app = context.applicationContext
        Log.d(TAG, "Alarm fired for reminder $id (serviceRunning=${GrindForegroundService.isRunning})")

        if (GrindForegroundService.isRunning) {
            // Voice path — the service owns the speech pipeline and the single-delivery guard.
            val fire = Intent(app, GrindForegroundService::class.java)
                .setAction(GrindForegroundService.ACTION_FIRE_REMINDER)
                .putExtra(GrindForegroundService.EXTRA_REMINDER_ID, id)
            runCatching { app.startService(fire) }
                .onFailure {
                    Log.w(TAG, "startService failed, delivering as notification", it)
                    deliverAsNotification(app, id)
                }
        } else {
            deliverAsNotification(app, id)
        }
    }

    private fun deliverAsNotification(context: Context, id: String) {
        val memory = LockInMemory(context)
        val reminder = memory.getPendingReminders().firstOrNull { it.id == id } ?: return
        postNotification(context, reminder)
        memory.deleteReminder(reminder.id)
    }
}
