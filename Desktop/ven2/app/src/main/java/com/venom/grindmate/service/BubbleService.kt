package com.venom.grindmate.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.venom.grindmate.KrixChatActivity
import com.venom.grindmate.MainActivity
import com.venom.grindmate.R
import com.venom.grindmate.overlay.KrixFaceView
import com.venom.grindmate.overlay.OverlayNotificationChannels
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Hosts a small, draggable KRIX bubble that floats over every app so the user can summon KRIX
 * from anywhere — tap the bubble to open a chat, drag it to reposition. It's a foreground
 * service so the bubble survives app switches and memory pressure; it runs ONLY while the user
 * has the "Floating bubble" toggle on (see Preferences). Tapping the bubble just reuses the
 * existing summon path (ACTION_SUMMON_KRIX on [GrindForegroundService]).
 *
 * This is independent of monitoring: the bubble can be on with monitoring off, and vice versa.
 */
class BubbleService : Service() {

    companion object {
        private const val TAG = "BubbleService"
        private const val NOTIFICATION_ID = 1002
        const val PREFS_NAME = "venom_prefs"
        const val KEY_BUBBLE_ENABLED = "bubble_enabled"
        private const val KEY_BUBBLE_X = "bubble_x"
        private const val KEY_BUBBLE_Y = "bubble_y"
        /** A temporary (on-demand) bubble lingers this long after the session goes idle, then vanishes. */
        private const val TEMP_DISMISS_MS = 9_000L
        /** How much bigger the bubble grows while KRIX is actively engaged (speaking/listening/chat). */
        private const val ACTIVE_SCALE = 1.35f
        /** After this long untouched AND fully idle, KRIX walks itself back to the nearest edge. */
        private const val WALK_IDLE_MS = 5_000L
        /** Walk tuning (matches the approved preview): step cadence, hop height, waddle tilt. */
        private const val WALK_STEP_MS = 190L
        private const val WALK_TILT_DEG = 6f
        /**
         * Edge tuck: after walking home, KRIX slides this fraction of its face past the screen
         * edge and rotates 90 degrees SIDEWAYS so both eyes stack along the visible sliver
         * (upright, one whole eye would be clipped off). Any touch or engagement pops it back out.
         */
        private const val TUCK_DEPTH = 0.44f
        private const val TUCK_MS = 380L
        private const val UNTUCK_MS = 180L

        @Volatile var isRunning = false
            private set

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_BUBBLE_ENABLED, false)

        /** Turn the bubble on/off and persist the choice. No-op start if overlay isn't granted. */
        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_BUBBLE_ENABLED, enabled).apply()
            val intent = Intent(context, BubbleService::class.java)
            if (enabled) {
                if (!Settings.canDrawOverlays(context)) return
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.stopService(intent)
            }
        }

        /** Start the bubble if the user left it enabled (called on app open / boot). */
        fun startIfEnabled(context: Context) {
            if (isEnabled(context) && Settings.canDrawOverlays(context) && !isRunning) {
                runCatching {
                    ContextCompat.startForegroundService(
                        context, Intent(context, BubbleService::class.java)
                    )
                }
            }
        }

        /**
         * Brings KRIX's bubble up on demand (Talk button, or a limit-hit). If the user has the
         * persistent bubble enabled this is a no-op start; if it's disabled, the bubble appears
         * TEMPORARILY and dismisses itself once the talking session ends (KRIX idle + text box
         * closed). No-op without the overlay permission.
         */
        fun summon(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            runCatching {
                ContextCompat.startForegroundService(
                    context, Intent(context, BubbleService::class.java)
                )
            }
        }
    }

    private val windowManager by lazy {
        getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }
    private var bubbleView: View? = null
    private var faceView: KrixFaceView? = null
    private var params: WindowManager.LayoutParams? = null
    private var closeTarget: View? = null
    private var closeActive = false

    // KRIX's live state, mirrored from GrindForegroundService broadcasts. Idle animations only run
    // when KRIX is doing nothing (not speaking, not listening, not being dragged).
    @Volatile private var isSpeaking = false
    @Volatile private var isListening = false
    @Volatile private var isDragging = false
    @Volatile private var chatOpen = false
    @Volatile private var isThinking = false

    /** True whenever KRIX is engaged — drives the "grow while active" bubble size. */
    private val isActive get() = isSpeaking || isListening || chatOpen || isThinking

    // Thinking state: a themed badge above the face (spinning globe / book / pulsing dots, drawn in
    // the KRIX palette) plus a looping eye animation, shown while KRIX fetches a reply.
    private var thinkBadge: com.venom.grindmate.overlay.ThinkingBadge? = null
    private var thinkLoopKind = "think"
    private val thinkLoop = object : Runnable {
        override fun run() {
            if (!isThinking) return
            when (thinkLoopKind) {
                "web" -> faceView?.playGoogly()   // eyes scan around like searching
                else  -> faceView?.playReading()  // eyes flick like reading
            }
            uiHandler.postDelayed(this, 2600L)
        }
    }
    private var activeScaleAnim: AnimatorSet? = null

    // Walk-to-edge: after WALK_IDLE_MS untouched while fully idle (shrunk 1.0x size, not
    // speaking/listening/thinking/chatting), KRIX walks itself to the nearest screen edge with
    // hopping steps and a waddle. Cancelled instantly by any touch or engagement.
    private var walkAnim: Animator? = null
    @Volatile private var isWalking = false
    /** True while KRIX rests sideways, 44% tucked past the screen edge. */
    @Volatile private var isTucked = false
    private val walkRunnable = Runnable { startWalkToEdge() }

    // When the bubble was summoned on demand (Talk / limit-hit) WITHOUT the persistent pref, it's
    // "temporary": it dismisses itself once the session is over (KRIX idle + text box closed).
    private var temporary = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private val idleRunnable = Runnable { playRandomIdleAnimation(); scheduleIdleAnimation() }
    private val dismissRunnable = Runnable {
        // Never auto-dismiss a bubble the user has actually enabled — re-check the pref live, in
        // case it was turned on during the session.
        if (temporary && !isEnabled(this) && !isSpeaking && !isListening && !chatOpen) stopSelf()
    }

    /**
     * Mirrors KRIX's state onto the bubble: the face shows the current mood / listening / speaking,
     * which is how KRIX now "talks" (the old full-screen overlay is gone — the bubble is the face).
     */
    private val krixStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                GrindForegroundService.ACTION_KRIX_MOOD ->
                    intent.getStringExtra(GrindForegroundService.EXTRA_TEXT)?.let { applyMood(it) }
                GrindForegroundService.ACTION_KRIX_SPEAKING -> {
                    isSpeaking = intent.getBooleanExtra(GrindForegroundService.EXTRA_ACTIVE, false)
                    onEngagementChanged()
                }
                GrindForegroundService.ACTION_KRIX_LISTENING -> {
                    isListening = intent.getBooleanExtra(GrindForegroundService.EXTRA_ACTIVE, false)
                    if (isListening) faceView?.setExpression(KrixFaceView.Expression.LISTENING)
                    onEngagementChanged()
                }
                GrindForegroundService.ACTION_CHAT_OPENED -> {
                    chatOpen = true; cancelWalk(); updateTemporaryDismiss(); updateActiveScale()
                }
                GrindForegroundService.ACTION_CHAT_CLOSED -> {
                    chatOpen = false; updateTemporaryDismiss(); updateActiveScale(); armWalkToEdge()
                }
                GrindForegroundService.ACTION_KRIX_THINKING -> {
                    val active = intent.getBooleanExtra(GrindForegroundService.EXTRA_ACTIVE, false)
                    val kind = intent.getStringExtra(GrindForegroundService.EXTRA_TEXT) ?: "think"
                    if (active) startThinking(kind) else stopThinking()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        // If the persistent bubble pref is OFF, this instance was summoned on demand → it's
        // temporary and will dismiss itself when the session goes idle.
        temporary = !isEnabled(this)
        OverlayNotificationChannels.ensureCreated(this)
        startAsForeground()
        addBubble()
        val filter = IntentFilter().apply {
            addAction(GrindForegroundService.ACTION_KRIX_MOOD)
            addAction(GrindForegroundService.ACTION_KRIX_SPEAKING)
            addAction(GrindForegroundService.ACTION_KRIX_LISTENING)
            addAction(GrindForegroundService.ACTION_CHAT_OPENED)
            addAction(GrindForegroundService.ACTION_CHAT_CLOSED)
            addAction(GrindForegroundService.ACTION_KRIX_THINKING)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(krixStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(krixStateReceiver, filter)
        }
        scheduleIdleAnimation()
        armWalkToEdge()
        // A temporary bubble that's summoned but never engaged still cleans itself up.
        updateTemporaryDismiss()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Re-evaluate against the CURRENT pref every start: an enabled bubble is never temporary
        // (so it can never auto-dismiss), and a disabled one summoned on demand is.
        temporary = !isEnabled(this)
        // The bubble may have been torn down by an OS kill and restarted (START_STICKY) with a null
        // intent — make sure it's actually on screen again.
        if (bubbleView == null) addBubble()
        // A fresh summon (e.g. another Talk tap) extends the session.
        uiHandler.removeCallbacks(dismissRunnable)
        updateTemporaryDismiss()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        cancelWalk()
        uiHandler.removeCallbacks(idleRunnable)
        uiHandler.removeCallbacks(dismissRunnable)
        uiHandler.removeCallbacks(thinkLoop)
        thinkBadge?.stop()
        try { unregisterReceiver(krixStateReceiver) } catch (_: IllegalArgumentException) {}
        removeCloseTarget()
        removeBubble()
        super.onDestroy()
    }

    // ── KRIX state → face ───────────────────────────────────────────────────────

    private fun applyMood(mood: String) {
        val e = when (mood.lowercase()) {
            "listening", "curious" -> KrixFaceView.Expression.LISTENING
            "happy"     -> KrixFaceView.Expression.HAPPY
            "tough"     -> KrixFaceView.Expression.TOUGH
            "soft"      -> KrixFaceView.Expression.SOFT
            "surprised" -> KrixFaceView.Expression.SURPRISED
            else        -> KrixFaceView.Expression.NEUTRAL
        }
        faceView?.setExpression(e)
    }

    /** When KRIX goes fully idle, settle the face to neutral and resume idle animations. */
    private fun onEngagementChanged() {
        if (isSpeaking || isListening) {
            uiHandler.removeCallbacks(idleRunnable) // don't animate while engaged
            cancelWalk() // never walk while KRIX is in use (bubble is at ACTIVE_SCALE)
        } else {
            faceView?.setExpression(KrixFaceView.Expression.NEUTRAL)
            scheduleIdleAnimation()
            armWalkToEdge() // back to the shrunk idle size, the 5s walk timer restarts
        }
        updateTemporaryDismiss()
        updateActiveScale()
    }

    // ── Thinking animation (while KRIX fetches a reply) ───────────────────────────

    /** Shows a thinking accessory above the face and loops a thinking eye animation. */
    private fun startThinking(kind: String) {
        thinkLoopKind = kind
        val container = bubbleView as? FrameLayout ?: return
        val face = faceView ?: return
        val wasThinking = isThinking
        isThinking = true
        cancelWalk()
        uiHandler.removeCallbacks(idleRunnable) // don't let idle moods fight the thinking loop
        face.setExpression(KrixFaceView.Expression.LISTENING)
        updateActiveScale()

        // Themed badge floating at the TOP-RIGHT corner of the head — close to KRIX but clear of
        // the face/eyes (centring it covered the face). Drawn on top, so it's never hidden.
        removeThinkBadge()
        val badge = com.venom.grindmate.overlay.ThinkingBadge(this)
        val sz = (28 * density).toInt()
        container.addView(
            badge,
            FrameLayout.LayoutParams(sz, sz, Gravity.TOP or Gravity.END).apply {
                // NEGATIVE margins push the badge OUT into the empty top-right diagonal beside the
                // round head, so it floats just off KRIX instead of sitting over the face. The
                // container has clipChildren/clipToPadding off and the corner stays inside the
                // padded window bounds, so nothing is clipped.
                val m = -(14 * density).toInt()
                topMargin = m
                marginEnd = m
            }
        )
        thinkBadge = badge
        badge.start(
            when (kind) {
                "web"  -> com.venom.grindmate.overlay.ThinkingBadge.Kind.WEB
                "read" -> com.venom.grindmate.overlay.ThinkingBadge.Kind.READ
                else   -> com.venom.grindmate.overlay.ThinkingBadge.Kind.THINK
            }
        )

        uiHandler.removeCallbacks(thinkLoop)
        if (!wasThinking) thinkLoop.run() else uiHandler.postDelayed(thinkLoop, 2600L)
    }

    /** Clears the thinking accessory + loop and returns the face to its resting behaviour. */
    private fun stopThinking() {
        if (!isThinking) return
        isThinking = false
        uiHandler.removeCallbacks(thinkLoop)
        removeThinkBadge()
        if (!isSpeaking && !isListening) faceView?.setExpression(KrixFaceView.Expression.NEUTRAL)
        updateActiveScale()
        if (!isActive && !isDragging) { scheduleIdleAnimation(); armWalkToEdge() }
    }

    private fun removeThinkBadge() {
        val v = thinkBadge ?: return
        v.stop()
        (bubbleView as? FrameLayout)?.removeView(v)
        thinkBadge = null
    }

    /**
     * Grows the bubble while KRIX is active (summoned → speaking/listening/chat open) and shrinks it
     * back once idle. Animated with a gentle overshoot so the size change feels alive. Idle
     * animations are paused while active (see [playRandomIdleAnimation]) so they can't reset the
     * scale mid-engagement.
     */
    private fun updateActiveScale() {
        val face = faceView ?: return
        // Grow only while speaking / listening / chatting — NOT while thinking. Enlarging the face
        // during thinking made it expand over the corner badge (that's why the badge looked like it
        // sat on the face).
        val target = if (isSpeaking || isListening || chatOpen) ACTIVE_SCALE else 1f
        if (face.scaleX == target && activeScaleAnim?.isRunning != true) return
        activeScaleAnim?.cancel()
        activeScaleAnim = AnimatorSet().apply {
            duration = 260
            interpolator = OvershootInterpolator()
            playTogether(
                ObjectAnimator.ofFloat(face, "scaleX", face.scaleX, target),
                ObjectAnimator.ofFloat(face, "scaleY", face.scaleY, target)
            )
            start()
        }
    }

    /** For a temporary (on-demand) bubble: arm a dismiss once nothing is going on. */
    private fun updateTemporaryDismiss() {
        if (!temporary) return
        uiHandler.removeCallbacks(dismissRunnable)
        if (!isSpeaking && !isListening && !chatOpen) {
            uiHandler.postDelayed(dismissRunnable, TEMP_DISMISS_MS)
        }
    }

    // ── Idle animations (random when KRIX is doing nothing) ───────────────────────

    private fun scheduleIdleAnimation() {
        uiHandler.removeCallbacks(idleRunnable)
        uiHandler.postDelayed(idleRunnable, 5_000L + Random.nextLong(9_000L))
    }

    private val density get() = resources.displayMetrics.density

    private fun playRandomIdleAnimation() {
        // Skip while engaged (the bubble is held at ACTIVE_SCALE), being dragged, or mid-walk —
        // an idle animation here would reset the grown scale / stomp the walk transforms.
        if (isActive || isDragging || isWalking) return
        if (isTucked) {
            // While resting sideways in the edge, only the FACE moods play: they live in the
            // eyes/glow on the visible sliver and stay readable. Body-motion moods (spin,
            // bounce, buzz, double-take) would clip against the edge, and the gravity moods
            // (drip, steam) would fall/rise sideways under the 90-degree rotation.
            when (Random.nextInt(6)) {
                0 -> faceView?.playWink()
                1 -> faceView?.playReading()
                2 -> faceView?.playEmber()
                3 -> faceView?.playGoogly()
                4 -> faceView?.playGoo()
                else -> faceView?.playSleepy()
            }
            // The eye moods move the gaze around; re-settle the eyes toward the opening after.
            uiHandler.postDelayed({ if (isTucked && !isDragging) faceView?.lookToward(0f, 4f) }, 3_000L)
            return
        }
        val face = faceView ?: return
        // Twelve idle moods. Body-motion ones animate the face View; the rest are drawn inside
        // KrixFaceView (eyes, glow, goo, drip, steam) via its play* methods.
        when (Random.nextInt(12)) {
            0 -> idleSpinPop(face)
            1 -> idleBouncy(face)
            2 -> idleBuzz(face)
            3 -> idleDoubleTake(face)
            4 -> faceView?.playWink()
            5 -> faceView?.playReading()
            6 -> faceView?.playEmber()
            7 -> faceView?.playGoogly()
            8 -> faceView?.playDrip()
            9 -> faceView?.playSteam()
            10 -> faceView?.playGoo()
            else -> idleSleepy(face)
        }
    }

    /** Resets all transient transforms on the face after an animation finishes. */
    private fun resetFace(face: View) {
        face.rotation = 0f; face.scaleX = 1f; face.scaleY = 1f
        face.translationX = 0f; face.translationY = 0f
    }

    private fun onEnd(action: () -> Unit) = object : AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: Animator) = action()
    }

    /** Quick full spin with a bouncy scale pop. */
    private fun idleSpinPop(face: View) {
        val rot = ObjectAnimator.ofFloat(face, "rotation", 0f, 360f).apply {
            duration = 900; interpolator = AccelerateDecelerateInterpolator()
        }
        val sx = ObjectAnimator.ofFloat(face, "scaleX", 1f, 1.18f, 1f).apply {
            duration = 900; interpolator = OvershootInterpolator()
        }
        val sy = ObjectAnimator.ofFloat(face, "scaleY", 1f, 1.18f, 1f).apply {
            duration = 900; interpolator = OvershootInterpolator()
        }
        AnimatorSet().apply { playTogether(rot, sx, sy); addListener(onEnd { resetFace(face) }); start() }
    }

    /** Big springy up-down hop with squash and stretch. */
    private fun idleBouncy(face: View) {
        val up = -22f * density
        val crouch = AnimatorSet().apply {
            duration = 120; interpolator = DecelerateInterpolator()
            playTogether(
                ObjectAnimator.ofFloat(face, "scaleX", 1f, 1.14f),
                ObjectAnimator.ofFloat(face, "scaleY", 1f, 0.86f)
            )
        }
        val leap = AnimatorSet().apply {
            duration = 200; interpolator = DecelerateInterpolator()
            playTogether(
                ObjectAnimator.ofFloat(face, "translationY", 0f, up),
                ObjectAnimator.ofFloat(face, "scaleX", 1.14f, 0.9f),
                ObjectAnimator.ofFloat(face, "scaleY", 0.86f, 1.16f)
            )
        }
        val fall = AnimatorSet().apply {
            duration = 170; interpolator = AccelerateInterpolator()
            playTogether(
                ObjectAnimator.ofFloat(face, "translationY", up, 0f),
                ObjectAnimator.ofFloat(face, "scaleX", 0.9f, 1.16f),
                ObjectAnimator.ofFloat(face, "scaleY", 1.16f, 0.84f)
            )
        }
        val settle = AnimatorSet().apply {
            duration = 190; interpolator = OvershootInterpolator()
            playTogether(
                ObjectAnimator.ofFloat(face, "scaleX", 1.16f, 1f),
                ObjectAnimator.ofFloat(face, "scaleY", 0.84f, 1f)
            )
        }
        AnimatorSet().apply {
            playSequentially(crouch, leap, fall, settle)
            addListener(onEnd { resetFace(face) })
            start()
        }
    }

    /** Rapid jittery vibration — KRIX can't sit still. */
    private fun idleBuzz(face: View) {
        val d = 3f * density
        ObjectAnimator.ofFloat(face, "translationX", 0f, -d, d, -d, d, -d * 0.7f, d * 0.7f, 0f).apply {
            duration = 500
            addListener(onEnd { resetFace(face) })
            start()
        }
    }

    /** Startled double-take: eyes pop wide (in the face) with a quick scale + recoil. */
    private fun idleDoubleTake(face: View) {
        faceView?.flashSurprise()
        val sx = ObjectAnimator.ofFloat(face, "scaleX", 1f, 1.22f, 1.12f, 1f)
        val sy = ObjectAnimator.ofFloat(face, "scaleY", 1f, 1.22f, 1.12f, 1f)
        val tx = ObjectAnimator.ofFloat(face, "translationX", 0f, -4f * density, 3f * density, 0f)
        AnimatorSet().apply {
            duration = 700; interpolator = DecelerateInterpolator()
            playTogether(sx, sy, tx)
            addListener(onEnd { resetFace(face) })
            start()
        }
    }

    /** Drowsy: head sinks and tilts, then jolts awake (eye droop handled in KrixFaceView). */
    private fun idleSleepy(face: View) {
        faceView?.playSleepy()
        val sink = ObjectAnimator.ofFloat(face, "translationY", 0f, 7f * density, 7f * density, -3f * density, 0f)
        val tilt = ObjectAnimator.ofFloat(face, "rotation", 0f, 8f, 8f, 0f, 0f)
        AnimatorSet().apply {
            duration = 3000; interpolator = AccelerateDecelerateInterpolator()
            playTogether(sink, tilt)
            addListener(onEnd { resetFace(face) })
            start()
        }
    }

    // ── Walk to edge (after 5s fully idle) ────────────────────────────────────────

    /** (Re)starts the 5s countdown to the walk. Safe to call anytime; gates run in the runnable. */
    private fun armWalkToEdge() {
        uiHandler.removeCallbacks(walkRunnable)
        uiHandler.postDelayed(walkRunnable, WALK_IDLE_MS)
    }

    /**
     * Stops a pending or in-progress walk and, if KRIX is resting tucked in the edge, pops it
     * back out upright. Called on any touch, any engagement, and service teardown.
     */
    private fun cancelWalk() {
        uiHandler.removeCallbacks(walkRunnable)
        if (isWalking) {
            isWalking = false // clear BEFORE cancel so the animator's end listener no-ops
            walkAnim?.cancel()
            faceView?.let { resetFace(it) }
            faceView?.lookToward(0f)
        }
        walkAnim = null
        wakeFromTuck()
    }

    /** Slides a tucked KRIX back out of the edge and rotates it upright. No-op when not tucked. */
    private fun wakeFromTuck() {
        if (!isTucked) return
        isTucked = false
        val face = faceView ?: return
        face.lookToward(0f)
        AnimatorSet().apply {
            duration = UNTUCK_MS; interpolator = DecelerateInterpolator()
            playTogether(
                ObjectAnimator.ofFloat(face, "translationX", face.translationX, 0f),
                ObjectAnimator.ofFloat(face, "rotation", face.rotation, 0f)
            )
            start()
        }
    }

    /**
     * KRIX walks itself to the nearest horizontal edge: hopping steps (window x moves linearly,
     * the face bobs, waddles and squashes per step), then a squash landing. Runs ONLY while fully
     * idle, i.e. at the normal shrunk 1.0x size — engagement or any touch cancels it instantly.
     */
    private fun startWalkToEdge() {
        if (isActive || isDragging || isWalking) return
        val container = bubbleView ?: return
        val face = faceView ?: return
        val lp = params ?: return
        val d = density
        val bw = if (container.width > 0) container.width else return
        // IMPORTANT: target only LEGAL window coordinates (0..screenWidth-bw). The old targets
        // pushed the window past the screen edge (negative x / beyond max) and many devices
        // silently clamp that, which left KRIX stopping ~32dp short of the edge on some screens.
        // The final press against the edge (and the tuck) is done with face TRANSLATION instead,
        // which clips at the window edge == screen edge, identically on every device.
        val minX = 0
        val maxX = (screenWidth() - bw).coerceAtLeast(0)
        val startX = lp.x.coerceIn(minX, maxX)
        if (lp.x != startX) {
            // A legacy saved position (old builds allowed out-of-range coords): normalize it so
            // the tuck depth math below stays exact.
            lp.x = startX
            try { windowManager.updateViewLayout(container, lp) } catch (_: Exception) {}
        }
        val goLeft = (startX + bw / 2) < screenWidth() / 2
        val targetX = if (goLeft) minX else maxX
        val dist = kotlin.math.abs(targetX - startX)
        if (dist < 6 * d) {
            // Already at the edge: no walk needed, just tuck in sideways.
            if (!isTucked) { isWalking = true; tuckIntoEdge(face, lp, goLeft) }
            return
        }

        resetFace(face)
        isWalking = true
        face.lookToward(if (goLeft) -5f else 5f) // eyes on the destination
        val faceSize = (if (face.width > 0) face.width else (56 * d).toInt()).toFloat()
        val stepPx = (faceSize * 0.45f).coerceAtLeast(1f)
        val steps = (dist / stepPx).toInt().coerceAtLeast(2)
        val hop = faceSize * 0.12f

        walkAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = steps * WALK_STEP_MS
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                if (!isWalking) return@addUpdateListener
                val p = a.animatedValue as Float
                val phase = (p * steps) % 1f
                val arc = kotlin.math.abs(kotlin.math.sin(phase * Math.PI)).toFloat()
                lp.x = (startX + (targetX - startX) * p).toInt()
                try { windowManager.updateViewLayout(container, lp) } catch (_: Exception) {}
                // Hop + alternating waddle tilt + squash between steps: the "walking" character.
                face.translationY = -hop * arc
                val side = if ((p * steps).toInt() % 2 == 0) -1f else 1f
                face.rotation = side * WALK_TILT_DEG * kotlin.math.sin(phase * Math.PI).toFloat()
                val squash = 1f - 0.10f * (1f - arc) * (1f - arc) * (1f - arc)
                face.scaleY = squash
                face.scaleX = 2f - squash
            }
            addListener(onEnd { if (isWalking) landAfterWalk(face, lp, goLeft) })
            start()
        }
    }

    /** Squash landing + overshoot settle at the edge, then the sideways tuck. */
    private fun landAfterWalk(face: KrixFaceView, lp: WindowManager.LayoutParams, goLeft: Boolean) {
        val squash = AnimatorSet().apply {
            duration = 110; interpolator = DecelerateInterpolator()
            playTogether(
                ObjectAnimator.ofFloat(face, "translationY", face.translationY, 0f),
                ObjectAnimator.ofFloat(face, "rotation", face.rotation, 0f),
                ObjectAnimator.ofFloat(face, "scaleX", face.scaleX, 1.16f),
                ObjectAnimator.ofFloat(face, "scaleY", face.scaleY, 0.82f)
            )
        }
        val settle = AnimatorSet().apply {
            duration = 180; interpolator = OvershootInterpolator()
            playTogether(
                ObjectAnimator.ofFloat(face, "scaleX", 1.16f, 1f),
                ObjectAnimator.ofFloat(face, "scaleY", 0.82f, 1f)
            )
        }
        walkAnim = AnimatorSet().apply {
            playSequentially(squash, settle)
            addListener(onEnd { if (isWalking) tuckIntoEdge(face, lp, goLeft) })
            start()
        }
    }

    /**
     * Slides KRIX 44% past the screen edge while rotating it 90 degrees sideways, so both eyes
     * stack vertically along the visible sliver (upright, one eye would be clipped off entirely).
     * The eyes then drift toward the opening. The slide reuses the container's transparent
     * padding: the face translates into the window's own off-screen padding area, so the window
     * position never has to leave the normal clamp range.
     */
    private fun tuckIntoEdge(face: KrixFaceView, lp: WindowManager.LayoutParams, goLeft: Boolean) {
        val faceSize = (if (face.width > 0) face.width else (56 * density).toInt()).toFloat()
        // The slide covers the container's transparent padding FIRST (pressing the face flush
        // against the actual screen edge) and then 44% of the face past it. Because the window
        // itself never leaves legal coordinates, the clip at the window boundary IS the screen
        // edge, so the tuck depth is exact on every screen size.
        val pad = 32 * density
        val slide = pad + faceSize * TUCK_DEPTH
        val tx = if (goLeft) -slide else slide
        val rot = if (goLeft) -90f else 90f
        walkAnim = AnimatorSet().apply {
            duration = TUCK_MS; interpolator = DecelerateInterpolator()
            playTogether(
                ObjectAnimator.ofFloat(face, "translationX", face.translationX, tx),
                ObjectAnimator.ofFloat(face, "rotation", face.rotation, rot)
            )
            addListener(onEnd {
                if (!isWalking) return@onEnd
                isWalking = false
                isTucked = true
                // Local +y maps to the visible side under both +-90 rotations: eyes peek out.
                face.lookToward(0f, 4f)
                // Persist like a manual drag would, so the bubble reappears here next time.
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putInt(KEY_BUBBLE_X, lp.x).putInt(KEY_BUBBLE_Y, lp.y).apply()
                scheduleIdleAnimation()
            })
            start()
        }
    }

    private fun startAsForeground() {
        val notification = NotificationCompat.Builder(this, OverlayNotificationChannels.FOREGROUND_ID)
            .setContentTitle(getString(R.string.bubble_notif_title))
            .setContentText(getString(R.string.bubble_notif_body))
            .setSmallIcon(R.drawable.ic_stat_grind)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                ServiceCompat.startForeground(
                    this, NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Bubble FGS start failed — stopping: ${e.message}")
            stopSelf()
        }
    }

    private fun overlayType() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun addBubble() {
        if (bubbleView != null) return
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return }

        val sizePx = resources.getDimensionPixelSize(R.dimen.bubble_size)
        val face = KrixFaceView(this).apply {
            setExpression(KrixFaceView.Expression.NEUTRAL)
        }
        faceView = face
        val density = resources.displayMetrics.density
        // Generous transparent padding around the face so the hop / scoot / peek animations have
        // room to move WITHIN the window (and clipToPadding/clipChildren off so nothing is clipped).
        val pad = (32 * density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(pad, pad, pad, pad)
            clipToPadding = false
            clipChildren = false
            addView(face, sizePx, sizePx)
        }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(KEY_BUBBLE_X, (16 * density).toInt())
            y = prefs.getInt(KEY_BUBBLE_Y, (140 * density).toInt())
            title = "KRIX Bubble"
        }
        // Clamp a saved position so the (now larger) window can't start partly off-screen.
        val bubblePx = sizePx + 2 * pad
        lp.x = lp.x.coerceIn(-pad, (screenWidth() - bubblePx + pad).coerceAtLeast(-pad))
        lp.y = lp.y.coerceIn(-pad, (screenHeight() - bubblePx + pad).coerceAtLeast(-pad))

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false

        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Any touch interrupts a walk immediately (KRIX freezes where it is) and
                    // resets the 5s idle timer.
                    cancelWalk()
                    initialX = lp.x; initialY = lp.y
                    downRawX = event.rawX; downRawY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (hypot(dx.toDouble(), dy.toDouble()) > touchSlop && !dragging) {
                        dragging = true
                        isDragging = true       // pause idle animations while the user drags
                        showCloseTarget() // reveal the "drop here to remove" target once dragging starts
                    }
                    // Clamp so the bubble can never be dragged off-screen and "disappear". The
                    // transparent padding may overflow the edge, but the face stays fully visible.
                    val bw = if (container.width > 0) container.width else sizePx + 2 * pad
                    val bh = if (container.height > 0) container.height else sizePx + 2 * pad
                    val minX = -pad; val minY = -pad
                    val maxX = (screenWidth() - bw + pad).coerceAtLeast(minX)
                    val maxY = (screenHeight() - bh + pad).coerceAtLeast(minY)
                    lp.x = (initialX + dx.toInt()).coerceIn(minX, maxX)
                    lp.y = (initialY + dy.toInt()).coerceIn(minY, maxY)
                    try { windowManager.updateViewLayout(container, lp) } catch (_: Exception) {}
                    if (dragging) highlightCloseTarget(inCloseZone(event.rawX, event.rawY))
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        if (inCloseZone(event.rawX, event.rawY)) {
                            // Dropped on the close target — turn the bubble off entirely. Defer the
                            // service stop (which removes this very view) until after the current
                            // touch dispatch finishes, so we don't tear the view down mid-event.
                            removeCloseTarget()
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                setEnabled(this@BubbleService, false)
                            }
                            return@setOnTouchListener true
                        }
                        // Persist the resting position so the bubble stays where the user left it.
                        prefs.edit().putInt(KEY_BUBBLE_X, lp.x).putInt(KEY_BUBBLE_Y, lp.y).apply()
                        removeCloseTarget()
                    } else {
                        openChat()
                    }
                    isDragging = false
                    scheduleIdleAnimation() // resume idle animations after the gesture
                    armWalkToEdge()         // and restart the 5s walk-home countdown
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    removeCloseTarget(); isDragging = false
                    scheduleIdleAnimation(); armWalkToEdge(); true
                }
                else -> false
            }
        }

        try {
            windowManager.addView(container, lp)
            bubbleView = container
            params = lp
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add bubble: ${e.message}")
            stopSelf()
        }
    }

    private fun removeBubble() {
        val v = bubbleView ?: return
        try { windowManager.removeView(v) } catch (_: Exception) {}
        bubbleView = null
        faceView = null
        params = null
    }

    // ── Drag-to-close target ────────────────────────────────────────────────────

    private fun screenHeight(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            windowManager.currentWindowMetrics.bounds.height()
        else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(m)
            m.heightPixels
        }

    private fun screenWidth(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            windowManager.currentWindowMetrics.bounds.width()
        else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(m)
            m.widthPixels
        }

    /**
     * True only when the finger is dropped ON the close target (within a small radius of it), not
     * merely anywhere along the bottom band — so repositioning the bubble low on the screen never
     * removes it by accident.
     */
    private fun inCloseZone(rawX: Float, rawY: Float): Boolean {
        val d = resources.displayMetrics.density
        val cx = screenWidth() / 2f
        val cy = screenHeight() - 90f * d   // target center: 60dp bottom offset + 30dp half-size
        return hypot((rawX - cx).toDouble(), (rawY - cy).toDouble()) <= 100f * d
    }

    private fun closeTargetDrawable(active: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (active) Color.parseColor("#CC401010") else Color.parseColor("#CC1A1A1A"))
            setStroke((2 * resources.displayMetrics.density).toInt(), Color.parseColor("#FF4D4D"))
        }

    private fun showCloseTarget() {
        if (closeTarget != null) return
        val density = resources.displayMetrics.density
        val sz = (60 * density).toInt()
        closeActive = false
        val tv = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = closeTargetDrawable(false)
        }
        val lp = WindowManager.LayoutParams(
            sz, sz, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (60 * density).toInt()
            title = "KRIX Bubble Close"
        }
        try { windowManager.addView(tv, lp); closeTarget = tv } catch (_: Exception) {}
    }

    /** Visually grow/redden the target while the bubble hovers over it. */
    private fun highlightCloseTarget(active: Boolean) {
        if (active == closeActive) return  // only update on change — avoids per-move allocations
        closeActive = active
        val tv = closeTarget as? TextView ?: return
        tv.background = closeTargetDrawable(active)
        tv.scaleX = if (active) 1.25f else 1f
        tv.scaleY = if (active) 1.25f else 1f
    }

    private fun removeCloseTarget() {
        val v = closeTarget ?: return
        try { windowManager.removeView(v) } catch (_: Exception) {}
        closeTarget = null
        closeActive = false
    }

    /** Tapping the bubble opens the text box (KrixChatActivity), where the user can type or talk. */
    private fun openChat() {
        runCatching {
            startActivity(
                Intent(this, KrixChatActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
