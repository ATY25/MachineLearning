package com.venom.grindmate.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * KRIX's on-screen face: a clean amber "symbiote blob" whose dark eyes carry all the emotion —
 * no eyebrows, no mouth. It blinks and glances on its own, breathes subtly, and morphs expression
 * via [setExpression]. Each mood uses a clearly different eye SHAPE (not just size) so neutral /
 * curious / surprised stay distinct.
 *
 * Beyond the always-on idle (blink/breathe/glance), the bubble triggers richer one-shot idle
 * "moods" through the public play* methods below — wink, reading eyes, ember glow, googly roam,
 * drip, steam, goo morph and sleepy droop. The body-motion idles (spin, bounce, buzz…) live in
 * BubbleService and animate this whole View; the ones here change what's drawn INSIDE the face.
 *
 * Drawn in a 100×100 "design space" and scaled to fit, so it stays crisp at any size.
 */
class KrixFaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    enum class Expression { NEUTRAL, LISTENING, HAPPY, TOUGH, SOFT, SURPRISED }

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF9E22"); style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55FF9E22"); style = Paint.Style.STROKE; strokeWidth = 2.5f
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#140D04"); style = Paint.Style.FILL
    }
    private val steamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF9E22"); style = Paint.Style.FILL
    }

    private val blob = Path()
    private val eyeL = Path()
    private val eyeR = Path()

    private var expression = Expression.NEUTRAL
    private var pendingExpression = Expression.NEUTRAL

    private var blink = 1f       // vertical eye openness (1 open, ~0 closed) — auto blink
    private var breathe = 1f     // subtle idle body scale
    private var pop = 1f         // one-shot scale bump on surprise / joy
    private var gazeX = 0f       // horizontal eye drift in design units
    private var gazeY = 0f       // vertical eye drift in design units
    private var winkLeft = 1f    // left-eye openness multiplier (for the wink mood)
    private var lid = 1f         // both-eye openness multiplier (sleepy / steam droop)
    private var dripT = -1f      // 0..1 drip progress; <0 = inactive
    private var steamT = -1f     // 0..1 steam progress; <0 = inactive
    private var gooAmp = 0f      // goo-morph amplitude; 0 = undeformed blob
    private val eyeCy = 51f

    private var blinkAnim: ValueAnimator? = null
    private var changeAnim: ValueAnimator? = null
    private var breatheAnim: ValueAnimator? = null
    private var popAnim: ValueAnimator? = null
    private var gazeAnim: ValueAnimator? = null
    private var idleAnim: ValueAnimator? = null   // shared one-shot for the play* moods
    private val blinkRunnable = Runnable { doBlink() }
    private val gazeRunnable = Runnable { doGlance() }

    // ── Interactive eye-follow ───────────────────────────────────────────────────
    // When the user touches/drags on (or near) the face, the pupils track their finger like
    // googly eyes. Host views enable this from prefs (LockInMemory.eyeFollowEnabled).
    /**
     * Host toggle — when false the view ignores touches and just runs its idle behaviour. Defaults
     * OFF so existing hosts (e.g. the draggable bubble) keep their own touch handling untouched;
     * the breathe overlay turns it ON explicitly from prefs.
     */
    var followEnabled: Boolean = false
    /** True while a finger is actively being tracked (suppresses the auto-glance). */
    private var following = false
    /** Max pupil travel in design units — kept inside the blob so the eyes never clip out. */
    private val maxGaze = 4.5f

    init {
        buildBlob()
        rebuildEyes()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startBreathing()
        scheduleNextBlink()
        scheduleNextGlance()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(blinkRunnable); removeCallbacks(gazeRunnable)
        blinkAnim?.cancel(); changeAnim?.cancel(); breatheAnim?.cancel()
        popAnim?.cancel(); gazeAnim?.cancel(); idleAnim?.cancel()
    }

    /** Switch expression. Masked by a quick blink so the swap reads naturally. Cancel-safe. */
    fun setExpression(e: Expression) {
        if (e == expression && changeAnim?.isRunning != true) return
        pendingExpression = e
        changeAnim?.cancel()
        var swapped = false
        changeAnim = ValueAnimator.ofFloat(1f, 0.05f, 1f).apply {
            duration = 200
            addUpdateListener {
                val v = it.animatedValue as Float
                blink = v
                if (!swapped && v <= 0.12f) {
                    expression = pendingExpression
                    rebuildEyes()
                    if (expression == Expression.SURPRISED || expression == Expression.HAPPY) doPop()
                    swapped = true
                }
                invalidate()
            }
            start()
        }
    }

    // ── One-shot idle "moods" (triggered by BubbleService) ───────────────────────

    private fun startIdle(anim: ValueAnimator, onDone: () -> Unit) {
        idleAnim?.cancel()
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) = onDone()
        })
        idleAnim = anim
        anim.start()
    }

    /**
     * Points the eyes toward a direction and holds them there (design units, ~±5). Used while
     * KRIX walks itself to the screen edge (looking where it's going) and while it rests tucked
     * sideways in the edge (eyes drifted toward the visible opening). Pass zeros to release;
     * the autonomous glance cycle then resumes on its own schedule.
     */
    fun lookToward(dx: Float, dy: Float = 0f) {
        gazeAnim?.cancel()
        gazeX = dx
        gazeY = dy
        invalidate()
    }

    /** A quick wink of the left eye only, with a tiny held close. */
    fun playWink() {
        startIdle(
            ValueAnimator.ofFloat(1f, 0.05f, 0.05f, 1f).apply {
                duration = 650
                addUpdateListener { winkLeft = it.animatedValue as Float; invalidate() }
            }
        ) { winkLeft = 1f; invalidate() }
    }

    /** Eyes flick across in lines, like reading text. */
    fun playReading() {
        gazeAnim?.cancel()
        val xs = floatArrayOf(-3f, -1f, 1f, 3f, -3f, -1f, 1f, 3f)
        val ys = floatArrayOf(-1f, -1f, -1f, -1f, 2f, 2f, 2f, 2f)
        startIdle(
            ValueAnimator.ofInt(0, xs.size - 1).apply {
                duration = 2400
                addUpdateListener {
                    val i = (it.animatedValue as Int).coerceIn(0, xs.size - 1)
                    gazeX = xs[i]; gazeY = ys[i]; invalidate()
                }
            }
        ) { gazeX = 0f; gazeY = 0f; invalidate() }
    }

    /** Eyes wander around in a slow circle — no body movement. */
    fun playGoogly() {
        gazeAnim?.cancel()
        startIdle(
            ValueAnimator.ofFloat(0f, (4.0 * Math.PI).toFloat()).apply {
                duration = 2600
                addUpdateListener {
                    val a = it.animatedValue as Float
                    gazeX = 3.2f * cos(a); gazeY = 3.2f * sin(a); invalidate()
                }
            }
        ) { gazeX = 0f; gazeY = 0f; invalidate() }
    }

    /** Body glows and flickers like a live coal. */
    fun playEmber() {
        val ev = ArgbEvaluator()
        val base = Color.parseColor("#FF9E22"); val hot = Color.parseColor("#FFC061")
        val gBase = Color.parseColor("#55FF9E22"); val gHot = Color.parseColor("#AAFFB347")
        startIdle(
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 700; repeatCount = 3; repeatMode = ValueAnimator.REVERSE
                addUpdateListener {
                    val t = it.animatedValue as Float
                    bodyPaint.color = ev.evaluate(t, base, hot) as Int
                    glowPaint.color = ev.evaluate(t, gBase, gHot) as Int
                    glowPaint.strokeWidth = 2.5f + 3f * t
                    invalidate()
                }
            }
        ) {
            bodyPaint.color = base
            glowPaint.color = gBase
            glowPaint.strokeWidth = 2.5f
            invalidate()
        }
    }

    /** A droplet forms underneath and falls away. */
    fun playDrip() {
        startIdle(
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 2200
                addUpdateListener { dripT = it.animatedValue as Float; invalidate() }
            }
        ) { dripT = -1f; invalidate() }
    }

    /** Narrowed eyes with angry steam puffs rising. */
    fun playSteam() {
        startIdle(
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1500; repeatCount = 1
                addUpdateListener { steamT = it.animatedValue as Float; lid = 0.5f; invalidate() }
            }
        ) { steamT = -1f; lid = 1f; invalidate() }
    }

    /** Symbiote slowly oozes and reshapes (the blob outline morphs). */
    fun playGoo() {
        gooAmp = 3.5f
        startIdle(
            ValueAnimator.ofFloat(0f, (4.0 * Math.PI).toFloat()).apply {
                duration = 3200
                addUpdateListener { buildBlob(it.animatedValue as Float, gooAmp); invalidate() }
            }
        ) { gooAmp = 0f; buildBlob(); invalidate() }
    }

    /** Eyes droop closed then jolt back open (paired with a head-sink in BubbleService). */
    fun playSleepy() {
        startIdle(
            ValueAnimator.ofFloat(1f, 0.5f, 0.12f, 0.12f, 1.15f, 1f).apply {
                duration = 3000
                addUpdateListener { lid = it.animatedValue as Float; invalidate() }
            }
        ) { lid = 1f; invalidate() }
    }

    /** A brief wide-eyed surprise (used by the double-take body animation). */
    fun flashSurprise() {
        setExpression(Expression.SURPRISED)
        postDelayed({ setExpression(Expression.NEUTRAL) }, 600)
    }

    // ── Interactive eye-follow ───────────────────────────────────────────────────

    /**
     * Points the pupils toward a touch location given in THIS view's pixel coordinates. Maps the
     * point into the 100×100 design space, offsets from the face centre, clamps to [maxGaze], and
     * eases the eyes toward it for a soft "spring" feel. Cancels idle gaze animations while active.
     */
    fun lookAt(viewX: Float, viewY: Float) {
        if (!followEnabled) return
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val scale = size / 100f
        val ox = (viewX - (width - size) / 2f) / scale - 50f   // design-space offset from centre
        val oy = (viewY - (height - size) / 2f) / scale - 52f
        val tx = (ox / 50f * maxGaze).coerceIn(-maxGaze, maxGaze)
        val ty = (oy / 50f * maxGaze).coerceIn(-maxGaze, maxGaze)
        following = true
        gazeAnim?.cancel()
        idleAnim?.cancel()
        removeCallbacks(gazeRunnable)
        gazeX += (tx - gazeX) * 0.6f   // ease toward target
        gazeY += (ty - gazeY) * 0.6f
        invalidate()
    }

    /** Releases the finger-follow: eyes glide back to centre and idle glancing resumes. */
    fun stopLooking() {
        if (!following) return
        following = false
        gazeAnim?.cancel()
        val fromX = gazeX
        val fromY = gazeY
        gazeAnim = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 350
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                gazeX = fromX * f; gazeY = fromY * f; invalidate()
            }
            start()
        }
        scheduleNextGlance()
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!followEnabled) return super.onTouchEvent(event)
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> { lookAt(event.x, event.y); true }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { stopLooking(); true }
            else -> super.onTouchEvent(event)
        }
    }

    // ── Drawing ────────────────────────────────────────────────────────────────

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val scale = size / 100f
        val dx = (width - size) / 2f
        val dy = (height - size) / 2f

        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)
        val s = breathe * pop
        canvas.scale(s, s, 50f, 52f)

        canvas.drawPath(blob, bodyPaint)
        canvas.drawPath(blob, glowPaint)

        // Falling droplet (drip mood).
        if (dripT >= 0f) {
            val y = 80f + dripT * 30f
            val r = (1f - dripT) * 5f + 1.5f
            canvas.drawCircle(50f, y, r, bodyPaint)
        }

        // Rising steam puffs (steam mood).
        if (steamT >= 0f) {
            val rise = steamT * 22f
            steamPaint.alpha = ((1f - steamT) * 150f).toInt().coerceIn(0, 255)
            canvas.drawCircle(41f, 20f - rise, 3.5f + steamT * 3f, steamPaint)
            canvas.drawCircle(59f, 16f - rise, 3.5f + steamT * 3f, steamPaint)
        }

        // Eyes drift with gaze; each squashes independently on blink / droop / wink.
        canvas.save()
        canvas.translate(gazeX, gazeY)
        canvas.save()
        canvas.scale(1f, (blink * lid * winkLeft).coerceAtLeast(0.02f), 38f, eyeCy)
        canvas.drawPath(eyeL, eyePaint)
        canvas.restore()
        canvas.save()
        canvas.scale(1f, (blink * lid).coerceAtLeast(0.02f), 62f, eyeCy)
        canvas.drawPath(eyeR, eyePaint)
        canvas.restore()
        canvas.restore()

        canvas.restore()
    }

    // ── Geometry ───────────────────────────────────────────────────────────────

    /**
     * Builds the blob. With [amp] > 0 the four extreme points are perturbed by sine waves at
     * [phase] (different per point) so the outline gently oozes — used by the goo-morph mood.
     */
    private fun buildBlob(phase: Float = 0f, amp: Float = 0f) {
        fun d(seed: Float) = if (amp == 0f) 0f else amp * sin(phase + seed)
        val rx = 81f + d(0f)
        val lx = 19f - d(2f)
        val by = 84f + d(1f)
        val ty = 20f - d(3f)
        blob.reset()
        blob.moveTo(50f, ty)
        blob.cubicTo(69f, ty, rx, 34f + d(0.5f), rx, 53f)
        blob.cubicTo(rx, 73f + d(1.5f), 67f, by, 50f, by)
        blob.cubicTo(33f, by, lx, 73f + d(2.5f), lx, 53f)
        blob.cubicTo(lx, 34f + d(3.5f), 31f, ty, 50f, ty)
        blob.close()
    }

    private fun oval(p: Path, cx: Float, cy: Float, rx: Float, ry: Float) =
        p.addOval(cx - rx, cy - ry, cx + rx, cy + ry, Path.Direction.CW)

    private fun crescentUp(p: Path, cx: Float) {
        p.moveTo(cx - 9f, 54f); p.quadTo(cx, 42f, cx + 9f, 54f); p.quadTo(cx, 49f, cx - 9f, 54f); p.close()
    }

    private fun crescentDown(p: Path, cx: Float) {
        p.moveTo(cx - 8f, 48f); p.quadTo(cx, 59f, cx + 8f, 48f); p.quadTo(cx, 53f, cx - 8f, 48f); p.close()
    }

    /** Each expression gets a distinctly different eye SHAPE — no eyebrows needed to read it. */
    private fun rebuildEyes() {
        eyeL.reset(); eyeR.reset()
        when (expression) {
            Expression.NEUTRAL -> {                              // calm, round-ish
                oval(eyeL, 38f, 51f, 7f, 9f); oval(eyeR, 62f, 51f, 7f, 9f)
            }
            Expression.LISTENING -> {                            // tall + narrow, looking up = curious
                oval(eyeL, 38f, 48f, 5.5f, 11.5f); oval(eyeR, 62f, 48f, 5.5f, 11.5f)
            }
            Expression.SURPRISED -> {                            // big + wide
                oval(eyeL, 38f, 51f, 10f, 11.5f); oval(eyeR, 62f, 51f, 10f, 11.5f)
            }
            Expression.HAPPY -> {                                // upward smiling crescents
                crescentUp(eyeL, 38f); crescentUp(eyeR, 62f)
            }
            Expression.SOFT -> {                                 // downward gentle crescents
                crescentDown(eyeL, 38f); crescentDown(eyeR, 62f)
            }
            Expression.TOUGH -> {                                // angled angry slits
                eyeL.moveTo(30f, 45f); eyeL.lineTo(47f, 53f); eyeL.lineTo(46f, 59f); eyeL.lineTo(31f, 52f); eyeL.close()
                eyeR.moveTo(70f, 45f); eyeR.lineTo(53f, 53f); eyeR.lineTo(54f, 59f); eyeR.lineTo(69f, 52f); eyeR.close()
            }
        }
    }

    // ── Animation ──────────────────────────────────────────────────────────────

    private fun startBreathing() {
        breatheAnim?.cancel()
        breatheAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2400
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { breathe = 1f + 0.025f * (it.animatedValue as Float); invalidate() }
            start()
        }
    }

    private fun doPop() {
        popAnim?.cancel()
        popAnim = ValueAnimator.ofFloat(1.2f, 1f).apply {
            duration = 300
            interpolator = DecelerateInterpolator()
            addUpdateListener { pop = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun scheduleNextBlink() {
        removeCallbacks(blinkRunnable)
        postDelayed(blinkRunnable, 2200L + Random.nextLong(2600L))
    }

    private fun doBlink() {
        if (changeAnim?.isRunning != true) {
            blinkAnim?.cancel()
            blinkAnim = ValueAnimator.ofFloat(1f, 0.05f, 1f).apply {
                duration = 170
                addUpdateListener { blink = it.animatedValue as Float; invalidate() }
                start()
            }
        }
        scheduleNextBlink()
    }

    private fun scheduleNextGlance() {
        removeCallbacks(gazeRunnable)
        postDelayed(gazeRunnable, 2600L + Random.nextLong(3400L))
    }

    private fun doGlance() {
        // While the user is steering the eyes by touch, don't fight them with an auto-glance.
        if (following) { scheduleNextGlance(); return }
        gazeAnim?.cancel()
        val target = listOf(-3f, -2.2f, 2.2f, 3f).random()
        gazeAnim = ValueAnimator.ofFloat(0f, target, target, 0f).apply {
            duration = 1100
            addUpdateListener { gazeX = it.animatedValue as Float; invalidate() }
            start()
        }
        scheduleNextGlance()
    }
}
