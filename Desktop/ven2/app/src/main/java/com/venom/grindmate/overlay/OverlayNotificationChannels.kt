package com.venom.grindmate.overlay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.venom.grindmate.R

object OverlayNotificationChannels {
    const val FOREGROUND_ID = "grind_foreground"

    fun ensureCreated(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            FOREGROUND_ID,
            context.getString(R.string.channel_foreground_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.channel_foreground_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }
}
