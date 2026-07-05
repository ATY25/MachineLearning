package com.venom.grindmate.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Full-screen, touch-transparent screen effects for KRIX:
 *
 *  - GLITCH ENTRANCE: a short, sharp digital-glitch burst — dark flashes, RGB-split torn
 *    bands and scanlines — that plays once when KRIX appears, then clears. Deliberately
 *    cheap (a handful of rects per frame) so it doesn't stutter on budget phones, unlike
 *    the old per-frame tendril path math.
 *  - SPEAKING PULSE: a deep-red glow breathing at the screen edges while KRIX talks.
 *
 * The overlay window only exists while an effect is active and never intercepts
 * touches (FLAG_NOT_TOUCHABLE). All calls must come from the main thread.
 */
class LockInEffectsOverlay(private val context: Context) {

    companion object {
        /**
         * Whether the glitch/glow effects should be ON by default (i.e. when the user has never
         * touched the toggle). The fullscreen translucent effect window is expensive to composite
         * over another app, so we default it OFF on low-RAM / low-core hardware where it's the
         * worst lag offender. The user can still switch it on in Preferences.
         */
        fun defaultEnabled(context: Context): Boolean {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager
            val lowEnd = am?.isLowRamDevice == true ||
                Runtime.getRuntime().availableProcessors() <= 4
            return !lowEnd
        }
    }

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: EffectsView? = null

    /** Plays the one-shot glitch entrance. (Name kept for the service call site.) */
    fun playTakeover() {
        ensureView()?.startGlitch()
    }

    /** Turns the speaking edge-pulse on or off. Idempotent. */
    fun setSpeaking(active: Boolean) {
        if (active) ensureView()?.setSpeaking(true)
        else view?.setSpeaking(false)
    }

    /** Removes the effect window immediately (service stopping / overlay dismissed). */
    fun hide() {
        val v = view ?: return
        view = null
        try { windowManager.removeView(v) } catch (_: Exception) {}
    }

    private fun ensureView(): EffectsView? {
        view?.let { return it }
        val v = EffectsView(context) { hide() }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                // NO_LIMITS lets the effect extend under the status bar / nav bar so the glow
                // covers the WHOLE screen (otherwise the top notification-icon strip is left bare).
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "LockIn Effects"
            // Draw into the display cutout / notch area too, so coverage is truly edge-to-edge.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        return try {
            windowManager.addView(v, params)
            view = v
            v
        } catch (e: Exception) {
            null // overlay permission revoked mid-session — effects silently skip
        }
    }
}

/**
 * Time-driven renderer: each frame computes state from elapsed time and schedules the
 * next frame only while something animates, then reports idle for window teardown.
 */
private class EffectsView(
    context: Context,
    private val onIdle: () -> Unit
) : View(context) {

    companion object {
        private const val GLITCH_MS = 620f
        private const val PULSE_PERIOD_MS = 1150f
        // Amber accent to match the app theme (names kept for minimal churn). The amber/cyan
        // split still reads as chromatic-aberration glitch, and the edge pulse glows amber.
        private val GLITCH_RED = Color.parseColor("#FF9E22")
        private val GLITCH_CYAN = Color.parseColor("#22E6FF")
        private val PULSE_RED = Color.parseColor("#FF9E22")
    }

    private val bandPaint = Paint()
    private val flashPaint = Paint().apply { color = Color.BLACK }
    private val scanPaint = Paint().apply { color = Color.BLACK }
    private val edgePaint = Paint()

    private var topShader: Shader? = null
    private var bottomShader: Shader? = null
    private var leftShader: Shader? = null
    private var rightShader: Shader? = null
    private var edgeThicknessV = 0f
    private var edgeThicknessH = 0f

    private var glitchStart = 0L // 0 = not running
    private var speaking = false

    fun startGlitch() {
        glitchStart = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    fun setSpeaking(active: Boolean) {
        if (speaking == active) return
        speaking = active
        postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        edgeThicknessV = h * 0.11f
        edgeThicknessH = w * 0.11f
        topShader = LinearGradient(0f, 0f, 0f, edgeThicknessV, PULSE_RED, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        bottomShader = LinearGradient(0f, h.toFloat(), 0f, h - edgeThicknessV, PULSE_RED, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        leftShader = LinearGradient(0f, 0f, edgeThicknessH, 0f, PULSE_RED, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        rightShader = LinearGradient(w.toFloat(), 0f, w - edgeThicknessH, 0f, PULSE_RED, Color.TRANSPARENT, Shader.TileMode.CLAMP)
    }

    // ── Drawing ───────────────────────────────────────────────────────────────

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        var animating = false

        if (glitchStart != 0L) {
            val t = (now - glitchStart).toFloat()
            if (t >= GLITCH_MS) {
                glitchStart = 0L
            } else {
                animating = true
                drawGlitch(canvas, t)
            }
        }

        if (speaking) {
            animating = true
            drawSpeakingPulse(canvas, now)
        }

        if (animating) {
            // Glitch is brief, keep it buttery (vsync). The speaking pulse is a slow breathe,
            // so throttle it to ~25fps — redrawing a fullscreen translucent overlay at 60fps
            // while the neural TTS is already pegging the CPU was a real lag source.
            if (glitchStart != 0L) postInvalidateOnAnimation()
            else postInvalidateDelayed(40)
        } else {
            post { if (glitchStart == 0L && !speaking) onIdle() }
        }
    }

    private fun drawGlitch(canvas: Canvas, t: Float) {
        val w = width.toFloat()
        val h = height.toFloat()
        val progress = t / GLITCH_MS
        // Overall envelope: punchy at the start, fading to nothing by the end.
        val envelope = (1f - progress)
        // Re-seed per ~45 ms "frame step" so bands jump in discrete jerks, not smoothly.
        val step = (t / 45f).toInt()
        val rnd = Random(step * 2654435761L.toInt())

        // Dark flash strobing 2–3 times across the burst.
        val flash = (0.5f + 0.5f * sin((progress * 3f) * PI.toFloat() * 2f)) * envelope
        flashPaint.alpha = (150 * flash).toInt().coerceIn(0, 255)
        canvas.drawRect(0f, 0f, w, h, flashPaint)

        // Torn RGB-split bands.
        val bandCount = 9
        repeat(bandCount) {
            val by = rnd.nextFloat() * h
            val bh = (6f + rnd.nextFloat() * 46f)
            val shift = (rnd.nextFloat() - 0.5f) * w * 0.5f
            val useRed = rnd.nextBoolean()
            bandPaint.color = if (useRed) GLITCH_RED else GLITCH_CYAN
            bandPaint.alpha = ((90 + rnd.nextInt(120)) * envelope).toInt().coerceIn(0, 255)
            canvas.drawRect(shift, by, w + shift, by + bh, bandPaint)
        }

        // A few bright white slivers for the "signal tear" pop.
        bandPaint.color = Color.WHITE
        repeat(2) {
            val by = rnd.nextFloat() * h
            bandPaint.alpha = ((60 + rnd.nextInt(120)) * envelope).toInt().coerceIn(0, 255)
            canvas.drawRect(0f, by, w, by + (2f + rnd.nextFloat() * 5f), bandPaint)
        }

        // Faint scanlines for a CRT-glitch texture (cheap: stride of 6px, low alpha).
        scanPaint.alpha = (28 * envelope).toInt().coerceIn(0, 255)
        var y = 0f
        while (y < h) {
            canvas.drawRect(0f, y, w, y + 1.5f, scanPaint)
            y += 6f
        }
    }

    private fun drawSpeakingPulse(canvas: Canvas, now: Long) {
        val phase = (now % 100_000L) / PULSE_PERIOD_MS * (2.0 * PI)
        val pulse = 0.5f + 0.5f * sin(phase).toFloat()
        edgePaint.alpha = (40 + 110 * pulse).toInt()

        val w = width.toFloat(); val h = height.toFloat()
        edgePaint.shader = topShader
        canvas.drawRect(0f, 0f, w, edgeThicknessV, edgePaint)
        edgePaint.shader = bottomShader
        canvas.drawRect(0f, h - edgeThicknessV, w, h, edgePaint)
        edgePaint.shader = leftShader
        canvas.drawRect(0f, 0f, edgeThicknessH, h, edgePaint)
        edgePaint.shader = rightShader
        canvas.drawRect(w - edgeThicknessH, 0f, w, h, edgePaint)
    }
}
