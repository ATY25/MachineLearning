package com.venom.grindmate.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * A small themed "thinking" badge that floats above KRIX while it fetches a reply — drawn in the
 * KRIX amber palette (no emoji). Three looks:
 *   - WEB:   a spinning wireframe globe (searching the web)
 *   - READ:  an open book with a fluttering page (reading up)
 *   - THINK: three sequentially-pulsing dots (thinking)
 *
 * Drawn in a 100×100 design space and scaled to fit, so it stays crisp at any size.
 */
class ThinkingBadge(context: Context) : View(context) {

    enum class Kind { WEB, READ, THINK }

    private var kind = Kind.THINK
    private var phase = 0f
    private var anim: ValueAnimator? = null

    private val amber = Color.parseColor("#FF9E22")
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = amber
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = amber
    }
    private val oval = RectF()
    private val pageL = Path()
    private val pageR = Path()

    /** Starts looping the given look. Safe to call repeatedly. */
    fun start(k: Kind) {
        kind = k
        anim?.cancel()
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = when (k) { Kind.WEB -> 1500L; Kind.READ -> 1400L; Kind.THINK -> 1100L }
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    fun stop() {
        anim?.cancel()
        anim = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stop()
    }

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        if (s <= 0f) return
        val k = s / 100f
        canvas.save()
        canvas.translate((width - s) / 2f, (height - s) / 2f)
        canvas.scale(k, k)
        when (kind) {
            Kind.WEB -> drawGlobe(canvas)
            Kind.READ -> drawBook(canvas)
            Kind.THINK -> drawDots(canvas)
        }
        canvas.restore()
    }

    private fun drawGlobe(canvas: Canvas) {
        val cx = 50f; val cy = 50f; val rad = 34f
        canvas.drawCircle(cx, cy, rad, line)
        // Equator (a flat ellipse).
        oval.set(cx - rad, cy - rad * 0.32f, cx + rad, cy + rad * 0.32f)
        canvas.drawOval(oval, line)
        // Spinning meridian: its horizontal radius sweeps with the phase, reading as rotation.
        val mr = abs(cos(phase * 2.0 * Math.PI).toFloat()) * rad
        oval.set(cx - mr, cy - rad, cx + mr, cy + rad)
        canvas.drawOval(oval, line)
    }

    private fun drawBook(canvas: Canvas) {
        val flutter = sin(phase * 2.0 * Math.PI).toFloat() * 5f
        pageL.reset()
        pageL.moveTo(50f, 28f); pageL.lineTo(20f, 34f); pageL.lineTo(20f, 70f); pageL.lineTo(50f, 64f); pageL.close()
        pageR.reset()
        pageR.moveTo(50f, 28f); pageR.lineTo(80f, 34f + flutter); pageR.lineTo(80f, 70f + flutter); pageR.lineTo(50f, 64f); pageR.close()
        canvas.drawPath(pageL, line)
        canvas.drawPath(pageR, line)
        canvas.drawLine(50f, 28f, 50f, 64f, line) // spine
    }

    private fun drawDots(canvas: Canvas) {
        for (i in 0..2) {
            val cx = 26f + i * 24f
            val t = sin(phase * 2.0 * Math.PI + i * 0.7).toFloat() // staggered pulse
            val r = (9f + t * 3.5f).coerceAtLeast(3f)
            fill.alpha = (150 + t * 105).toInt().coerceIn(60, 255)
            canvas.drawCircle(cx, 50f, r, fill)
        }
        fill.alpha = 255
    }
}
