package com.venom.grindmate.onboarding

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * A full-screen overlay that paints a dark scrim over the whole screen and "punches" a
 * transparent rounded-rect hole over the element being highlighted, so the real UI shows
 * through. The caption card is a normal child view drawn on top of the scrim.
 *
 * Uses a software layer because PorterDuff.CLEAR (the hole) needs an offscreen buffer.
 */
class SpotlightFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : FrameLayout(context, attrs, defStyle) {

    private val density = resources.displayMetrics.density
    private val cornerRadius = 14f * density

    private val scrimPaint = Paint().apply { color = 0xE6000000.toInt() } // ~90% black
    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = Color.parseColor("#FF9E22")
    }

    private var hole: RectF? = null

    init {
        setWillNotDraw(false)
        // CLEAR xfermode requires a software layer to reliably cut the hole.
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        // Block all touches behind the overlay; the caption buttons handle interaction.
        isClickable = true
        isFocusable = true
    }

    /** Sets the highlighted rect (already in this view's coordinate space), or null for none. */
    fun setHole(rect: RectF?) {
        hole = rect
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        // Scrim + hole first (background), then children (the caption card) on top.
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        hole?.let {
            canvas.drawRoundRect(it, cornerRadius, cornerRadius, clearPaint)
            canvas.drawRoundRect(it, cornerRadius, cornerRadius, ringPaint)
        }
        super.dispatchDraw(canvas)
    }
}
