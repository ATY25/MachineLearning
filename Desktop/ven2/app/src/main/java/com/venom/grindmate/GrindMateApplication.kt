package com.venom.grindmate

import android.app.Application
import com.venom.grindmate.overlay.OverlayNotificationChannels
import com.venom.grindmate.speech.SherpaTtsClient
import com.venom.grindmate.widget.KrixWidgetProvider

class GrindMateApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        OverlayNotificationChannels.ensureCreated(this)
        // Warm the on-device voice engine as soon as the process starts (background thread inside),
        // so when KRIX is summoned the model is already loaded and the first line speaks promptly
        // instead of trailing the instant on-screen caption by a few seconds.
        SherpaTtsClient.prewarm(this)
        // Whenever the app process starts (first launch, boot, or a process restart) push fresh
        // data to any placed widget. On a brand-new install the OS holds the app in the "stopped"
        // state and won't deliver widget-update broadcasts until the app is opened once — this
        // makes the widget snap to real data the moment that first launch happens.
        KrixWidgetProvider.refresh(this)
    }
}
