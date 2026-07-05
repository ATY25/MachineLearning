package com.venom.grindmate.monitor

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.SystemClock
import com.venom.grindmate.memory.LockInMemory

/**
 * Tracks how much time the user spends in ANY of the monitored apps (see
 * [LockInMemory.monitoredApps]) on a single shared counter.
 *
 * Two timers are kept:
 *  - CUMULATIVE DAILY usage — the combined foreground time across every monitored app for
 *    the current day. It is NOT reset when the user closes/switches an app; it keeps adding
 *    up across sessions and only resets at midnight. Persisted via [LockInMemory] so it
 *    survives a service restart or reboot within the same day. This is what's compared
 *    against the daily limit.
 *  - SESSION CONTINUOUS time — how long a monitored app has been continuously in the
 *    foreground right now. Resets the moment the user leaves all monitored apps. Once the
 *    daily limit is spent, this drives the "grace delay before KRIX appears on re-open".
 */
class AppUsageMonitor(
    private val context: Context,
    private val memory: LockInMemory
) {

    companion object {
        /**
         * On the FIRST poll we look this far back to seed which app is currently in front
         * (covers an app opened shortly before the service started). Only paid once — later
         * polls scan just the slice since the previous poll, so this can be generous without
         * the per-tick CPU cost that the old fixed 15 s window incurred.
         */
        private const val SEED_QUERY_MS = 60_000L
        /** Re-scan this much overlap each poll so a transition right on the boundary isn't missed. */
        private const val OVERLAP_MS = 2_000L
        /** Clamp per-tick deltas so a paused/sleeping poll thread can't dump huge time. */
        private const val MAX_DELTA_MS = 5_000L
    }

    private val usageStatsManager: UsageStatsManager =
        context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager

    private var sessionContinuousMs: Long = 0L
    private var lastTickUptime: Long = 0L
    // Throttle SharedPreferences writes — flush accrued usage roughly every 5 s instead of
    // every 500 ms poll. The unsaved remainder is also folded into the live total we return.
    private var unsavedMs: Long = 0L

    // Sticky foreground tracking. The previous implementation re-derived the foreground app
    // from a fixed 15 s event window every poll, so once the user sat in an app for longer than
    // that window with no further transitions (i.e. actually doomscrolling), there were no
    // events left to see and detection returned null — the service then believed they'd left,
    // reset the session timer, and never fired the intervention. We now remember the current
    // foreground package and only change it when an actual FG/BG transition event says so.
    private var currentForegroundPkg: String? = null
    private var lastEventQueryEnd: Long = 0L
    /** The monitored package resolved on the most recent tick (null when none in front). */
    private var lastMonitoredPkg: String? = null

    /** Clears the per-session continuous timer. Does NOT touch the cumulative daily total. */
    fun resetSession() {
        sessionContinuousMs = 0L
        lastTickUptime = 0L
    }

    /** Flush any throttled usage to persistent storage (call on service stop). */
    fun flush() {
        if (unsavedMs > 0L) {
            memory.addTodayUsageMs(unsavedMs)
            unsavedMs = 0L
        }
    }

    /** Call on each poll from the foreground service. */
    fun tick(): AppUsageState {
        val now = SystemClock.uptimeMillis()
        val monitored = memory.monitoredApps
        val foreground = resolveForegroundPackage()
        val inMonitoredApp = foreground != null && foreground in monitored
        lastMonitoredPkg = if (inMonitoredApp) foreground else null

        if (!inMonitoredApp) {
            // Left all monitored apps — flush, stop the session timer.
            flush()
            sessionContinuousMs = 0L
            lastTickUptime = now
            return buildState(false)
        }

        if (lastTickUptime == 0L) {
            // First tick inside a monitored app — establish the baseline, count from next tick.
            lastTickUptime = now
            return buildState(true)
        }

        val delta = (now - lastTickUptime).coerceIn(0L, MAX_DELTA_MS)
        lastTickUptime = now
        sessionContinuousMs += delta

        // Accrue toward the daily total, flushing to disk in ~5 s batches.
        unsavedMs += delta
        if (unsavedMs >= 5_000L) {
            memory.addTodayUsageMs(unsavedMs)
            unsavedMs = 0L
        }

        return buildState(true)
    }

    private fun buildState(inMonitoredApp: Boolean): AppUsageState {
        val cumulative = memory.getTodayUsageMs() + unsavedMs
        val limitMs = memory.dailyLimitMinutes * 60_000L
        return AppUsageState(
            monitoredForeground = inMonitoredApp,
            cumulativeTodayMs = cumulative,
            limitReached = cumulative >= limitMs,
            sessionContinuousMs = sessionContinuousMs,
            monitoredPkg = if (inMonitoredApp) lastMonitoredPkg else null
        )
    }

    /**
     * Returns the package currently in the foreground, tracked stickily across polls.
     *
     * Instead of re-deriving the foreground app from a short rolling window each call (which
     * loses the app during long, transition-free sessions), we keep [currentForegroundPkg] and
     * mutate it only when a real resume/pause transition tells us to. Each poll scans just the
     * events since the previous poll (plus a small overlap); the first poll scans a wider seed
     * window so an already-open app is detected immediately.
     */
    fun resolveForegroundPackage(): String? {
        val end = System.currentTimeMillis()
        val firstPoll = lastEventQueryEnd == 0L
        val begin = if (firstPoll) end - SEED_QUERY_MS
                    else (lastEventQueryEnd - OVERLAP_MS).coerceAtMost(end)
        lastEventQueryEnd = end

        val events = usageStatsManager.queryEvents(begin, end)
        val event = UsageEvents.Event()
        // Replay transitions in chronological order; the last one wins. Note MOVE_TO_FOREGROUND
        // and ACTIVITY_RESUMED are the same constant (1), as are MOVE_TO_BACKGROUND / PAUSED (2).
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            when (event.eventType) {
                UsageEvents.Event.MOVE_TO_FOREGROUND ->
                    currentForegroundPkg = event.packageName
                UsageEvents.Event.MOVE_TO_BACKGROUND ->
                    if (event.packageName == currentForegroundPkg) currentForegroundPkg = null
            }
        }

        // Seed fallback: if the very first scan saw no transition at all, the foreground app was
        // opened before our window began. Fall back to the most-recently-used app so we aren't
        // blind until the next app switch; later transitions then keep it accurate.
        if (firstPoll && currentForegroundPkg == null) {
            currentForegroundPkg = usageStatsManager
                .queryUsageStats(UsageStatsManager.INTERVAL_BEST, end - SEED_QUERY_MS, end)
                ?.maxByOrNull { it.lastTimeUsed }
                ?.packageName
        }
        return currentForegroundPkg
    }
}

data class AppUsageState(
    /** True if any monitored app is currently in the foreground. */
    val monitoredForeground: Boolean,
    /** Combined foreground time across all monitored apps today (ms). */
    val cumulativeTodayMs: Long,
    /** True once today's combined usage has reached the daily limit. */
    val limitReached: Boolean,
    /** How long a monitored app has been continuously foreground this session (ms). */
    val sessionContinuousMs: Long,
    /** The monitored package currently in front (null when not in a monitored app). */
    val monitoredPkg: String? = null
)
