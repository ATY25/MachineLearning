package com.venom.grindmate.onboarding

import android.app.Activity
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.venom.grindmate.R

/**
 * A first-run guided tour. For each step it switches to the relevant section, scrolls the
 * target into view, highlights it with a spotlight hole, and shows a caption card with
 * Skip / Back / Next. Robust by design: if a target can't be measured the step still shows
 * its caption (just without a highlight), so the tour never gets stuck.
 */
class OnboardingTour(
    private val activity: Activity,
    private val steps: List<TourStep>,
    private val navigate: (Int) -> Unit,
    private val onFinished: () -> Unit
) {

    /** @param target returns the view to highlight for this step, or null for a centered card. */
    data class TourStep(
        val sectionId: Int,
        val target: () -> View?,
        val title: String,
        val body: String
    )

    private var index = 0
    private var overlay: SpotlightFrameLayout? = null
    private var card: View? = null
    private val handler = Handler(Looper.getMainLooper())
    // The view currently being highlighted. Re-measured on every layout pass (see layoutListener)
    // so the spotlight tracks it through scrolls, inset changes, and section transitions.
    private var currentTarget: View? = null
    private var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    fun start() {
        if (overlay != null || steps.isEmpty()) return
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val view = LayoutInflater.from(activity)
            .inflate(R.layout.tutorial_overlay, content, false) as SpotlightFrameLayout
        content.addView(view)
        overlay = view
        card = view.findViewById(R.id.tutorial_card)

        // The overlay sits in the edge-to-edge content frame, so without this the caption card
        // (top- or bottom-gravity) slid under the status bar / gesture nav bar. Pad the overlay
        // by the system-bar + IME insets so the card always stays fully on-screen. The scrim and
        // the spotlight hole use absolute coordinates, so padding doesn't disturb them.
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(view)

        // Keep the highlight glued to its target across any layout change (scroll, inset apply).
        layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
            currentTarget?.let { if (it.isShown) applyHole(it) }
        }
        view.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)

        view.findViewById<MaterialButton>(R.id.tutorial_skip).setOnClickListener { finish() }
        view.findViewById<MaterialButton>(R.id.tutorial_back).setOnClickListener {
            if (index > 0) { index--; showStep() }
        }
        view.findViewById<MaterialButton>(R.id.tutorial_next).setOnClickListener {
            if (index < steps.lastIndex) { index++; showStep() } else finish()
        }

        index = 0
        showStep()
    }

    /** Tear down without marking complete — call from Activity.onDestroy. */
    fun dismiss() {
        handler.removeCallbacksAndMessages(null)
        layoutListener?.let { l ->
            overlay?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(l)
        }
        layoutListener = null
        currentTarget = null
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        overlay = null
        card = null
    }

    private fun showStep() {
        val ov = overlay ?: return
        val step = steps[index]
        navigate(step.sectionId)

        ov.findViewById<TextView>(R.id.tutorial_counter).text =
            "STEP ${index + 1} / ${steps.size}"
        ov.findViewById<TextView>(R.id.tutorial_title).text = step.title
        ov.findViewById<TextView>(R.id.tutorial_body).text = step.body
        ov.findViewById<MaterialButton>(R.id.tutorial_back).visibility =
            if (index == 0) View.GONE else View.VISIBLE
        ov.findViewById<MaterialButton>(R.id.tutorial_next).text =
            activity.getString(if (index == steps.lastIndex) R.string.tutorial_done else R.string.tutorial_next)

        currentTarget = null
        ov.setHole(null) // clear while the section transitions

        // Let the section become visible + lay out, scroll the target on-screen, then measure.
        // The global-layout listener keeps re-applying the hole after this, so even if the scroll
        // settles late the highlight ends up exactly on the target.
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({
            val target = step.target()
            if (target != null && target.isShown) {
                currentTarget = target
                target.requestRectangleOnScreen(Rect(0, 0, target.width, target.height), true)
                handler.postDelayed({ applyHole(target) }, 180)
            } else {
                currentTarget = null
                ov.setHole(null)
                positionCard(null)
            }
        }, 90)
    }

    private fun applyHole(target: View) {
        val ov = overlay ?: return
        if (!target.isShown) { ov.setHole(null); positionCard(null); return }
        val t = IntArray(2); target.getLocationInWindow(t)
        val o = IntArray(2); ov.getLocationInWindow(o)
        val pad = 8f * activity.resources.displayMetrics.density
        val rect = RectF(
            (t[0] - o[0]) - pad,
            (t[1] - o[1]) - pad,
            (t[0] - o[0]) + target.width + pad,
            (t[1] - o[1]) + target.height + pad
        )
        ov.setHole(rect)
        positionCard(rect)
    }

    /** Keep the caption card from covering the highlight: top if the hole is low, else bottom. */
    private fun positionCard(hole: RectF?) {
        val c = card ?: return
        val ov = overlay ?: return
        val lp = c.layoutParams as? FrameLayout.LayoutParams ?: return
        val desired = if (hole != null && hole.centerY() > ov.height / 2f) Gravity.TOP else Gravity.BOTTOM
        // Only re-assign when it actually changes — otherwise requestLayout() from the global
        // layout listener would feed back into itself every frame.
        if (lp.gravity != desired) {
            lp.gravity = desired
            c.layoutParams = lp
        }
    }

    private fun finish() {
        dismiss()
        onFinished()
    }
}
