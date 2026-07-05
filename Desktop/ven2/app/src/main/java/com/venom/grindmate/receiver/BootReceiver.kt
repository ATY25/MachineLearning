package com.venom.grindmate.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.venom.grindmate.memory.ReminderScheduler
import com.venom.grindmate.service.BubbleService
import com.venom.grindmate.service.GrindForegroundService

/**
 * Restarts monitoring after reboot so the app continues working off-screen, and restores the
 * floating summon bubble if the user had it enabled.
 *
 * Also handles ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED: when the user grants
 * "Alarms and reminders", every pending reminder is immediately re-armed as an EXACT alarm
 * (alarms scheduled before the grant would otherwise stay inexact and keep firing late).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            intent?.action == android.app.AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        ) {
            runCatching { ReminderScheduler.rescheduleAll(context.applicationContext) }
            return
        }
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val start = GrindForegroundService.buildStartIntent(context.applicationContext).apply {
            putExtra(GrindForegroundService.EXTRA_FROM_BOOT, true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(context.applicationContext, start)
        } else {
            context.applicationContext.startService(start)
        }
        // Bring the floating bubble back if it was left on.
        runCatching { BubbleService.startIfEnabled(context.applicationContext) }
        // Alarms don't survive a reboot — re-arm every pending reminder.
        runCatching { ReminderScheduler.rescheduleAll(context.applicationContext) }
    }
}
