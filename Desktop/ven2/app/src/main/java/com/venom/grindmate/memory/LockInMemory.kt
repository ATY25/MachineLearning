package com.venom.grindmate.memory

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class LockInReminder(
    val id: String,
    val task: String,
    val triggerTimeMs: Long
)

/** Common words ignored when comparing facts for similarity. */
private val STOP_WORDS = setOf(
    "the", "and", "for", "that", "this", "with", "they", "their", "them",
    "user", "has", "have", "had", "his", "her", "its", "was", "were", "are",
    "about", "from", "into", "very", "really", "just", "also", "but", "not"
)

/**
 * Single source of truth for everything LockIn remembers:
 *  - User profile (name, goal, current task)
 *  - Persistent facts learned from conversation (timestamped, deduplicated, capped at 30)
 *  - Timed reminders (stored until fired, then deleted)
 */
class LockInMemory(context: Context) {

    // Encrypted-at-rest store (profile PII, learned facts, reminders). Falls back to the
    // legacy plaintext store automatically if the device keystore is unavailable, and migrates
    // any pre-existing plaintext data on first use — see SecurePrefs.
    private val prefs = SecurePrefs.memoryPrefs(context)

    // Kept so reminder writes can arm/cancel their AlarmManager alarms (ReminderScheduler).
    private val appContext = context.applicationContext

    // ── User profile ──────────────────────────────────────────────────────────

    var userName: String
        get() = prefs.getString("profile_name", "") ?: ""
        set(v) = prefs.edit().putString("profile_name", v).apply()

    var userGender: String
        get() = prefs.getString("profile_gender", "") ?: ""
        set(v) = prefs.edit().putString("profile_gender", v).apply()

    var userAge: String
        get() = prefs.getString("profile_age", "") ?: ""
        set(v) = prefs.edit().putString("profile_age", v).apply()

    var userOccupation: String
        get() = prefs.getString("profile_occupation", "") ?: ""
        set(v) = prefs.edit().putString("profile_occupation", v).apply()

    var userGoal: String
        get() = prefs.getString("profile_goal", "") ?: ""
        set(v) = prefs.edit().putString("profile_goal", v).apply()

    var userCurrentTask: String
        get() = prefs.getString("profile_task", "") ?: ""
        set(v) = prefs.edit().putString("profile_task", v).apply()

    var userSleepHours: String
        get() = prefs.getString("profile_sleep", "") ?: ""
        set(v) = prefs.edit().putString("profile_sleep", v).apply()

    var userStruggle: String
        get() = prefs.getString("profile_struggle", "") ?: ""
        set(v) = prefs.edit().putString("profile_struggle", v).apply()

    var userMotivationStyle: String
        get() = prefs.getString("profile_motivation_style", "") ?: ""
        set(v) = prefs.edit().putString("profile_motivation_style", v).apply()

    fun hasProfile(): Boolean = userName.isNotBlank() || userGoal.isNotBlank()

    /** Whether the first-run guided tutorial has been shown/completed. */
    var tutorialCompleted: Boolean
        get() = prefs.getBoolean("tutorial_completed", false)
        set(v) = prefs.edit().putBoolean("tutorial_completed", v).apply()

    // ── Monitoring settings ─────────────────────────────────────────────────────
    //
    // Which apps are watched, the shared DAILY time budget across all of them, and how
    // long after re-opening a watched app (once the budget is spent) KRIX waits before
    // appearing. These drive AppUsageMonitor + GrindForegroundService.

    /**
     * Package names of apps to monitor on one shared counter. Defaults to Instagram only
     * when the user has never configured a selection (preserves original behaviour).
     * An explicitly-saved empty set means "monitor nothing".
     */
    var monitoredApps: Set<String>
        get() = prefs.getStringSet("monitored_apps", null) ?: setOf("com.instagram.android")
        // Copy into a new set — SharedPreferences must not be handed a mutable set it keeps a
        // reference to (documented footgun: later mutations corrupt the stored value).
        set(v) = prefs.edit().putStringSet("monitored_apps", HashSet(v)).apply()

    /** Combined daily time budget (minutes) across all monitored apps. */
    var dailyLimitMinutes: Int
        get() = prefs.getInt("daily_limit_minutes", 30)
        set(v) = prefs.edit().putInt("daily_limit_minutes", v.coerceAtLeast(1)).apply()

    /** Seconds a monitored app must stay open (after the limit is spent) before KRIX fires. */
    var reopenGraceSeconds: Int
        get() = prefs.getInt("reopen_grace_seconds", 10)
        set(v) = prefs.edit().putInt("reopen_grace_seconds", v.coerceAtLeast(0)).apply()

    /**
     * When true, KRIX does NOT auto-intervene on monitored apps for the rest of today (the user
     * tapped "Ignore limits for today"). Stored as a day key so it resets automatically at
     * midnight. NOTE: this only suppresses the limit-triggered pop-up — an on-demand summon from
     * the home-screen widget's Talk button still works.
     */
    var ignoreLimitsToday: Boolean
        get() = (prefs.getString("ignore_limits_day", "") ?: "") == todayKey()
        set(v) = prefs.edit().putString("ignore_limits_day", if (v) todayKey() else "").apply()

    // ── Intervention-flow settings (breathe lock + extensions) ───────────────────
    // All user-toggleable. Defaults match the agreed design doc.

    /** Whether the 5-second breathe pause is shown before the Close/Extend choice. */
    var breathePauseEnabled: Boolean
        get() = prefs.getBoolean("breathe_enabled", true)
        set(v) = prefs.edit().putBoolean("breathe_enabled", v).apply()

    /** Length of the forced breathe pause, in seconds (clamped 3..10). */
    var breatheDurationSeconds: Int
        get() = prefs.getInt("breathe_seconds", 5)
        set(v) = prefs.edit().putInt("breathe_seconds", v.coerceIn(3, 10)).apply()

    /** Whether the user can ask KRIX for a temporary extension instead of closing. */
    var extensionsEnabled: Boolean
        get() = prefs.getBoolean("ext_enabled", true)
        set(v) = prefs.edit().putBoolean("ext_enabled", v).apply()

    // NOTE: the old extension knobs (base minutes / diminishing / max per day) were retired in
    // favor of a fixed ladder: 15 minutes for the first extension of the day, 10 minutes for
    // every one after, no daily cap. See nextExtensionMinutes(). Their prefs keys are simply
    // no longer read.

    /** Re-trigger strictness when the user closed but stayed on the app: "gentle"/"normal"/"strict". */
    var retriggerStyle: String
        get() = prefs.getString("retrigger_style", "normal") ?: "normal"
        set(v) = prefs.edit().putString("retrigger_style", v).apply()

    /** Whether KRIX rotates its lines/animations on repeat triggers (anti-nag variety). */
    var rotateReactions: Boolean
        get() = prefs.getBoolean("rotate_reactions", true)
        set(v) = prefs.edit().putBoolean("rotate_reactions", v).apply()

    /** Whether KRIX's eyes follow the user's finger during the overlay/grace. */
    var eyeFollowEnabled: Boolean
        get() = prefs.getBoolean("eye_follow", true)
        set(v) = prefs.edit().putBoolean("eye_follow", v).apply()

    // ── Extension / temporary-grace state (resets at local midnight) ─────────────

    private var extensionDayKey: String
        get() = prefs.getString("ext_day_key", "") ?: ""
        set(v) = prefs.edit().putString("ext_day_key", v).apply()

    private var extensionCountRaw: Int
        get() = prefs.getInt("ext_count", 0)
        set(v) = prefs.edit().putInt("ext_count", v).apply()

    /** Epoch-ms until which a granted extension suppresses interventions (0 = none active). */
    var tempGraceUntilMs: Long
        get() = prefs.getLong("temp_grace_until", 0L)
        set(v) = prefs.edit().putLong("temp_grace_until", v).apply()

    /** Number of extensions used today, resetting the counter first if the day rolled over. */
    fun extensionsUsedToday(): Int {
        val today = todayKey()
        if (extensionDayKey != today) {
            extensionDayKey = today
            extensionCountRaw = 0
            tempGraceUntilMs = 0L
        }
        return extensionCountRaw
    }

    /**
     * How many extensions remain available today. The ladder is fixed with no daily cap, so
     * this only gates on the enable switch. Symbolic "many": never show this number to the user.
     */
    fun extensionsRemainingToday(): Int = if (!extensionsEnabled) 0 else 99

    /**
     * The length (minutes) the NEXT extension grants. Fixed ladder, not user-configurable:
     * the FIRST extension of the day is a generous 15 minutes, every one after that is 10.
     */
    fun nextExtensionMinutes(): Int = if (extensionsUsedToday() == 0) 15 else 10

    /**
     * Grants a temporary extension if any remain. Sets [tempGraceUntilMs], increments the daily
     * counter, and returns the minutes granted — or 0 if none are available (disabled/exhausted).
     */
    fun grantExtension(): Int {
        if (extensionsRemainingToday() <= 0) return 0
        val minutes = nextExtensionMinutes()
        extensionCountRaw = extensionsUsedToday() + 1
        tempGraceUntilMs = System.currentTimeMillis() + minutes * 60_000L
        return minutes
    }

    /** True while a granted extension is still protecting the user from intervention. */
    fun isInTempGrace(): Boolean = System.currentTimeMillis() < tempGraceUntilMs

    // ── Daily usage accounting (persisted so it survives service restart / reboot) ──
    //
    // cumulativeUsageMsRaw is the running total of foreground time across all monitored
    // apps for usageDayKey. It rolls over to 0 when the local calendar day changes.

    private var usageDayKey: String
        get() = prefs.getString("usage_day_key", "") ?: ""
        set(v) = prefs.edit().putString("usage_day_key", v).apply()

    private var cumulativeUsageMsRaw: Long
        get() = prefs.getLong("usage_cumulative_ms", 0L)
        set(v) = prefs.edit().putLong("usage_cumulative_ms", v).apply()

    /** Today's local-calendar key, e.g. "2026-06-15". */
    private fun todayKey(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date())

    /** Returns today's cumulative monitored-app usage in ms, resetting first if the day rolled over. */
    fun getTodayUsageMs(): Long {
        val today = todayKey()
        if (usageDayKey != today) {
            // Archive the day that just ended (for streaks/stats) BEFORE resetting the counter.
            // A blank key means there is no prior day to record (first ever run).
            val prevKey = usageDayKey
            if (prevKey.isNotBlank()) {
                archiveDay(prevKey, cumulativeUsageMsRaw, dailyLimitMinutes)
            }
            usageDayKey = today
            cumulativeUsageMsRaw = 0L
        }
        return cumulativeUsageMsRaw
    }

    /** Adds [deltaMs] to today's usage (handling rollover) and returns the new total. */
    fun addTodayUsageMs(deltaMs: Long): Long {
        val current = getTodayUsageMs()
        val updated = current + deltaMs.coerceAtLeast(0L)
        cumulativeUsageMsRaw = updated
        return updated
    }

    /** True once today's combined usage has reached the daily limit. */
    fun isDailyLimitReached(): Boolean =
        getTodayUsageMs() >= dailyLimitMinutes * 60_000L

    /** Manually reset today's counter (e.g. for testing or a reset button). */
    fun resetTodayUsage() {
        usageDayKey = todayKey()
        cumulativeUsageMsRaw = 0L
    }

    // ── Daily history (streaks & stats) ─────────────────────────────────────────
    //
    // A rolling log of completed days: {date "yyyy-MM-dd", usedMin, limitMin}. Written once
    // per day at midnight rollover (see getTodayUsageMs → archiveDay), capped at the last
    // HISTORY_DAYS days. A day counts as a "win" when usedMin <= limitMin.

    data class DayStat(val date: java.time.LocalDate, val usedMin: Int, val limitMin: Int) {
        val underLimit: Boolean get() = usedMin <= limitMin
    }

    /** Appends (or replaces) a day's record in the history log, oldest entries evicted. */
    private fun archiveDay(dayKey: String, usedMs: Long, limitMin: Int) {
        val usedMin = (usedMs / 60_000L).toInt()
        val arr = try { JSONArray(prefs.getString("usage_history", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
        // Drop any existing entry for this date, then append the fresh one.
        val kept = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("date") != dayKey) kept.put(o)
        }
        kept.put(JSONObject().apply {
            put("date", dayKey)
            put("usedMin", usedMin)
            put("limitMin", limitMin)
        })
        // Cap to the most recent HISTORY_DAYS by dropping from the front (oldest appended first).
        while (kept.length() > HISTORY_DAYS) kept.remove(0)
        prefs.edit().putString("usage_history", kept.toString()).apply()
    }

    /** Completed-day history, parsed and sorted oldest→newest. Excludes today (still in progress). */
    fun getUsageHistory(): List<DayStat> {
        val raw = prefs.getString("usage_history", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val date = try { java.time.LocalDate.parse(o.optString("date")) } catch (_: Exception) { null }
                    ?: return@mapNotNull null
                DayStat(date, o.optInt("usedMin", 0), o.optInt("limitMin", dailyLimitMinutes))
            }.sortedBy { it.date }
        } catch (_: Exception) { emptyList() }
    }

    /** Today's live stat (in-progress), built from the running counter + current limit. */
    fun todayStat(): DayStat {
        val usedMin = (getTodayUsageMs() / 60_000L).toInt()
        return DayStat(java.time.LocalDate.now(), usedMin, dailyLimitMinutes)
    }

    /**
     * Current streak of consecutive days under the limit, counting back from today. Today is
     * included while it's still under the limit (a motivating "on track" count); a missing day
     * or an over-limit day breaks the streak.
     */
    fun currentStreak(): Int {
        val byDate = getUsageHistory().associateBy { it.date }
        var streak = 0
        var day = java.time.LocalDate.now()
        // Today first (live).
        if (todayStat().underLimit) { streak++; day = day.minusDays(1) } else return 0
        while (true) {
            val s = byDate[day] ?: break
            if (s.underLimit) { streak++; day = day.minusDays(1) } else break
        }
        return streak
    }

    /** Longest run of consecutive under-limit days across all history (including today). */
    fun bestStreak(): Int {
        val days = (getUsageHistory() + todayStat()).distinctBy { it.date }.sortedBy { it.date }
        var best = 0
        var run = 0
        var prev: java.time.LocalDate? = null
        for (d in days) {
            run = if (d.underLimit) {
                if (prev != null && prev.plusDays(1) == d.date) run + 1 else 1
            } else 0
            if (run > best) best = run
            prev = d.date
        }
        return best
    }

    /** Total number of completed days that came in under the limit. */
    fun focusWins(): Int = getUsageHistory().count { it.underLimit }

    /** Combined monitored-app minutes over the last 7 days (completed days + today). */
    fun weekUsageMinutes(): Int {
        val cutoff = java.time.LocalDate.now().minusDays(6)
        val past = getUsageHistory().filter { !it.date.isBefore(cutoff) }.sumOf { it.usedMin }
        return past + todayStat().usedMin
    }

    /** Number of completed days recorded in history (today excluded — it's still in progress). */
    fun daysTracked(): Int = getUsageHistory().size

    /** Percentage of completed days that came in under the limit (0 when nothing tracked yet). */
    fun winRate(): Int {
        val days = getUsageHistory()
        return if (days.isEmpty()) 0 else (days.count { it.underLimit } * 100) / days.size
    }

    /** Average daily monitored-app minutes over the last 7 days (completed days + today). */
    fun avgDailyMinutesWeek(): Int {
        val cutoff = java.time.LocalDate.now().minusDays(6)
        val days = (getUsageHistory().filter { !it.date.isBefore(cutoff) } + todayStat())
            .distinctBy { it.date }
        return if (days.isEmpty()) 0 else days.sumOf { it.usedMin } / days.size
    }

    /**
     * Total minutes "reclaimed" — the sum of unused budget on days you stayed under the limit
     * (limit − used). A motivating tally of time you protected instead of losing to the feed.
     */
    fun minutesReclaimed(): Int =
        getUsageHistory().filter { it.underLimit }.sumOf { (it.limitMin - it.usedMin).coerceAtLeast(0) }

    /**
     * The user's BEST day in the rolling window — the day with the FEWEST monitored-app minutes
     * (least distraction = best). Includes today's live stat. Considers only days the app was
     * actually tracked with some usage, so a trivial untouched day doesn't set an unbeatable 0.
     * Returns null until there's at least one qualifying day.
     */
    fun bestDay(withinDays: Int = 30): DayStat? {
        val cutoff = java.time.LocalDate.now().minusDays((withinDays - 1).toLong())
        val days = (getUsageHistory().filter { !it.date.isBefore(cutoff) } + todayStat())
            .distinctBy { it.date }
            .filter { it.usedMin > 0 }
        return days.minByOrNull { it.usedMin }
    }

    /**
     * Minutes by which today is currently beating (negative) or trailing (positive) the record.
     * null when there's no record yet, or when today IS the record day.
     */
    fun gapToBestDay(withinDays: Int = 30): Int? {
        val best = bestDay(withinDays) ?: return null
        if (best.date == java.time.LocalDate.now()) return null
        return todayStat().usedMin - best.usedMin
    }

    /** Returns a rich context string summarising the profile, ready to embed in a prompt. */
    fun profileSummary(): String {
        val lines = mutableListOf<String>()
        if (userName.isNotBlank()) lines.add("The user's name is $userName.")
        if (userGender.isNotBlank()) lines.add("Their gender is $userGender.")
        if (userAge.isNotBlank()) lines.add("They are $userAge years old.")
        if (userOccupation.isNotBlank()) lines.add("They are a $userOccupation.")
        if (userGoal.isNotBlank()) lines.add("Their main goal is: $userGoal.")
        if (userCurrentTask.isNotBlank()) lines.add("Right now they are working on: $userCurrentTask.")
        if (userSleepHours.isNotBlank()) lines.add("They typically sleep $userSleepHours hours a night.")
        if (userStruggle.isNotBlank()) lines.add("Their biggest struggle is: $userStruggle.")
        if (userMotivationStyle.isNotBlank()) lines.add("They respond best to: $userMotivationStyle motivation.")
        return lines.joinToString(" ")
    }

    // ── Persistent memory facts ───────────────────────────────────────────────
    //
    // Facts are stored as JSON objects {text, ts}. Previously they were bare strings with
    // exact-match dedup only, so "user is learning Python" and "He is learning python."
    // accumulated as separate entries and silently pushed older facts out of the 15-slot cap.
    // Now: token-overlap dedup (newer wording replaces the old entry), timestamps for
    // oldest-first eviction, fuzzy removal for the [FORGET|...] tag, and a cap of 30.

    companion object {
        private const val MAX_FACTS = 30
        /** How many days of usage history to retain for streaks/stats. */
        private const val HISTORY_DAYS = 90
        /** Jaccard similarity at/above which two facts are considered the same. */
        private const val DUP_SIMILARITY = 0.6
        /** Fraction of query tokens that must appear in a fact for [FORGET] to match it. */
        private const val FORGET_MATCH = 0.6
    }

    data class LockInFact(val text: String, val createdAtMs: Long)

    /**
     * Adds a fact. If a stored fact is a near-duplicate, it is REPLACED by the new wording
     * (keeping the newer phrasing and refreshing its timestamp) instead of being duplicated.
     */
    fun addFact(fact: String) {
        val cleaned = fact.trim()
        if (cleaned.isBlank()) return
        val facts = getFactEntries().toMutableList()
        facts.removeAll { isSimilar(it.text, cleaned) }
        facts.add(LockInFact(cleaned, System.currentTimeMillis()))
        if (facts.size > MAX_FACTS) {
            facts.sortBy { it.createdAtMs }
            while (facts.size > MAX_FACTS) facts.removeAt(0) // evict oldest
        }
        saveFacts(facts)
    }

    /**
     * Removes facts matching [query] (from a [FORGET|...] tag). Matching is fuzzy:
     * a fact is removed when most of the query's meaningful tokens appear in it.
     * @return number of facts removed.
     */
    fun removeFactsMatching(query: String): Int {
        val queryTokens = tokens(query)
        if (queryTokens.isEmpty()) return 0
        val facts = getFactEntries()
        val keep = facts.filter { f ->
            val overlap = tokens(f.text).intersect(queryTokens).size.toDouble()
            overlap / queryTokens.size < FORGET_MATCH
        }
        if (keep.size != facts.size) saveFacts(keep)
        return facts.size - keep.size
    }

    fun getFacts(): List<String> = getFactEntries().map { it.text }

    fun getFactEntries(): List<LockInFact> {
        val raw = prefs.getString("memory_facts", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                when (val item = arr.get(i)) {
                    is JSONObject -> LockInFact(
                        item.optString("text", ""),
                        item.optLong("ts", 0L)
                    )
                    is String -> LockInFact(item, 0L) // legacy bare-string entry
                    else -> null
                }
            }.filter { it.text.isNotBlank() }
        } catch (_: Exception) { emptyList() }
    }

    fun factsSummary(): String {
        val facts = getFactEntries().sortedBy { it.createdAtMs }.map { it.text }
        return if (facts.isEmpty()) ""
        else "Things you remember about this user (oldest first): ${facts.joinToString("; ")}."
    }

    fun clearFacts() = prefs.edit().remove("memory_facts").apply()

    private fun saveFacts(facts: List<LockInFact>) {
        val arr = JSONArray().also { a ->
            facts.forEach {
                a.put(JSONObject().apply {
                    put("text", it.text)
                    put("ts", it.createdAtMs)
                })
            }
        }
        prefs.edit().putString("memory_facts", arr.toString()).apply()
    }

    private fun tokens(s: String): Set<String> =
        s.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length > 2 && it !in STOP_WORDS }
            .toSet()

    private fun isSimilar(a: String, b: String): Boolean {
        if (a.equals(b, ignoreCase = true)) return true
        val ta = tokens(a)
        val tb = tokens(b)
        if (ta.isEmpty() || tb.isEmpty()) return false
        val intersection = ta.intersect(tb).size.toDouble()
        val union = (ta + tb).size.toDouble()
        return intersection / union >= DUP_SIMILARITY
    }

    // ── Reminders ─────────────────────────────────────────────────────────────

    fun addReminder(task: String, triggerTimeMs: Long): String {
        val list = getAllReminders().toMutableList()
        // Dedupe: the model occasionally emits the same [REMIND] tag twice in one reply (or
        // re-emits one mimicked from history). Same task due within a minute of an existing
        // reminder = duplicate — return the existing one instead of stacking announcements.
        list.firstOrNull {
            it.task.equals(task, ignoreCase = true) &&
                kotlin.math.abs(it.triggerTimeMs - triggerTimeMs) < 60_000L
        }?.let { return it.id }

        val id = UUID.randomUUID().toString()
        val reminder = LockInReminder(id, task, triggerTimeMs)
        list.add(reminder)
        saveReminders(list)
        // Exact alarm = fires on time even if the service poll is dead or the app is idle.
        ReminderScheduler.schedule(appContext, reminder)
        return id
    }

    /** Returns reminders whose trigger time has passed. */
    fun getDueReminders(): List<LockInReminder> {
        val now = System.currentTimeMillis()
        return getAllReminders().filter { it.triggerTimeMs <= now }
    }

    fun getPendingReminders(): List<LockInReminder> = getAllReminders()

    fun deleteReminder(id: String) {
        saveReminders(getAllReminders().filter { it.id != id })
        ReminderScheduler.cancel(appContext, id)  // harmless if the alarm already fired
    }

    /**
     * Removes reminders that became due more than [maxAgeMs] ago.
     * Catches reminders wrongly created by the AI (e.g. [REMIND] instead of [FACT])
     * that accumulated before the system-prompt fix was deployed.
     */
    fun clearStaleReminders(maxAgeMs: Long = 24 * 60 * 60_000L) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        val (keep, drop) = getAllReminders().partition { it.triggerTimeMs > cutoff }
        if (drop.isEmpty()) return
        drop.forEach { ReminderScheduler.cancel(appContext, it.id) }
        saveReminders(keep)
    }

    private fun getAllReminders(): List<LockInReminder> {
        val raw = prefs.getString("reminders", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                LockInReminder(o.getString("id"), o.getString("task"), o.getLong("triggerTimeMs"))
            }
        } catch (_: Exception) { emptyList() }
    }

    private fun saveReminders(list: List<LockInReminder>) {
        val arr = JSONArray().also { a ->
            list.forEach { r ->
                a.put(JSONObject().apply {
                    put("id", r.id)
                    put("task", r.task)
                    put("triggerTimeMs", r.triggerTimeMs)
                })
            }
        }
        prefs.edit().putString("reminders", arr.toString()).apply()
    }
}
