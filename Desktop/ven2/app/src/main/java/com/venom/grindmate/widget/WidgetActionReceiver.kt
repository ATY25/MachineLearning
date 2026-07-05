package com.venom.grindmate.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.venom.grindmate.service.GrindForegroundService

/**
 * Handles the widget's TOGGLE / TALK button taps.
 *
 * SECURITY — why this class exists (was: handled inside [KrixWidgetProvider]):
 * A widget provider MUST be `exported="true"` so the launcher/system can deliver
 * APPWIDGET_UPDATE broadcasts to it. But that also meant ANY app on the device could send our
 * TOGGLE/TALK actions to it and silently stop usage monitoring or pop the KRIX overlay —
 * unauthenticated control of the app's core features (see SECURITY_AUDIT.md #9).
 *
 * This receiver is `exported="false"`, so the OS refuses broadcasts from every other app.
 * Our own widget buttons still work because their PendingIntents are created BY this app —
 * a PendingIntent fires with its creator's identity, and same-app broadcasts are always
 * allowed to reach non-exported receivers. Net effect: identical behavior for the user,
 * zero external attack surface. [KrixWidgetProvider] now only renders the widget.
 */
class WidgetActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_TOGGLE = "com.venom.grindmate.widget.TOGGLE"
        const val ACTION_TALK = "com.venom.grindmate.widget.TALK"

        /** Ignore button taps that arrive faster than this — spamming start/stop on a
         *  foreground service races the system's "must call startForeground in time" window
         *  and crashes the app with an uncatchable RemoteServiceException. */
        private const val DEBOUNCE_MS = 1500L
        @Volatile private var lastActionAt = 0L
    }

    override fun onReceive(context: Context, intent: Intent) {
        val act = intent.action
        if (act != ACTION_TOGGLE && act != ACTION_TALK) return

        // Debounce: collapse rapid spam taps into one action so we never start/stop the
        // foreground service in a tight loop (which crashes the app).
        val now = SystemClock.elapsedRealtime()
        if (now - lastActionAt < DEBOUNCE_MS) {
            KrixWidgetProvider.refresh(context)
            return
        }
        lastActionAt = now

        // Any failure here must not crash — a BroadcastReceiver throwing takes down the app.
        runCatching {
            when (act) {
                ACTION_TOGGLE -> {
                    if (GrindForegroundService.isRunning) {
                        context.stopService(GrindForegroundService.buildStartIntent(context))
                    } else {
                        ContextCompat.startForegroundService(
                            context, GrindForegroundService.buildStartIntent(context)
                        )
                    }
                }
                ACTION_TALK -> {
                    // Summon also (re)starts the service; if it's already running this just
                    // delivers the summon action without a second start.
                    if (GrindForegroundService.isRunning) {
                        context.startService(GrindForegroundService.buildSummonIntent(context))
                    } else {
                        ContextCompat.startForegroundService(
                            context, GrindForegroundService.buildSummonIntent(context)
                        )
                    }
                }
            }
        }.onFailure { android.util.Log.e("KrixWidget", "action failed: ${it.message}") }
        KrixWidgetProvider.refresh(context)
    }
}
