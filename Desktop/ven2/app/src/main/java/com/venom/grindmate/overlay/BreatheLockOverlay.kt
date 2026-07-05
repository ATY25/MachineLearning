package com.venom.grindmate.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.CountDownTimer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The intervention's first beat: a full-screen "breathe" lock.
 *
 *  1. A dark scrim with KRIX's face and a breathing ring runs a short forced countdown
 *     (no choice yet — just a pause to break the autopilot scroll).
 *  2. When the countdown ends, KRIX offers two choices: CLOSE the app, or ask for a few
 *     MORE minutes (a temporary, diminishing extension granted by the caller).
 *
 * Built entirely in code (no XML, no Material theme) so it can be shown from a Service using the
 * application context without inflation/theming surprises. While the countdown runs, touching
 * anywhere makes KRIX's eyes follow the finger (a small bit of fun); once the buttons appear the
 * catcher is removed so the buttons receive taps.
 */
class BreatheLockOverlay(private val context: Context) {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var root: View? = null
    private var shown = false
    private var countdown: CountDownTimer? = null
    private var ringAnim: ValueAnimator? = null

    fun isShowing(): Boolean = shown

    private val amber = Color.parseColor("#FF9E22")
    private val green = Color.parseColor("#3DDC84")
    private val red = Color.parseColor("#FF5A4D")
    private val white = Color.parseColor("#F2F2F2")

    /**
     * Shows the breathe lock.
     *
     * @param appLabel    name of the app being intervened on (for the Close button).
     * @param breatheSeconds length of the forced pause.
     * @param canExtend   whether to offer the "more minutes" button.
     * @param extendMinutes minutes the next extension would grant (for the button label).
     * @param eyeFollow   whether KRIX's eyes track the finger during the countdown.
     * @param breatheLine the line shown during the breathe phase.
     * @param choiceLine  the line shown alongside the Close/Extend buttons.
     * @param onClose     invoked when the user chooses to close (overlay already dismissed).
     * @param onExtend    invoked when the user asks for more time (overlay already dismissed).
     */
    fun show(
        appLabel: String,
        breatheSeconds: Int,
        canExtend: Boolean,
        extendMinutes: Int,
        eyeFollow: Boolean,
        breatheLine: String,
        choiceLine: String,
        onClose: () -> Unit,
        onExtend: () -> Unit
    ): Boolean {
        if (shown) return true
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val container = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#E60A0A0A")) // ~90% black scrim
        }

        // Centre column: ring+face, countdown number, line, and (later) the buttons.
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER }
        }

        // Ring + face stacked.
        val faceSize = dp(150)
        val ringSize = dp(210)
        val faceStack = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ringSize, ringSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        val ring = RingView(context).apply {
            layoutParams = FrameLayout.LayoutParams(ringSize, ringSize, Gravity.CENTER)
        }
        val face = KrixFaceView(context).apply {
            followEnabled = eyeFollow
            layoutParams = FrameLayout.LayoutParams(faceSize, faceSize, Gravity.CENTER)
        }
        faceStack.addView(ring)
        faceStack.addView(face)

        val numberView = TextView(context).apply {
            setTextColor(amber)
            textSize = 40f
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, 0)
        }
        val lineView = TextView(context).apply {
            setTextColor(white)
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(dp(36), dp(14), dp(36), 0)
            text = breatheLine
        }
        val buttonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(24), dp(28), dp(24), 0)
        }

        fun pill(label: String, fill: Int, textColor: Int, onTap: () -> Unit): TextView =
            TextView(context).apply {
                text = label
                setTextColor(textColor)
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(dp(22), dp(14), dp(22), dp(14))
                background = GradientDrawable().apply {
                    cornerRadius = dp(28).toFloat()
                    setColor(fill)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8); marginEnd = dp(8) }
                setOnClickListener { onTap() }
            }

        val closeBtn = pill("Close $appLabel", red, white) {
            dismiss(); onClose()
        }
        buttonRow.addView(closeBtn)
        if (canExtend && extendMinutes > 0) {
            val extendBtn = pill("+$extendMinutes more min", amber, Color.parseColor("#1A0F00")) {
                dismiss(); onExtend()
            }
            buttonRow.addView(extendBtn)
        }

        column.addView(faceStack)
        column.addView(numberView)
        column.addView(lineView)
        column.addView(buttonRow)
        container.addView(column)

        // Touch catcher (countdown phase only) — drives KRIX's eye-follow anywhere on screen.
        val catcher = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        if (eyeFollow) {
            val faceLoc = IntArray(2)
            catcher.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN,
                    android.view.MotionEvent.ACTION_MOVE -> {
                        face.getLocationOnScreen(faceLoc)
                        face.lookAt(ev.rawX - faceLoc[0], ev.rawY - faceLoc[1])
                    }
                    else -> face.stopLooking()
                }
                true
            }
        }
        container.addView(catcher)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            // Touchable + on top, but never grabs the keyboard.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        try {
            windowManager.addView(container, params)
        } catch (_: Exception) {
            return false // overlay permission missing / window add failed — caller falls back
        }
        root = container
        shown = true

        // Breathing ring animation (in→out) over the countdown.
        ringAnim = ValueAnimator.ofFloat(0.62f, 1f).apply {
            duration = 2200
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { ring.setScaleFraction(it.animatedValue as Float) }
            start()
        }

        // Countdown, then reveal the choice.
        countdown = object : CountDownTimer(breatheSeconds * 1000L, 250L) {
            override fun onTick(msLeft: Long) {
                numberView.text = ((msLeft / 1000L) + 1).coerceAtLeast(1).toString()
            }
            override fun onFinish() {
                numberView.visibility = View.GONE
                lineView.text = choiceLine
                buttonRow.visibility = View.VISIBLE
                // Stop intercepting touches so the buttons (and direct face touches) work.
                catcher.visibility = View.GONE
                face.stopLooking()
            }
        }.start()
        return true
    }

    /** Removes the overlay and cancels its animations. Safe to call multiple times. */
    fun dismiss() {
        countdown?.cancel(); countdown = null
        ringAnim?.cancel(); ringAnim = null
        val v = root ?: return
        try { windowManager.removeView(v) } catch (_: Exception) {}
        root = null
        shown = false
    }

    private fun overlayType() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    /** A simple stroked amber ring that scales with the breath. */
    private class RingView(context: Context) : View(context) {
        private var frac = 0.8f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#FF9E22")
            strokeWidth = 6f
        }
        fun setScaleFraction(f: Float) {
            frac = f
            paint.alpha = (90 + 120 * f).toInt().coerceIn(0, 255)
            invalidate()
        }
        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = (minOf(width, height) / 2f - paint.strokeWidth) * frac
            canvas.drawCircle(cx, cy, r, paint)
        }
    }
}
