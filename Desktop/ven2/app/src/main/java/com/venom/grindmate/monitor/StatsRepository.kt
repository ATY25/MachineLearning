package com.venom.grindmate.monitor

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import com.venom.grindmate.memory.LockInMemory
import java.util.Calendar

/**
 * Read-only stats derived from the OS — the un-gameable ground truth. Combines:
 *  - per-app foreground minutes from Android [UsageStatsManager] (cannot be faked with a slider),
 *  - the rolling best-day record + streak data persisted in [LockInMemory],
 * into per-app breakdowns for the graph and a compact summary string KRIX can speak.
 *
 * Everything here is a pure read; nothing is mutated. Safe to call from the UI thread for the
 * small "today" queries (they scan a single day), but the prompt summary is cheap too.
 */
class StatsRepository(
    private val context: Context,
    private val memory: LockInMemory
) {

    private val usm: UsageStatsManager =
        context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    private val pm: PackageManager = context.packageManager

    /** A single app's usage for display. */
    data class AppUsage(val pkg: String, val label: String, val minutes: Int)

    private fun startOfToday(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** Human label for a package (falls back to the raw package name if uninstalled). */
    fun labelFor(pkg: String): String = try {
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        pkg.substringAfterLast('.')
    }

    /**
     * Per-monitored-app foreground minutes since local midnight, sorted high→low. Apps with no
     * usage today are included with 0 so the graph shows the full monitored set. Returns an empty
     * list if Usage Access isn't granted (query throws/returns empty).
     */
    fun perAppMinutesToday(): List<AppUsage> {
        val monitored = memory.monitoredApps
        if (monitored.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val agg = try {
            usm.queryAndAggregateUsageStats(startOfToday(), now)
        } catch (_: Exception) {
            emptyMap()
        }
        return monitored.map { pkg ->
            val ms = agg[pkg]?.totalTimeInForeground ?: 0L
            AppUsage(pkg, labelFor(pkg), (ms / 60_000L).toInt())
        }.sortedByDescending { it.minutes }
    }

    /**
     * Most-used apps across the WHOLE phone today (not just monitored ones), high→low. Excludes
     * KRIX itself and anything under ~1 minute. Empty if Usage Access isn't granted.
     */
    fun topAppsOverall(maxApps: Int = 6): List<AppUsage> {
        val now = System.currentTimeMillis()
        val agg = try {
            usm.queryAndAggregateUsageStats(startOfToday(), now)
        } catch (_: Exception) {
            emptyMap()
        }
        return agg.values
            .filter {
                it.packageName != context.packageName && it.totalTimeInForeground >= 60_000L
            }
            .sortedByDescending { it.totalTimeInForeground }
            .take(maxApps)
            .map { AppUsage(it.packageName, labelFor(it.packageName), (it.totalTimeInForeground / 60_000L).toInt()) }
    }

    /**
     * Total foreground app time per hour of the day so far (index 0 = 12am … 23 = 11pm), in
     * minutes — the "when are you on your phone" pattern. Reconstructed from foreground/background
     * usage events and split across hour boundaries. Empty (all-zero) if Usage Access is missing.
     */
    fun hourlyUsageMinutesToday(): IntArray {
        val out = IntArray(24)
        val dayStart = startOfToday()
        val now = System.currentTimeMillis()
        val msPerHour = LongArray(24)
        val events = try { usm.queryEvents(dayStart, now) } catch (_: Exception) { return out }

        fun addInterval(startMs: Long, endMs: Long) {
            var s = startMs.coerceAtLeast(dayStart)
            if (endMs <= s) return
            while (s < endMs) {
                val hour = (((s - dayStart) / 3_600_000L).toInt()).coerceIn(0, 23)
                val nextBoundary = dayStart + (hour + 1) * 3_600_000L
                val segEnd = minOf(endMs, nextBoundary)
                msPerHour[hour] += (segEnd - s)
                s = segEnd
            }
        }

        val e = UsageEvents.Event()
        var fgActive = false
        var fgStart = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            when (e.eventType) {
                UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                    if (fgActive) addInterval(fgStart, e.timeStamp) // close the previous app first
                    fgActive = true
                    fgStart = e.timeStamp
                }
                UsageEvents.Event.MOVE_TO_BACKGROUND -> {
                    if (fgActive) { addInterval(fgStart, e.timeStamp); fgActive = false }
                }
            }
        }
        if (fgActive) addInterval(fgStart, now) // an app still in front right now
        for (h in 0..23) out[h] = (msPerHour[h] / 60_000L).toInt()
        return out
    }

    /**
     * A compact, prompt-ready stats block so KRIX can reference real numbers. Kept to a few short
     * lines to avoid bloating the system prompt / token cost. Empty string when there's nothing
     * worth saying yet.
     */
    fun promptSummary(): String {
        val lines = mutableListOf<String>()

        val today = memory.todayStat()
        val perApp = perAppMinutesToday().filter { it.minutes > 0 }
        val breakdown = if (perApp.isNotEmpty())
            " (" + perApp.take(3).joinToString(", ") { "${it.label} ${it.minutes}m" } + ")"
        else ""
        lines.add("Today: ${today.usedMin}m of ${today.limitMin}m on monitored apps$breakdown.")

        memory.bestDay()?.let { best ->
            val isToday = best.date == java.time.LocalDate.now()
            if (isToday) {
                lines.add("Today is currently their best day on record — keep it there.")
            } else {
                lines.add("Best day on record: ${best.usedMin}m.")
                memory.gapToBestDay()?.let { gap ->
                    lines.add(
                        if (gap <= 0) "They are ${-gap}m UNDER their record so far — on track to beat it."
                        else "They are ${gap}m OVER their record so far today."
                    )
                }
            }
        }

        val streak = memory.currentStreak()
        if (streak > 0) lines.add("Current under-limit streak: $streak day(s).")

        val usedExt = memory.extensionsUsedToday()
        if (usedExt > 0) lines.add("Extensions used today: $usedExt.")

        return if (lines.isEmpty()) "" else "USAGE STATS (real, from the device):\n" + lines.joinToString("\n")
    }
}
