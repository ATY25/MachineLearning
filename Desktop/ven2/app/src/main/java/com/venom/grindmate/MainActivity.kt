package com.venom.grindmate

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.addTextChangedListener
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import com.google.android.material.button.MaterialButton
import com.venom.grindmate.databinding.ActivityMainBinding
import com.venom.grindmate.memory.LockInMemory
import com.venom.grindmate.onboarding.OnboardingTour
import com.venom.grindmate.service.GrindForegroundService
import com.venom.grindmate.util.PermissionUtils

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var memory: LockInMemory

    private var rewardedAd: RewardedAd? = null
    private var adRetryCount = 0
    private var adRetryRunnable: Runnable? = null
    private var heroPulse: android.animation.ObjectAnimator? = null
    private var currentSection = R.id.nav_home
    private var tour: OnboardingTour? = null

    companion object {
        private const val TAG = "GrindAds"
        // Real ad unit — swap for Google's test ID during development so ads actually fill:
        // "ca-app-pub-3940256099942544/5224354917"
        // TODO: revert to real unit before publishing to Play Store
        private const val AD_UNIT_ID = "ca-app-pub-3940256099942544/5224354917" // Google test ID
        private const val AD_MAX_RETRIES = 3
        private const val AD_RETRY_DELAY_MS = 5_000L
    }

    private val serviceStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == GrindForegroundService.ACTION_SERVICE_STATE_CHANGED) {
                refreshActivateButton()
                refreshStatus() // keep the setup banner + Activate gating in sync with on/off
            }
        }
    }

    private val requestMic = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> refreshStatus() }

    private val requestNotif = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> refreshStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        memory = LockInMemory(applicationContext)

        // ── Toolbar + bottom navigation ──────────────────────────────────────
        // The hamburger drawer was replaced by a persistent bottom navigation bar so the five
        // primary destinations are always one tap away (clearer, more discoverable navigation).
        setSupportActionBar(binding.toolbar)
        binding.bottomNav.setOnItemSelectedListener { item ->
            showSection(item.itemId)
            true
        }

        // targetSdk 35 draws edge-to-edge, so pad the toolbar down by the status-bar
        // height (otherwise the title + menu icon sit under the clock/battery icons) and pad
        // the content up off the gesture/navigation bar.
        ViewCompat.setOnApplyWindowInsetsListener(binding.toolbar) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNav) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(bottom = bars.bottom)
            insets
        }
        showSection(R.id.nav_home)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    tour != null -> {
                        tour?.dismiss()
                        tour = null
                        memory.tutorialCompleted = true
                        showSection(R.id.nav_home)
                    }
                    currentSection != R.id.nav_home -> showSection(R.id.nav_home)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        // ── AdMob ──────────────────────────────────────────────────────────
        // Using Google's test ad unit ID — fills on any device without registering device IDs.
        // Swap AD_UNIT_ID for your real AdMob unit before publishing to Play Store.
        // Defer AdMob init until after the first frame — initializing it inline on the main
        // thread during onCreate noticeably janked app startup.
        binding.root.postDelayed({
            if (isDestroyed) return@postDelayed
            MobileAds.initialize(this) { initStatus ->
                val statuses = initStatus.adapterStatusMap.entries.joinToString { "${it.key}: ${it.value.initializationState}" }
                Log.d(TAG, "MobileAds init done — $statuses")
                loadRewardedAd()
            }
        }, 800)

        binding.btnWatchAd.setOnClickListener { showRewardedAd() }

        // ── Permissions ────────────────────────────────────────────────────
        binding.btnUsageSettings.setOnClickListener { PermissionUtils.openUsageAccessSettings(this) }
        binding.btnOverlaySettings.setOnClickListener { PermissionUtils.openOverlaySettings(this) }
        binding.btnRequestMic.setOnClickListener { requestMic.launch(Manifest.permission.RECORD_AUDIO) }

        // ── Activate / Deactivate ──────────────────────────────────────────
        binding.btnStartService.setOnClickListener {
            val wasRunning = GrindForegroundService.isRunning
            if (wasRunning) {
                stopService(GrindForegroundService.buildStartIntent(this))
            } else {
                ContextCompat.startForegroundService(this, GrindForegroundService.buildStartIntent(this))
            }
            // Optimistically render the intended state right away. A single delayed check used
            // to race against service startup (AdMob init + TTS setup hog the main thread on
            // first launch), leaving the button stuck on "Activate" until a second click.
            renderActivateButton(!wasRunning)
            // Verify against the real state — the service also broadcasts state changes.
            binding.btnStartService.postDelayed({ refreshActivateButton() }, 800)
            binding.btnStartService.postDelayed({ refreshActivateButton() }, 2500)
        }

        // ── Talk to KRIX now (in-app summon) ────────────────────────────────
        binding.btnTryKrix.setOnClickListener { summonKrix() }

        // ── Add the home-screen widget ──────────────────────────────────────
        binding.btnAddWidget.setOnClickListener { promptAddWidget() }

        // ── Ignore limits for today ─────────────────────────────────────────
        // Toggles a same-day suppression flag. While on, KRIX won't auto-pop-up on monitored
        // apps — but a summon from the widget's Talk button still works. Resets at midnight.
        binding.btnStopOverlaySpeech.setOnClickListener {
            val nowIgnoring = !memory.ignoreLimitsToday
            memory.ignoreLimitsToday = nowIgnoring
            if (nowIgnoring) {
                // Also dismiss anything KRIX has on screen right now.
                sendBroadcast(
                    Intent(GrindForegroundService.ACTION_STOP_CONVERSATION).setPackage(packageName)
                )
            }
            renderIgnoreLimitsButton()
            Toast.makeText(
                this,
                getString(if (nowIgnoring) R.string.toast_limits_ignored else R.string.toast_limits_resumed),
                Toast.LENGTH_LONG
            ).show()
        }

        // ── Notifications ──────────────────────────────────────────────────
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            binding.btnRequestNotif.setOnClickListener {
                requestNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            binding.btnRequestNotif.isEnabled = false
            binding.statusNotif.text = getString(R.string.status_not_required)
        }

        // ── Caption + effects toggles ──────────────────────────────────────
        val prefs = getSharedPreferences("venom_prefs", Context.MODE_PRIVATE)
        binding.switchCaptions.isChecked = prefs.getBoolean("caption_enabled", true)
        binding.switchCaptions.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("caption_enabled", checked).apply()
        }
        // Effects default OFF on low-end hardware (they're the biggest lag source there).
        binding.switchEffects.isChecked = prefs.getBoolean(
            "effects_enabled",
            com.venom.grindmate.overlay.LockInEffectsOverlay.defaultEnabled(this)
        )
        binding.switchEffects.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("effects_enabled", checked).apply()
        }

        // Floating bubble toggle: starts/stops the always-on summon bubble. Needs the overlay
        // permission to actually appear — if it's missing we revert the switch and point the
        // user to grant it on Home.
        binding.switchBubble.isChecked = com.venom.grindmate.service.BubbleService.isEnabled(this)
        binding.switchBubble.setOnCheckedChangeListener { btn, checked ->
            if (checked && !PermissionUtils.canDrawOverlays(this)) {
                Toast.makeText(this, getString(R.string.toast_bubble_needs_overlay), Toast.LENGTH_LONG).show()
                btn.isChecked = false
                return@setOnCheckedChangeListener
            }
            com.venom.grindmate.service.BubbleService.setEnabled(this, checked)
            // An always-on bubble needs to survive aggressive battery management, or the OS will
            // kill it (and the bubble vanishes on its own, e.g. when a heavy app launches). Ask for
            // the exemption when the user turns it on.
            if (checked && !PermissionUtils.isIgnoringBatteryOptimizations(this)) {
                PermissionUtils.requestIgnoreBatteryOptimizations(this)
            }
        }

        // ── Intervention behaviour toggles ─────────────────────────────────
        binding.switchBreathe.isChecked = memory.breathePauseEnabled
        binding.switchBreathe.setOnCheckedChangeListener { _, checked -> memory.breathePauseEnabled = checked }
        binding.switchExtensions.isChecked = memory.extensionsEnabled
        binding.switchExtensions.setOnCheckedChangeListener { _, checked -> memory.extensionsEnabled = checked }
        binding.switchEyeFollow.isChecked = memory.eyeFollowEnabled
        binding.switchEyeFollow.setOnCheckedChangeListener { _, checked -> memory.eyeFollowEnabled = checked }
        binding.switchRotate.isChecked = memory.rotateReactions
        binding.switchRotate.setOnCheckedChangeListener { _, checked -> memory.rotateReactions = checked }

        // ── Profile ────────────────────────────────────────────────────────
        binding.btnSaveProfile.setOnClickListener {
            memory.userName = binding.editProfileName.text.toString().trim()
            memory.userGender = when (binding.rgGender.checkedRadioButtonId) {
                R.id.rb_gender_male   -> "Male"
                R.id.rb_gender_female -> "Female"
                R.id.rb_gender_other  -> "Other"
                else -> ""
            }
            memory.userAge = binding.editProfileAge.text.toString().trim()
            memory.userOccupation = binding.editProfileOccupation.text.toString().trim()
            memory.userGoal = binding.editProfileGoal.text.toString().trim()
            memory.userCurrentTask = binding.editProfileTask.text.toString().trim()
            memory.userSleepHours = binding.editProfileSleep.text.toString().trim()
            memory.userStruggle = binding.editProfileStruggle.text.toString().trim()
            memory.userMotivationStyle = when (binding.rgMotivationStyle.checkedRadioButtonId) {
                R.id.rb_style_tough    -> "Tough love, no excuses, just results"
                R.id.rb_style_hype     -> "Hype mode, keep energy high"
                R.id.rb_style_gentle   -> "Gentle nudges, supportive and calm"
                R.id.rb_style_balanced -> "Balanced, read the situation"
                R.id.rb_style_bully    -> "Bully mode, roast me, no mercy"
                else -> ""
            }
            hideKeyboard()
            Toast.makeText(this, "Profile saved.", Toast.LENGTH_SHORT).show()
        }

        // ── Monitoring ─────────────────────────────────────────────────────
        binding.btnSelectApps.setOnClickListener { showAppPickerDialog() }
        binding.btnSaveMonitoring.setOnClickListener { saveMonitoringSettings() }

        // ── Tutorial ───────────────────────────────────────────────────────
        binding.btnReplayTutorial.setOnClickListener { startTour() }
        if (!memory.tutorialCompleted) {
            // Let the first frame settle so targets are laid out before highlighting them.
            binding.root.postDelayed({
                if (!isFinishing && !isDestroyed) startTour()
            }, 500)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        adRetryRunnable?.let { binding.root.removeCallbacks(it) }
        adRetryRunnable = null
        rewardedAd = null
        heroPulse?.cancel()
        heroPulse = null
        tour?.dismiss()
        tour = null
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        refreshActivateButton()
        renderIgnoreLimitsButton()
        loadProfileFields()
        loadMonitoringFields()
        refreshWidgetCard()
        if (currentSection == R.id.nav_stats) renderStats()
        // Keep the bubble switch in sync and (re)start it if the user left it enabled.
        binding.switchBubble.isChecked = com.venom.grindmate.service.BubbleService.isEnabled(this)
        com.venom.grindmate.service.BubbleService.startIfEnabled(this)
        com.venom.grindmate.widget.KrixWidgetProvider.refresh(applicationContext)
        // Listen for service start/stop so the activate button always reflects the true state
        val filter = IntentFilter(GrindForegroundService.ACTION_SERVICE_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(serviceStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(serviceStateReceiver, filter)
        }
        // Bug 2 fix: reload ad if none is ready when returning to the activity
        if (rewardedAd == null) loadRewardedAd()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(serviceStateReceiver) } catch (_: IllegalArgumentException) {}
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /** Reflects the "ignore limits for today" state on the button label. */
    private fun renderIgnoreLimitsButton() {
        binding.btnStopOverlaySpeech.text = getString(
            if (memory.ignoreLimitsToday) R.string.btn_limits_ignored else R.string.btn_ignore_limits
        )
    }

    private fun loadProfileFields() {
        binding.editProfileName.setText(memory.userName)
        when (memory.userGender) {
            "Male"   -> binding.rgGender.check(R.id.rb_gender_male)
            "Female" -> binding.rgGender.check(R.id.rb_gender_female)
            "Other"  -> binding.rgGender.check(R.id.rb_gender_other)
        }
        binding.editProfileAge.setText(memory.userAge)
        binding.editProfileOccupation.setText(memory.userOccupation)
        binding.editProfileGoal.setText(memory.userGoal)
        binding.editProfileTask.setText(memory.userCurrentTask)
        binding.editProfileSleep.setText(memory.userSleepHours)
        binding.editProfileStruggle.setText(memory.userStruggle)
        // Keyword match (not exact-string) so profiles saved by older builds, whatever
        // punctuation their style label used, still restore the right radio selection.
        val style = memory.userMotivationStyle.lowercase()
        when {
            "tough" in style    -> binding.rgMotivationStyle.check(R.id.rb_style_tough)
            "hype" in style     -> binding.rgMotivationStyle.check(R.id.rb_style_hype)
            "gentle" in style   -> binding.rgMotivationStyle.check(R.id.rb_style_gentle)
            "balanced" in style -> binding.rgMotivationStyle.check(R.id.rb_style_balanced)
            "bully" in style    -> binding.rgMotivationStyle.check(R.id.rb_style_bully)
        }
    }

    // ── Section navigation (side drawer) ─────────────────────────────────────────

    private fun showSection(which: Int) {
        binding.sectionHome.visibility = if (which == R.id.nav_home) View.VISIBLE else View.GONE
        binding.sectionMonitoring.visibility = if (which == R.id.nav_monitoring) View.VISIBLE else View.GONE
        binding.sectionStats.visibility = if (which == R.id.nav_stats) View.VISIBLE else View.GONE
        binding.sectionProfile.visibility = if (which == R.id.nav_profile) View.VISIBLE else View.GONE
        binding.sectionPreferences.visibility = if (which == R.id.nav_preferences) View.VISIBLE else View.GONE
        supportActionBar?.title = when (which) {
            R.id.nav_monitoring  -> getString(R.string.title_monitoring)
            R.id.nav_stats       -> getString(R.string.title_stats)
            R.id.nav_profile     -> getString(R.string.title_profile)
            R.id.nav_preferences -> getString(R.string.title_preferences)
            else                 -> getString(R.string.title_home)
        }
        if (which == R.id.nav_stats) renderStats()
        // Reflect the active destination in the bottom bar. Setting the menu item's checked state
        // (rather than selectedItemId) avoids re-triggering the item-selected listener.
        binding.bottomNav.menu.findItem(which)?.isChecked = true
        currentSection = which
    }

    // ── Stats & streaks ───────────────────────────────────────────────────────

    private fun renderStats() {
        val history = memory.getUsageHistory()
        val hasAny = history.isNotEmpty() || memory.getTodayUsageMs() > 0L
        binding.statsEmpty.visibility = if (hasAny) View.GONE else View.VISIBLE

        // ── Today's budget (live) ──
        val today = memory.todayStat()
        val limit = today.limitMin.coerceAtLeast(1)
        val pct = ((today.usedMin * 100) / limit).coerceIn(0, 100)
        binding.statsTodayProgress.progress = pct
        val remaining = today.limitMin - today.usedMin
        binding.statsTodayRemaining.text =
            if (remaining >= 0) getString(R.string.stats_today_under, remaining)
            else getString(R.string.stats_today_over, -remaining)
        binding.statsTodayUsed.text = "${today.usedMin} / ${today.limitMin} min used today"
        // Green while under budget, amber-red once over.
        val todayColor = ContextCompat.getColor(
            this, if (today.underLimit) R.color.venom_green else R.color.venom_red
        )
        binding.statsTodayProgress.setIndicatorColor(todayColor)
        binding.statsTodayRemaining.setTextColor(
            ContextCompat.getColor(this, if (today.underLimit) R.color.venom_white else R.color.venom_red)
        )

        // ── Streak + headline metrics ──
        binding.statsCurrentStreak.text = memory.currentStreak().toString()
        binding.statsBestStreak.text = memory.bestStreak().toString()
        binding.statsWins.text = memory.focusWins().toString()
        binding.statsWinRate.text = "${memory.winRate()}%"
        binding.statsAvgDaily.text = formatMinutes(memory.avgDailyMinutesWeek())
        binding.statsReclaimed.text = formatMinutes(memory.minutesReclaimed())
        binding.statsDaysTracked.text = memory.daysTracked().toString()
        binding.statsWeekTotal.text = formatMinutes(memory.weekUsageMinutes())

        renderWeekChart()
        renderAppBars()
        renderBestDay()
        renderTopApps()
        renderHourly()
    }

    /** Most-used apps across the whole phone today (screen-time focus, not just monitored apps). */
    private fun renderTopApps() {
        val container = binding.statsTopappsRow
        container.removeAllViews()
        val apps = com.venom.grindmate.monitor.StatsRepository(applicationContext, memory).topAppsOverall(6)
        if (apps.isEmpty()) {
            binding.statsTopappsEmpty.visibility = View.VISIBLE
            return
        }
        binding.statsTopappsEmpty.visibility = View.GONE
        val maxMin = apps.maxOf { it.minutes }.coerceAtLeast(1)
        val density = resources.displayMetrics.density
        val barH = (14 * density).toInt()

        for (app in apps) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * density).toInt() }
            }
            val name = TextView(this).apply {
                text = app.label
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.venom_white))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    (92 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val barWrap = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            val bar = View(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, barH, app.minutes.toFloat().coerceAtLeast(1f)
                )
                setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.venom_amber))
            }
            val spacer = View(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, barH, (maxMin - app.minutes).toFloat().coerceAtLeast(0f)
                )
            }
            barWrap.addView(bar); barWrap.addView(spacer)
            val mins = TextView(this).apply {
                text = formatMinutes(app.minutes)
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.venom_grey_light))
                setPadding((10 * density).toInt(), 0, 0, 0)
            }
            row.addView(name); row.addView(barWrap); row.addView(mins)
            container.addView(row)
        }
    }

    /** 24-bar "when you're on your phone today" pattern from real device usage events. */
    private fun renderHourly() {
        val row = binding.statsHourlyRow
        row.removeAllViews()
        val hours = com.venom.grindmate.monitor.StatsRepository(applicationContext, memory).hourlyUsageMinutesToday()
        val maxMin = (hours.maxOrNull() ?: 0).coerceAtLeast(1)
        val density = resources.displayMetrics.density
        val maxBarPx = (70 * density).toInt()
        val minBarPx = (2 * density).toInt()
        val nowHour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)

        for (h in 0..23) {
            val col = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
                )
            }
            val frac = hours[h].toFloat() / maxMin
            val bar = View(this).apply {
                val px = if (hours[h] > 0) (frac * maxBarPx).toInt().coerceAtLeast(minBarPx) else minBarPx
                layoutParams = android.widget.LinearLayout.LayoutParams((5 * density).toInt(), px)
                setBackgroundColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (h <= nowHour) R.color.venom_amber else R.color.venom_divider
                    )
                )
            }
            col.addView(bar)
            row.addView(col)
        }
    }

    /** Horizontal per-app usage bars for today, sourced from the OS (un-gameable ground truth). */
    private fun renderAppBars() {
        val container = binding.statsAppRow
        container.removeAllViews()
        val apps = com.venom.grindmate.monitor.StatsRepository(applicationContext, memory)
            .perAppMinutesToday()
            .filter { it.minutes > 0 }
        if (apps.isEmpty()) {
            binding.statsAppEmpty.visibility = View.VISIBLE
            return
        }
        binding.statsAppEmpty.visibility = View.GONE
        val maxMin = apps.maxOf { it.minutes }.coerceAtLeast(1)
        val density = resources.displayMetrics.density
        val barH = (14 * density).toInt()

        for (app in apps) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * density).toInt() }
            }
            val name = TextView(this).apply {
                text = app.label
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.venom_white))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    (92 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            // Bar + spacer share the remaining width by weight (= minutes), so bars are comparable.
            val barWrap = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            val bar = View(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, barH, app.minutes.toFloat().coerceAtLeast(1f)
                )
                setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.venom_red))
            }
            val spacer = View(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, barH, (maxMin - app.minutes).toFloat().coerceAtLeast(0f)
                )
            }
            barWrap.addView(bar); barWrap.addView(spacer)
            val mins = TextView(this).apply {
                text = formatMinutes(app.minutes)
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.venom_grey_light))
                setPadding((10 * density).toInt(), 0, 0, 0)
            }
            row.addView(name); row.addView(barWrap); row.addView(mins)
            container.addView(row)
        }
    }

    /** Shows the rolling 30-day best (fewest-minutes) day as a record to beat. */
    private fun renderBestDay() {
        val best = memory.bestDay()
        if (best == null) {
            binding.statsBestDay.text = "—"
            binding.statsBestChallenge.text = ""
            return
        }
        binding.statsBestDay.text = formatMinutes(best.usedMin)
        if (best.date == java.time.LocalDate.now()) {
            binding.statsBestChallenge.text = "Today is your best day so far. Hold the line."
        } else {
            val gap = memory.gapToBestDay()
            binding.statsBestChallenge.text = when {
                gap == null -> "Record set on ${best.date}."
                gap <= 0 -> "You're ${-gap}m under your record so far — keep going."
                else -> "You're ${gap}m over your record. Ease off to beat it."
            }
        }
    }

    /** Builds the last-7-days bar chart programmatically (green = under limit, amber = over). */
    private fun renderWeekChart() {
        val row = binding.statsBarRow
        row.removeAllViews()

        val byDate = memory.getUsageHistory().associateBy { it.date }
        val today = java.time.LocalDate.now()
        val todayStat = memory.todayStat()
        val density = resources.displayMetrics.density
        val maxBarPx = (110 * density).toInt()   // tallest bar; row is 150dp incl. label
        val minBarPx = (3 * density).toInt()
        val dayLetters = arrayOf("M", "T", "W", "T", "F", "S", "S")

        for (offset in 6 downTo 0) {
            val date = today.minusDays(offset.toLong())
            val stat = if (date == today) todayStat else byDate[date]
            val used = stat?.usedMin ?: 0
            val limit = (stat?.limitMin ?: memory.dailyLimitMinutes).coerceAtLeast(1)
            val frac = (used.toFloat() / limit).coerceIn(0f, 1f)
            val hasData = stat != null && used > 0
            val under = stat == null || stat.underLimit

            val column = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            }

            val bar = View(this).apply {
                val h = if (hasData) (frac * maxBarPx).toInt().coerceAtLeast(minBarPx) else minBarPx
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    (16 * density).toInt(), h
                ).apply { bottomMargin = (6 * density).toInt() }
                setBackgroundColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        when {
                            !hasData -> R.color.venom_divider
                            under -> R.color.venom_green
                            else -> R.color.venom_red
                        }
                    )
                )
            }

            val label = TextView(this).apply {
                text = dayLetters[date.dayOfWeek.value - 1]
                textSize = 10f
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (date == today) R.color.venom_white else R.color.venom_grey
                    )
                )
                gravity = android.view.Gravity.CENTER
            }

            column.addView(bar)
            column.addView(label)
            row.addView(column)
        }
    }

    private fun formatMinutes(min: Int): String =
        if (min >= 60) "${min / 60}h ${min % 60}m" else "${min}m"

    // ── First-run tutorial ───────────────────────────────────────────────────────

    private fun startTour() {
        if (tour != null) return // already running
        tour = OnboardingTour(
            activity = this,
            steps = buildTourSteps(),
            navigate = { showSection(it) },
            onFinished = {
                memory.tutorialCompleted = true
                tour = null
                showSection(R.id.nav_home)
            }
        ).also { it.start() }
    }

    private fun buildTourSteps(): List<OnboardingTour.TourStep> = listOf(
        OnboardingTour.TourStep(R.id.nav_home, { null },
            "Welcome to KRIX",
            "Your symbiote that drags you off doomscrolling and back to work. Quick 60-second tour, skip anytime."),
        OnboardingTour.TourStep(R.id.nav_home, { binding.bottomNav },
            "Navigation",
            "Use the bar at the bottom to move between Home, Monitoring, Stats, Profile and Settings."),
        OnboardingTour.TourStep(R.id.nav_home, { binding.btnUsageSettings },
            "Permissions",
            "Grant Usage Access, Display over apps, and Microphone. KRIX can't watch or talk without these."),
        OnboardingTour.TourStep(R.id.nav_home, { binding.btnStartService },
            "Activate KRIX",
            "Turn KRIX on or off here. When it's on, it watches your chosen apps in the background."),
        OnboardingTour.TourStep(R.id.nav_home, { binding.btnStopOverlaySpeech },
            "Ignore limits for today",
            "Tap to let yourself off the hook for the rest of today. KRIX won't pop up on your monitored apps. It still answers if you summon it from the widget. Resets tomorrow."),
        OnboardingTour.TourStep(R.id.nav_home, { binding.statusHeroText },
            "Status",
            "Shows at a glance whether KRIX is dormant or active and hunting."),
        OnboardingTour.TourStep(R.id.nav_monitoring, { binding.btnSelectApps },
            "Apps to monitor",
            "Pick the apps KRIX should police: Instagram, YouTube, whatever eats your time. They share one counter."),
        OnboardingTour.TourStep(R.id.nav_monitoring, { binding.editDailyLimit },
            "Daily limit",
            "Your total daily budget across those apps, in minutes."),
        OnboardingTour.TourStep(R.id.nav_profile, { binding.rgMotivationStyle },
            "KRIX's mood",
            "Choose the vibe: tough love, hype, gentle, balanced, or bully mode if you can take it."),
        OnboardingTour.TourStep(R.id.nav_profile, { binding.btnSaveProfile },
            "Your profile",
            "Tell KRIX your name, goal and struggles, then Save. It remembers and uses this when it talks to you."),
        OnboardingTour.TourStep(R.id.nav_preferences, { binding.switchCaptions },
            "Preferences",
            "Toggle on-screen captions and the glitch/glow effects to taste."),
        OnboardingTour.TourStep(R.id.nav_home, { binding.widgetCard },
            "Home-screen widget",
            "Add the KRIX widget for one-tap Talk, your live usage, and an Activate toggle — straight from your home screen."),
        OnboardingTour.TourStep(R.id.nav_home, { null },
            "You're set!",
            "Grant the permissions, hit Activate, and get to work. KRIX is watching.")
    )

    // ── Monitoring settings ─────────────────────────────────────────────────────

    private data class AppEntry(val label: String, val pkg: String, val icon: Drawable?)

    private fun loadMonitoringFields() {
        binding.editDailyLimit.setText(memory.dailyLimitMinutes.toString())
        updateSelectedAppsSummary()
        updateUsageToday()
    }

    private fun updateSelectedAppsSummary() {
        val pkgs = memory.monitoredApps
        if (pkgs.isEmpty()) {
            binding.textSelectedApps.text = getString(R.string.monitoring_apps_none)
            return
        }
        val pm = packageManager
        val labels = pkgs.map { pkg ->
            try {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: PackageManager.NameNotFoundException) {
                pkg // app uninstalled — show the raw package name
            }
        }.sorted()
        binding.textSelectedApps.text = labels.joinToString(", ")
    }

    private fun updateUsageToday() {
        val usedMin = memory.getTodayUsageMs() / 60_000L
        binding.textUsageToday.text = "${usedMin}m / ${memory.dailyLimitMinutes}m used today"
    }

    private fun saveMonitoringSettings() {
        binding.editDailyLimit.text.toString().toIntOrNull()?.let { memory.dailyLimitMinutes = it }
        // Re-read so the field reflects the coerced/validated value that was actually stored.
        // (The old "grace after reopen" field was removed: grace is now the fixed extension
        // ladder, 15 minutes first then 10 every time after.)
        binding.editDailyLimit.setText(memory.dailyLimitMinutes.toString())
        updateUsageToday()
        hideKeyboard()
        Toast.makeText(this, getString(R.string.monitoring_saved), Toast.LENGTH_SHORT).show()
    }

    private fun showAppPickerDialog() {
        val selected = memory.monitoredApps.toMutableSet()
        val view = layoutInflater.inflate(R.layout.bottom_sheet_app_picker, null)
        val search = view.findViewById<EditText>(R.id.app_search)
        val list = view.findViewById<RecyclerView>(R.id.app_list)
        val count = view.findViewById<TextView>(R.id.app_selected_count)
        val done = view.findViewById<MaterialButton>(R.id.app_done)
        val loadingView = view.findViewById<View>(R.id.app_loading)

        val adapter = AppPickerAdapter(selected) { count.text = "${selected.size} selected" }
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        count.text = "${selected.size} selected"
        search.addTextChangedListener { text -> adapter.filter(text?.toString().orEmpty()) }

        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        sheet.setContentView(view)
        sheet.behavior.apply {
            skipCollapsed = true
            state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
            // Draggable so a swipe DOWN from the handle/header closes the sheet. Because the list is
            // a RecyclerView (a nested-scrolling child), swiping on the list scrolls it instead of
            // dragging the sheet — the drag only takes over from the top, which is what we want.
            isDraggable = true
        }
        // Clear the dialog's default opaque surface so our rounded sheet corners show.
        sheet.setOnShowListener {
            sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }
        done.setOnClickListener {
            memory.monitoredApps = selected
            updateSelectedAppsSummary()
            sheet.dismiss()
        }
        sheet.show()

        // Enumerate launchable apps (+ icons) off the main thread, then swap the spinner for the
        // list. Showing the sheet immediately with a spinner reads far better than a blank wait.
        Thread {
            val apps = loadInstalledApps()
            runOnUiThread {
                if (isFinishing || isDestroyed || !sheet.isShowing) return@runOnUiThread
                adapter.submit(apps)
                loadingView.visibility = View.GONE
                list.visibility = View.VISIBLE
                if (apps.isEmpty()) {
                    Toast.makeText(this, "Couldn't load app list.", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** Enumerates launchable apps with icons, sorted by name. Runs off the main thread. */
    private fun loadInstalledApps(): List<AppEntry> {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return try {
            pm.queryIntentActivities(intent, 0)
                .map {
                    AppEntry(
                        label = it.loadLabel(pm).toString(),
                        pkg = it.activityInfo.packageName,
                        icon = runCatching { it.loadIcon(pm) }.getOrNull()
                    )
                }
                .filter { it.pkg != packageName }
                .distinctBy { it.pkg }
                .sortedBy { it.label.lowercase() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** RecyclerView adapter: app icon + name + checkbox, with live search filtering. */
    private class AppPickerAdapter(
        private val selected: MutableSet<String>,
        private val onSelectionChanged: () -> Unit
    ) : RecyclerView.Adapter<AppPickerAdapter.VH>() {

        private var all: List<AppEntry> = emptyList()
        private var shown: List<AppEntry> = emptyList()

        fun submit(items: List<AppEntry>) {
            all = items; shown = items; notifyDataSetChanged()
        }

        fun filter(query: String) {
            val q = query.trim().lowercase()
            shown = if (q.isEmpty()) all else all.filter { it.label.lowercase().contains(q) }
            notifyDataSetChanged()
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val icon: ImageView = v.findViewById(R.id.row_app_icon)
            val name: TextView = v.findViewById(R.id.row_app_name)
            val check: CheckBox = v.findViewById(R.id.row_app_check)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.row_app_pick, parent, false))

        override fun getItemCount(): Int = shown.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val entry = shown[position]
            holder.icon.setImageDrawable(entry.icon)
            holder.name.text = entry.label
            holder.check.isChecked = selected.contains(entry.pkg)
            holder.itemView.setOnClickListener {
                val nowOn = !selected.contains(entry.pkg)
                if (nowOn) selected.add(entry.pkg) else selected.remove(entry.pkg)
                holder.check.isChecked = nowOn
                onSelectionChanged()
            }
        }
    }

    private fun refreshActivateButton() = renderActivateButton(GrindForegroundService.isRunning)

    private fun renderActivateButton(running: Boolean) {
        renderHeroStatus(running)
        val btn = binding.btnStartService as MaterialButton
        if (running) {
            btn.text = getString(R.string.btn_deactivate_service)
            btn.setBackgroundTintList(
                android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.venom_green_dim)
                )
            )
            btn.setTextColor(ContextCompat.getColor(this, R.color.venom_green))
            btn.strokeColor = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.venom_green)
            )
            btn.strokeWidth = resources.getDimensionPixelSize(R.dimen.stroke_1dp)
        } else {
            btn.text = getString(R.string.btn_activate_service)
            btn.setBackgroundTintList(
                android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.venom_red)
                )
            )
            btn.setTextColor(ContextCompat.getColor(this, R.color.venom_on_accent))
            btn.strokeColor = android.content.res.ColorStateList.valueOf(
                android.graphics.Color.TRANSPARENT
            )
            btn.strokeWidth = 0
        }
    }

    private fun renderHeroStatus(running: Boolean) {
        binding.statusHeroDot.setBackgroundResource(
            if (running) R.drawable.bg_status_granted else R.drawable.bg_status_denied
        )
        binding.statusHeroText.text =
            getString(if (running) R.string.hero_status_active else R.string.hero_status_idle)
        binding.statusHeroText.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.venom_green else R.color.venom_white)
        )
        binding.statusHeroSub.text =
            getString(if (running) R.string.hero_sub_active else R.string.hero_sub_idle)

        if (running) {
            if (heroPulse == null) {
                heroPulse = android.animation.ObjectAnimator
                    .ofFloat(binding.statusHeroDot, "alpha", 1f, 0.25f)
                    .apply {
                        duration = 850
                        repeatCount = android.animation.ValueAnimator.INFINITE
                        repeatMode = android.animation.ValueAnimator.REVERSE
                        start()
                    }
            }
        } else {
            heroPulse?.cancel()
            heroPulse = null
            binding.statusHeroDot.alpha = 1f
        }
    }

    private fun refreshStatus() {
        val hasUsage = PermissionUtils.hasUsageStatsPermission(this)
        val hasOverlay = PermissionUtils.canDrawOverlays(this)
        val hasMic = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val hasNotif = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            PermissionUtils.notificationsEnabled(this)

        setPermissionRow(binding.dotUsage, binding.statusUsage, hasUsage)
        setPermissionRow(binding.dotOverlay, binding.statusOverlay, hasOverlay)
        setPermissionRow(binding.dotMic, binding.statusMic, hasMic)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setPermissionRow(binding.dotNotif, binding.statusNotif, hasNotif)
        } else {
            binding.dotNotif.setBackgroundResource(R.drawable.bg_status_granted)
            binding.statusNotif.text = getString(R.string.status_not_required)
        }

        // Once a permission is granted its card disappears; it returns automatically if the user
        // later revokes it (onResume re-runs refreshStatus). The header hides when nothing's left.
        binding.cardPermUsage.visibility = if (hasUsage) View.GONE else View.VISIBLE
        binding.cardPermOverlay.visibility = if (hasOverlay) View.GONE else View.VISIBLE
        binding.cardPermMic.visibility = if (hasMic) View.GONE else View.VISIBLE
        binding.cardPermNotif.visibility = if (hasNotif) View.GONE else View.VISIBLE
        binding.permissionsHeader.visibility =
            if (hasUsage && hasOverlay && hasMic && hasNotif) View.GONE else View.VISIBLE

        updateSetupAndGating(hasUsage, hasOverlay, hasMic)
    }

    /**
     * Guided-setup banner + Activate gating. KRIX needs Usage Access (to see screen time) and
     * the overlay permission (to appear) to function at all; the mic is optional (for talking
     * back). Until the two essentials are granted we list what's left and lock Activate so a
     * new user can't turn KRIX "on" into a silent no-op.
     */
    private fun updateSetupAndGating(hasUsage: Boolean, hasOverlay: Boolean, hasMic: Boolean) {
        val ready = hasUsage && hasOverlay
        val running = GrindForegroundService.isRunning

        if (ready) {
            binding.setupBannerTitle.text = getString(R.string.setup_title_ready)
            binding.setupBannerBody.text = getString(R.string.setup_body_ready)
            // Hide the banner entirely once they've actually activated; keep showing the
            // "you're ready" nudge until then.
            binding.setupBanner.visibility = if (running) View.GONE else View.VISIBLE
        } else {
            val steps = mutableListOf<String>()
            if (!hasUsage) steps.add("• " + getString(R.string.setup_step_usage))
            if (!hasOverlay) steps.add("• " + getString(R.string.setup_step_overlay))
            if (!hasMic) steps.add("• " + getString(R.string.setup_step_mic))
            binding.setupBannerTitle.text = getString(R.string.setup_title_incomplete)
            binding.setupBannerBody.text = steps.joinToString("\n")
            binding.setupBanner.visibility = View.VISIBLE
        }

        // Activate is enabled when ready, or when already running (so it can be turned off).
        val activatable = ready || running
        binding.btnStartService.isEnabled = activatable
        binding.btnStartService.alpha = if (activatable) 1f else 0.5f
        // Talk needs the overlay permission to actually show KRIX.
        binding.btnTryKrix.alpha = if (hasOverlay) 1f else 0.5f
    }

    /**
     * Prompts the launcher to pin the KRIX home-screen widget. On launchers that support pinning
     * (most modern ones, API 26+) this shows the system "add widget" dialog; otherwise we tell the
     * user how to add it manually.
     */
    private fun promptAddWidget() {
        val awm = AppWidgetManager.getInstance(this)
        val provider = ComponentName(this, com.venom.grindmate.widget.KrixWidgetProvider::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && awm.isRequestPinAppWidgetSupported) {
            try {
                awm.requestPinAppWidget(provider, null, null)
            } catch (_: Exception) {
                Toast.makeText(this, getString(R.string.widget_pin_unsupported), Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, getString(R.string.widget_pin_unsupported), Toast.LENGTH_LONG).show()
        }
    }

    /** Hides the "add the widget" promo once at least one KRIX widget is already on a home screen. */
    private fun refreshWidgetCard() {
        val awm = AppWidgetManager.getInstance(this)
        val provider = ComponentName(this, com.venom.grindmate.widget.KrixWidgetProvider::class.java)
        val placed = runCatching { awm.getAppWidgetIds(provider).isNotEmpty() }.getOrDefault(false)
        binding.widgetCard.visibility = if (placed) View.GONE else View.VISIBLE
    }

    /** Summons KRIX for an on-demand chat from inside the app (same path as the widget/tile). */
    private fun summonKrix() {
        if (!PermissionUtils.canDrawOverlays(this)) {
            Toast.makeText(this, getString(R.string.toast_try_needs_overlay), Toast.LENGTH_LONG).show()
            return
        }
        ContextCompat.startForegroundService(this, GrindForegroundService.buildSummonIntent(this))
    }

    private fun setPermissionRow(dot: View, label: android.widget.TextView, granted: Boolean) {
        dot.setBackgroundResource(
            if (granted) R.drawable.bg_status_granted else R.drawable.bg_status_denied
        )
        label.text = getString(if (granted) R.string.status_granted else R.string.status_required)
        label.setTextColor(
            ContextCompat.getColor(this, if (granted) R.color.venom_green else R.color.venom_grey)
        )
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(currentFocus?.windowToken, 0)
    }

    // ── AdMob helpers ─────────────────────────────────────────────────────────

    private fun loadRewardedAd() {
        adRetryCount = 0
        loadRewardedAdInternal()
    }

    private fun loadRewardedAdInternal() {
        if (isDestroyed) return
        binding.btnWatchAd.isEnabled = false
        RewardedAd.load(
            this,
            AD_UNIT_ID,
            AdRequest.Builder().build(),
            object : RewardedAdLoadCallback() {
                override fun onAdLoaded(ad: RewardedAd) {
                    Log.d(TAG, "Rewarded ad loaded successfully")
                    adRetryCount = 0
                    rewardedAd = ad
                    binding.btnWatchAd.isEnabled = true
                    rewardedAd?.fullScreenContentCallback = object : FullScreenContentCallback() {
                        override fun onAdDismissedFullScreenContent() {
                            rewardedAd = null
                            binding.btnWatchAd.isEnabled = false
                            loadRewardedAd() // preload next
                        }
                        override fun onAdFailedToShowFullScreenContent(e: AdError) {
                            rewardedAd = null
                            binding.btnWatchAd.isEnabled = false
                            loadRewardedAd()
                        }
                    }
                }
                override fun onAdFailedToLoad(e: LoadAdError) {
                    rewardedAd = null
                    // code 0=internal, 1=invalid_request, 2=network, 3=no_fill
                    Log.e(TAG, "Ad failed to load — code=${e.code} msg=${e.message} domain=${e.domain} cause=${e.cause}")
                    // Retry with a fixed delay, up to AD_MAX_RETRIES times.
                    if (adRetryCount < AD_MAX_RETRIES) {
                        adRetryCount++
                        Log.d(TAG, "Scheduling ad retry $adRetryCount/$AD_MAX_RETRIES in ${AD_RETRY_DELAY_MS}ms")
                        val runnable = Runnable { loadRewardedAdInternal() }
                        adRetryRunnable = runnable
                        binding.root.postDelayed(runnable, AD_RETRY_DELAY_MS)
                    } else {
                        // Bug 1 & 3 fix: reset counter and schedule a long retry so the button
                        // can eventually recover without needing an app restart
                        Log.e(TAG, "Ad load gave up after $AD_MAX_RETRIES retries — will retry in 60s")
                        adRetryCount = 0
                        val runnable = Runnable { loadRewardedAdInternal() }
                        adRetryRunnable = runnable
                        binding.root.postDelayed(runnable, 60_000L)
                    }
                }
            }
        )
    }

    private fun showRewardedAd() {
        val ad = rewardedAd
        if (ad == null) {
            Toast.makeText(this, getString(R.string.ad_not_ready), Toast.LENGTH_SHORT).show()
            return
        }
        ad.show(this) { _ ->
            Toast.makeText(this, getString(R.string.ad_thank_you), Toast.LENGTH_LONG).show()
        }
    }
}