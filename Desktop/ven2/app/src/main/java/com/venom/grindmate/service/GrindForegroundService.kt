package com.venom.grindmate.service

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.venom.grindmate.KrixChatActivity
import com.venom.grindmate.MainActivity
import com.venom.grindmate.R
import com.venom.grindmate.memory.LockInMemory
import com.venom.grindmate.memory.LockInReminder
import com.venom.grindmate.monitor.AppUsageMonitor
import com.venom.grindmate.receiver.ReminderAlarmReceiver
import com.venom.grindmate.overlay.BreatheLockOverlay
import com.venom.grindmate.overlay.OverlayNotificationChannels
import com.venom.grindmate.speech.SpeechPipeline
import com.venom.grindmate.widget.KrixWidgetProvider

class GrindForegroundService : Service() {

    companion object {
        private const val TAG = "GrindService"
        private const val NOTIFICATION_ID = 1001
        // Adaptive polling. Continuously querying UsageStats every second is the single biggest
        // background CPU cost and the main cause of lag on low-end devices, yet a 1s cadence is
        // only actually needed while we're counting down the grace window after a limit breach.
        // We therefore poll fast only when it matters and back right off the rest of the time:
        //   • IDLE_POLL    — no monitored app in front: just watching for one to open.
        //   • ACTIVE_POLL  — in a monitored app, limit NOT yet spent: accrue usage at a sane rate.
        //   • GRACE_POLL   — limit spent, in a monitored app: time the grace delay precisely.
        // NOTE: keep GRACE_POLL ≤ AppUsageMonitor.MAX_DELTA_MS so usage accrual isn't clamped.
        private const val IDLE_POLL_MS = 5000L
        private const val ACTIVE_POLL_MS = 2000L
        private const val GRACE_POLL_MS = 1000L
        /** Don't re-scan the reminder store more often than this, independent of poll cadence.
         *  (The scan is now just a SAFETY NET — exact AlarmManager alarms are the primary
         *  trigger, see ReminderScheduler.) */
        private const val REMINDER_SCAN_INTERVAL_MS = 15_000L
        /** Reminders more overdue than this are delivered as a quiet notification instead of a
         *  surprise voice line — stops the back-to-back announcement spam after the service was
         *  down and several reminders piled up. */
        private const val VOICE_DELIVERY_MAX_LATE_MS = 10 * 60_000L
        /** Sent by ReminderAlarmReceiver when a reminder's exact alarm fires. */
        const val ACTION_FIRE_REMINDER = "com.venom.grindmate.ACTION_FIRE_REMINDER"
        const val EXTRA_REMINDER_ID = "extra_reminder_id"
        const val ACTION_STOP_CONVERSATION = "com.venom.grindmate.ACTION_STOP_CONVERSATION"
        const val ACTION_SERVICE_STATE_CHANGED = "com.venom.grindmate.ACTION_SERVICE_STATE_CHANGED"
        /** Start the service with this action to summon KRIX for an on-demand chat (widget "Talk"). */
        const val ACTION_SUMMON_KRIX = "com.venom.grindmate.ACTION_SUMMON_KRIX"
        /** Start the service with this action + EXTRA_TEXT to deliver a typed message from the
         *  KRIX chat screen (KrixChatActivity), which handles the keyboard reliably. */
        const val ACTION_TYPED_MESSAGE = "com.venom.grindmate.ACTION_TYPED_MESSAGE"
        /** Start the service with this action to open the mic (mic button on the chat screen). */
        const val ACTION_START_LISTENING = "com.venom.grindmate.ACTION_START_LISTENING"
        /** Broadcast each line KRIX speaks so the chat screen can show it live. */
        const val ACTION_KRIX_SAID = "com.venom.grindmate.ACTION_KRIX_SAID"
        /** Broadcasts that drive KRIX's on-screen presence (the floating bubble + the chat screen):
         *  the current mood for the face, and whether KRIX is speaking / listening. */
        const val ACTION_KRIX_MOOD = "com.venom.grindmate.ACTION_KRIX_MOOD"
        const val ACTION_KRIX_SPEAKING = "com.venom.grindmate.ACTION_KRIX_SPEAKING"
        const val ACTION_KRIX_LISTENING = "com.venom.grindmate.ACTION_KRIX_LISTENING"
        /** KRIX is fetching/generating a reply — drives the "thinking…" indicator + bubble animation.
         *  EXTRA_ACTIVE = on/off, EXTRA_TEXT = kind ("web" | "read" | "think"). */
        const val ACTION_KRIX_THINKING = "com.venom.grindmate.ACTION_KRIX_THINKING"
        /** Broadcast by the chat screen so a temporary bubble stays up while the text box is open. */
        const val ACTION_CHAT_OPENED = "com.venom.grindmate.ACTION_CHAT_OPENED"
        const val ACTION_CHAT_CLOSED = "com.venom.grindmate.ACTION_CHAT_CLOSED"
        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_ACTIVE = "extra_active"
        const val EXTRA_FROM_BOOT = "extra_from_boot"
        private const val PREFS_NAME = "venom_prefs"

        @Volatile var isRunning = false

        private val OPENING_LINES = arrayOf(
            "You hit your limit for today. Every second past it is a second someone else is grinding. Put it down. Now.",
            "Time's up. You have been on here long enough. We feel the weakness in you. Fight it. Close the app.",
            "This app will not build your future. We will not let you throw it away like this. Get back to work.",
            "Do you think the people you admire scroll past their limit? They do not. Neither should we.",
            "This is not rest. This is surrender. We do not surrender. Put the phone down and move.",
            "We can feel you sinking past the line. Stop. Whatever you were working on — go back to it. Right now.",
            "You set a limit for a reason. You blew through it. Move before the momentum dies."
        )

        /** Shown during the breathe countdown. Rotated (when enabled) so it never feels canned. */
        private val BREATHE_LINES = arrayOf(
            "Breathe. Just breathe with us.",
            "Eyes here. In... and out.",
            "Hold on. One breath, together.",
            "Slow down. We've got a second."
        )

        /** Shown with the Close / Extend buttons after the countdown. */
        private val CHOICE_LINES = arrayOf(
            "Okay. Close it, or you want a few more minutes?",
            "Your call. Shut it down, or take a little more?",
            "Decide: out now, or a few more minutes?",
            "We're at the line. Close it, or push it a bit?"
        )

        /** Friendlier openers for an on-demand "Talk" summon (not a limit-breach intervention). */
        private val SUMMON_LINES = arrayOf(
            "We are here. Talk to us.",
            "You called. What is on your mind?",
            "Speak. We are listening.",
            "Right here with you. What do you need?"
        )

        fun buildStartIntent(context: Context): Intent =
            Intent(context, GrindForegroundService::class.java)

        fun buildSummonIntent(context: Context): Intent =
            Intent(context, GrindForegroundService::class.java).setAction(ACTION_SUMMON_KRIX)
    }

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_STOP_CONVERSATION -> {
                    speech?.stopConversation()
                    breatheOverlay?.dismiss()
                    interventionActive = false
                    armedForSession = false
                    appMonitor?.resetSession()
                }
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    // Dedicated background thread for polling so UsageStats I/O never blocks the main thread
    private val pollThread = HandlerThread(
        "LockInPollThread", android.os.Process.THREAD_PRIORITY_BACKGROUND
    ).also { it.start() }
    private val pollHandler = Handler(pollThread.looper)

    // Accessed from both the poll thread and the main thread — must be @Volatile
    @Volatile private var appMonitor: AppUsageMonitor? = null
    @Volatile private var speech: SpeechPipeline? = null
    private lateinit var memory: LockInMemory
    // The 5-second breathe lock shown at the start of an intervention (when enabled). Lives on the
    // main thread only.
    private var breatheOverlay: BreatheLockOverlay? = null

    @Volatile private var armedForSession = true
    @Volatile private var interventionActive = false
    @Volatile private var wasMonitoredForeground = false
    // Tracks the extension's temporary grace so we can detect the moment it ends and guarantee KRIX
    // re-arms — otherwise an extension could leave the intervention flags stuck and KRIX would
    // "never come back" after the granted minutes ran out.
    @Volatile private var wasInTempGrace = false

    /** Last whole-minute usage value pushed to the home-screen widget (-1 = not yet rendered). */
    @Volatile private var lastWidgetMinute = -1

    /**
     * IDs of reminders that already have a pending speakAnnouncement post on the mainHandler.
     * Prevents the 500 ms poll from queuing the same reminder 10–20 times while speech plays,
     * which caused repeats. Thread-safe: written from poll thread, cleared from main thread.
     */
    private val inFlightReminders: MutableSet<String> =
        ConcurrentHashMap.newKeySet()

    /**
     * Wall-clock of the last reminder scan. Reminders are stored as JSON in (encrypted)
     * SharedPreferences, so checking them parses+decrypts the store every time. Doing that on
     * EVERY poll tick — up to once a second during the grace window — is needless disk/CPU churn
     * that contributes to the in-use lag. A reminder firing a few seconds late is imperceptible,
     * so we scan at most once every REMINDER_SCAN_INTERVAL_MS regardless of poll cadence.
     */
    @Volatile private var lastReminderScanMs = 0L

    private val pollRunnable = object : Runnable {
        override fun run() {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastReminderScanMs >= REMINDER_SCAN_INTERVAL_MS) {
                lastReminderScanMs = nowMs
                checkAndFireDueReminders()
            }

            val monitor = appMonitor
            if (monitor == null) {
                // BUGFIX: this used to `return` WITHOUT rescheduling, silently killing the whole
                // poll loop (and with it the reminder safety-net scan) until a service restart —
                // the "reminder never fired" symptom. Keep the loop alive at idle cadence.
                pollHandler.postDelayed(this, IDLE_POLL_MS)
                return
            }
            val state = monitor.tick()

            if (state.monitoredForeground != wasMonitoredForeground) {
                wasMonitoredForeground = state.monitoredForeground
                Log.d(TAG, "Monitored app foreground=${state.monitoredForeground} " +
                    "(today=${state.cumulativeTodayMs / 1000}s, limitReached=${state.limitReached})")
            }

            // Keep the home-screen widget's usage counter live while the service runs. The
            // widget renders whole minutes, so only re-render when that value changes —
            // refreshing every 1 s poll would needlessly churn RemoteViews. flush() first so
            // the widget reads an up-to-date persisted total (usage is otherwise batched to
            // disk in ~5 s windows, which is what made the widget look frozen/blank).
            val shownMinute = (state.cumulativeTodayMs / 60_000L).toInt()
            if (shownMinute != lastWidgetMinute) {
                lastWidgetMinute = shownMinute
                monitor.flush()
                KrixWidgetProvider.refresh(applicationContext)
            }

            if (!state.monitoredForeground) {
                // Left all monitored apps — re-arm so the next re-open can trigger again.
                armedForSession = true
                interventionActive = false
                monitor.resetSession()
                // Dismiss a breathe lock left hanging from a previous intervention, otherwise its
                // "showing" flag blocks the next one from ever appearing.
                breatheOverlay?.let { o -> if (o.isShowing()) mainHandler.post { o.dismiss() } }
            }

            // When the extension's temporary grace ends, force a clean re-arm so KRIX is guaranteed
            // to return once the granted minutes are up (fixes "extension grace never comes back").
            val inTempGrace = memory.isInTempGrace()
            if (wasInTempGrace && !inTempGrace) {
                // Don't reset the session timer here: the user has been scrolling through the whole
                // grace, so KRIX should return promptly now the minutes are up (not wait another
                // re-open grace).
                Log.d(TAG, "Extension grace expired — re-arming intervention")
                armedForSession = true
                interventionActive = false
            }
            wasInTempGrace = inTempGrace

            // Intervention only AFTER the daily limit is spent, and only once the user has
            // stayed in a monitored app for the configured grace delay since re-opening.
            val graceMs = memory.reopenGraceSeconds * 1000L
            if (state.monitoredForeground &&
                state.limitReached &&
                state.sessionContinuousMs >= graceMs &&
                armedForSession &&
                !interventionActive &&
                !memory.ignoreLimitsToday &&  // user chose to ignore limits for today
                !inTempGrace                  // a granted extension is still protecting them
            ) {
                Log.d(TAG, "Daily limit spent + grace elapsed (${state.sessionContinuousMs} ms) " +
                    "— triggering intervention")
                armedForSession = false
                interventionActive = true
                val pkg = state.monitoredPkg
                monitor.resetSession()
                triggerIntervention(pkg)
            }

            // Pick the next cadence from the current state: fast only while timing the grace
            // window, moderate while accruing usage in a monitored app, slow when idle.
            val nextDelay = when {
                !state.monitoredForeground -> IDLE_POLL_MS
                state.limitReached -> GRACE_POLL_MS
                else -> ACTIVE_POLL_MS
            }
            pollHandler.postDelayed(this, nextDelay)
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        broadcastStateChanged()
        memory = LockInMemory(applicationContext)
        // Drop any reminders the AI wrongly created before the system-prompt fix
        // (e.g. [REMIND] generated when user said "remember that…"). Anything due
        // more than 24 h ago is stale and should not fire.
        memory.clearStaleReminders()

        val filter = IntentFilter(ACTION_STOP_CONVERSATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stopReceiver, filter)
        }

        appMonitor = AppUsageMonitor(applicationContext, memory)
        speech = SpeechPipeline(applicationContext, mainHandler).apply {
            setListener(object : SpeechPipeline.Listener {
                // KRIX has no full-screen UI anymore — its presence is the floating bubble plus the
                // chat screen. Both live in other components, so we just broadcast KRIX's state and
                // let them react (bubble face/animation, chat caption + mic tint).
                override fun onListeningChanged(active: Boolean) {
                    sendBroadcast(
                        Intent(ACTION_KRIX_LISTENING).setPackage(packageName)
                            .putExtra(EXTRA_ACTIVE, active)
                    )
                }
                override fun onError(message: String) {}
                override fun onCaption(text: String) {
                    sendBroadcast(
                        Intent(ACTION_KRIX_SAID).setPackage(packageName).putExtra(EXTRA_TEXT, text)
                    )
                }
                override fun onSpeakingChanged(active: Boolean) {
                    sendBroadcast(
                        Intent(ACTION_KRIX_SPEAKING).setPackage(packageName)
                            .putExtra(EXTRA_ACTIVE, active)
                    )
                }
                override fun onThinking(active: Boolean, kind: String) {
                    sendBroadcast(
                        Intent(ACTION_KRIX_THINKING).setPackage(packageName)
                            .putExtra(EXTRA_ACTIVE, active)
                            .putExtra(EXTRA_TEXT, kind)
                    )
                }
                override fun onMood(mood: String) {
                    sendBroadcast(
                        Intent(ACTION_KRIX_MOOD).setPackage(packageName).putExtra(EXTRA_TEXT, mood)
                    )
                }
            })
            initialize {}
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand — action=${intent?.action}")
        startAsForeground()
        pollHandler.removeCallbacks(pollRunnable)
        pollHandler.post(pollRunnable)
        when (intent?.action) {
            ACTION_SUMMON_KRIX -> summonConversation()
            ACTION_START_LISTENING -> mainHandler.post { speech?.onLockInIconTapped() }
            ACTION_TYPED_MESSAGE ->
                intent.getStringExtra(EXTRA_TEXT)?.let { text ->
                    mainHandler.post { speech?.typeMessage(text) }
                }
            // Exact alarm fired (ReminderAlarmReceiver) — deliver that specific reminder.
            ACTION_FIRE_REMINDER ->
                intent.getStringExtra(EXTRA_REMINDER_ID)?.let { id ->
                    memory.getPendingReminders().firstOrNull { it.id == id }
                        ?.let { fireReminder(it) }
                }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        broadcastStateChanged()
        pollHandler.removeCallbacks(pollRunnable)
        pollThread.quitSafely()
        unregisterReceiverSafe()
        appMonitor?.flush()
        speech?.shutdown()
        mainHandler.post { breatheOverlay?.dismiss(); breatheOverlay = null }
        appMonitor = null; speech = null
        super.onDestroy()
    }

    private fun unregisterReceiverSafe() {
        try { unregisterReceiver(stopReceiver) } catch (_: IllegalArgumentException) {}
    }

    private fun startAsForeground() {
        val notification = NotificationCompat.Builder(this, OverlayNotificationChannels.FOREGROUND_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_body))
            .setSmallIcon(R.drawable.ic_stat_grind)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            try {
                ServiceCompat.startForeground(
                    this, NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } catch (e: Exception) {
                // API 34+ throws if the MICROPHONE FGS type starts without RECORD_AUDIO granted,
                // or when launched from the background (e.g. BootReceiver). Previously this
                // crashed the service silently — the activate button then appeared to "need two
                // clicks". Fall back to SPECIAL_USE only; mic features re-enable next manual start.
                Log.w(TAG, "Mic-type FGS start failed, falling back: ${e.message}")
                try {
                    ServiceCompat.startForeground(
                        this, NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } catch (e2: Exception) {
                    // Foreground start disallowed entirely (e.g. launched from background
                    // after boot). Stop quietly instead of crashing the whole app.
                    Log.e(TAG, "FGS start not allowed — stopping service: ${e2.message}")
                    stopSelf()
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun broadcastStateChanged() {
        sendBroadcast(
            Intent(ACTION_SERVICE_STATE_CHANGED).setPackage(packageName)
        )
        // Keep the home-screen widget's ACTIVE/IDLE state + toggle label in sync.
        KrixWidgetProvider.refresh(applicationContext)
    }

    private fun triggerIntervention(monitoredPkg: String? = null) {
        // New flow: a short BREATHE LOCK first (a forced pause), then a Close/Extend choice. The
        // old "straight to nagging chat" path is kept for when the breathe pause is toggled off.
        if (memory.breathePauseEnabled) {
            mainHandler.post { showBreatheLock(monitoredPkg) }
            return
        }
        startNagIntervention()
    }

    /** The classic intervention: bubble + chat + a spoken opening line. */
    private fun startNagIntervention() {
        BubbleService.summon(applicationContext)
        val line = OPENING_LINES.random()
        openChat(line)
        speakLine(line)
    }

    /**
     * Shows the breathe-lock overlay and handles the user's choice:
     *  • Close  → send them home (closing the app) and let the main grace re-arm before KRIX returns.
     *  • Extend → grant a diminishing temporary grace so KRIX backs off for a few minutes.
     */
    private fun showBreatheLock(monitoredPkg: String?) {
        if (breatheOverlay?.isShowing() == true) return
        val overlay = breatheOverlay ?: BreatheLockOverlay(applicationContext).also { breatheOverlay = it }

        val appLabel = monitoredPkg?.let { pkg ->
            try {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
            } catch (_: Exception) { "it" }
        } ?: "it"

        val rotate = memory.rotateReactions
        val breatheLine = if (rotate) BREATHE_LINES.random() else BREATHE_LINES[0]
        val choiceLine = if (rotate) CHOICE_LINES.random() else CHOICE_LINES[0]
        val canExtend = memory.extensionsRemainingToday() > 0
        val extendMinutes = if (canExtend) memory.nextExtensionMinutes() else 0

        val shown = overlay.show(
            appLabel = appLabel,
            breatheSeconds = memory.breatheDurationSeconds,
            canExtend = canExtend,
            extendMinutes = extendMinutes,
            eyeFollow = memory.eyeFollowEnabled,
            breatheLine = breatheLine,
            choiceLine = choiceLine,
            onClose = { mainHandler.post { onUserChoseClose() } },
            onExtend = { mainHandler.post { onUserChoseExtend() } }
        )
        // If the overlay couldn't attach (e.g. permission edge case), don't leave the user stuck —
        // fall back to the classic intervention so KRIX still shows up.
        if (!shown) startNagIntervention()
    }

    private fun onUserChoseClose() {
        // Close the app for them, then make KRIX wait out the configured "main grace" before it can
        // return — so re-opening doesn't instantly re-pop (kept light, not naggy).
        interventionActive = false
        armedForSession = true
        appMonitor?.resetSession()
        memory.tempGraceUntilMs = System.currentTimeMillis() + memory.reopenGraceSeconds * 1000L
        goHome()
    }

    private fun onUserChoseExtend() {
        val minutes = memory.grantExtension()  // sets tempGraceUntilMs (diminishing), or 0 if none left
        interventionActive = false
        armedForSession = true
        appMonitor?.resetSession()
        if (minutes > 0) {
            // A quick spoken acknowledgement (does NOT clear chat history like a full intervention).
            BubbleService.summon(applicationContext)
            // Fixed ladder now (15 first, then 10 forever): no "last one today" case anymore.
            val ack = if (memory.extensionsUsedToday() <= 1)
                "Fine. $minutes more minutes, then we move."
            else
                "$minutes more. We keep doing this, huh. Clock's running."
            speech?.speakAnnouncement(ack)
        } else {
            // No extensions left — fall back to the real intervention.
            startNagIntervention()
        }
    }

    /** Sends the user to the launcher, closing the monitored app. */
    private fun goHome() {
        try {
            startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {}
    }

    /**
     * Talk button (widget / in-app / QS tile): behaves exactly like tapping the bubble — bring KRIX
     * up (temporarily if the bubble is disabled) and open the text box where the user can talk/type.
     */
    private fun summonConversation() {
        BubbleService.summon(applicationContext)
        openChat()
    }

    private fun openChat(seedCaption: String? = null) {
        try {
            startActivity(
                Intent(this, KrixChatActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .apply {
                        if (!seedCaption.isNullOrBlank()) {
                            putExtra(KrixChatActivity.EXTRA_CAPTION, seedCaption)
                        }
                    }
            )
        } catch (_: Exception) {}
    }

    /**
     * Speaks a KRIX line. There is no full-screen UI anymore — the SpeechPipeline plays the audio
     * and broadcasts its state (mood/speaking/listening/caption), which the floating bubble and the
     * chat screen pick up. So an intervention is simply: the bubble talks + emotes.
     */
    private fun speakLine(line: String) {
        val sp = speech ?: return
        mainHandler.post { sp.beginIntervention(line) }
    }

    private fun checkAndFireDueReminders() {
        // Safety-net scan (primary trigger is the exact alarm → ACTION_FIRE_REMINDER).
        // Only process ONE reminder per poll cycle.
        // If we queue multiple at once they all hit pipelineBusy on the main thread and
        // bounce back via onRejected, re-adding themselves next tick — causing rapid-fire spam.
        val reminder = memory.getDueReminders()
            .firstOrNull { !inFlightReminders.contains(it.id) } ?: return
        fireReminder(reminder)
    }

    /**
     * Single delivery path for BOTH triggers (exact alarm + safety-net scan). The inFlight
     * guard makes double delivery impossible when the two race.
     */
    private fun fireReminder(reminder: LockInReminder) {
        if (!inFlightReminders.add(reminder.id)) return  // already being delivered

        // Very-late reminders (service was down, device was off…) go out as a quiet notification:
        // several of them queuing up as back-to-back voice lines was a big part of the "spammy"
        // behavior, and a surprise voice line about something from an hour ago is jarring anyway.
        val overdueMs = System.currentTimeMillis() - reminder.triggerTimeMs
        if (overdueMs > VOICE_DELIVERY_MAX_LATE_MS) {
            ReminderAlarmReceiver.postNotification(applicationContext, reminder)
            memory.deleteReminder(reminder.id)
            inFlightReminders.remove(reminder.id)
            return
        }

        val text = "We remember. ${reminder.task}. Handle it now."
        speech?.speakAnnouncement(
            text = text,
            onDelivered = {
                // Pipeline accepted the speech — safe to delete the reminder now
                memory.deleteReminder(reminder.id)
                inFlightReminders.remove(reminder.id)
            },
            onRejected = {
                // Pipeline busy (KRIX mid-speech) — release the ID; the 15 s safety-net scan
                // retries shortly, so the reminder still lands as a voice line moments later.
                inFlightReminders.remove(reminder.id)
            }
        ) ?: run {
            // Speech pipeline gone (service stopping) — notification fallback so the reminder
            // still ALWAYS delivers instead of silently waiting for a restart.
            ReminderAlarmReceiver.postNotification(applicationContext, reminder)
            memory.deleteReminder(reminder.id)
            inFlightReminders.remove(reminder.id)
        }
    }
}
