package com.venom.grindmate.memory

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.venom.grindmate.receiver.ReminderAlarmReceiver

/**
 * Schedules one exact AlarmManager alarm per reminder so reminders fire ON TIME and
 * INDEPENDENTLY of the foreground service's poll loop (which previously was the only trigger:
 * if the loop died or the service wasn't running, reminders never fired).
 *
 * The 15 s reminder scan in GrindForegroundService is kept as a safety net; both paths converge
 * on the same fire logic, so a reminder is only ever delivered once.
 *
 * Exact-alarm permission: on Android 12+ `SCHEDULE_EXACT_ALARM` may be revoked (denied by
 * default on 14+ for most apps). We degrade gracefully to a windowed inexact alarm — up to
 * ~10 min late in the worst case, and the poll safety net usually catches it much sooner.
 */
object ReminderScheduler {

    private const val TAG = "ReminderScheduler"

    /** Inexact fallback window. Android clamps windows below 10 min up anyway. */
    private const val FALLBACK_WINDOW_MS = 10 * 60_000L

    fun schedule(context: Context, reminder: LockInReminder) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = pendingIntent(context, reminder.id)
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        try {
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, reminder.triggerTimeMs, pi)
            } else {
                am.setWindow(AlarmManager.RTC_WAKEUP, reminder.triggerTimeMs, FALLBACK_WINDOW_MS, pi)
                // Inexact alarms fire MINUTES late under Doze (users saw a "5 min" reminder land
                // after ~20). Ask, once, for the "Alarms & reminders" special access that makes
                // reminders exact. Tapping the notification opens the system toggle for this app.
                promptForExactAlarmAccess(context)
            }
            Log.d(TAG, "Scheduled reminder ${reminder.id} exact=$canExact " +
                "in ${(reminder.triggerTimeMs - System.currentTimeMillis()) / 1000}s")
        } catch (se: SecurityException) {
            // Permission raced away between the check and the call — fall back to inexact.
            Log.w(TAG, "Exact alarm denied, falling back to window", se)
            runCatching { am.setWindow(AlarmManager.RTC_WAKEUP, reminder.triggerTimeMs, FALLBACK_WINDOW_MS, pi) }
        }
    }

    /**
     * One-time notification asking the user to grant "Alarms & reminders" (SCHEDULE_EXACT_ALARM),
     * which is denied by default on Android 14+. Without it every reminder can drift up to ~10
     * minutes late (worse under Doze). Re-armed only if the user later revokes the access again.
     */
    private fun promptForExactAlarmAccess(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val prefs = context.getSharedPreferences("venom_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("exact_alarm_prompted", false)) return
        prefs.edit().putBoolean("exact_alarm_prompted", true).apply()

        val nm = context.getSystemService(android.app.NotificationManager::class.java) ?: return
        com.venom.grindmate.receiver.ReminderAlarmReceiver.ensureChannel(context)
        val settingsIntent = Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
            .setData(android.net.Uri.fromParts("package", context.packageName, null))
        val open = PendingIntent.getActivity(
            context, 9101, settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = androidx.core.app.NotificationCompat.Builder(
            context, com.venom.grindmate.receiver.ReminderAlarmReceiver.CHANNEL_ID
        )
            .setSmallIcon(com.venom.grindmate.R.drawable.ic_stat_grind)
            .setContentTitle("Make reminders exact")
            .setContentText("Allow \"Alarms and reminders\" so KRIX can remind you on time, not minutes late.")
            .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(
                "Android is delaying KRIX's reminders to save battery. Tap here and allow \"Alarms and reminders\" so they fire exactly on time."))
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { nm.notify(9101, notif) }
    }

    fun cancel(context: Context, reminderId: String) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(pendingIntent(context, reminderId))
    }

    /** Re-arms alarms for every stored reminder — call after boot (alarms don't survive it). */
    fun rescheduleAll(context: Context) {
        val memory = LockInMemory(context.applicationContext)
        val pending = memory.getPendingReminders()
        pending.forEach { schedule(context, it) }
        if (pending.isNotEmpty()) Log.d(TAG, "Rescheduled ${pending.size} reminder(s) after boot")
    }

    private fun pendingIntent(context: Context, id: String): PendingIntent {
        val intent = Intent(context, ReminderAlarmReceiver::class.java)
            .setAction(ReminderAlarmReceiver.ACTION_REMINDER_DUE)
            .putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID, id)
        return PendingIntent.getBroadcast(
            context,
            id.hashCode(),  // unique-per-reminder so alarms don't overwrite each other
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
