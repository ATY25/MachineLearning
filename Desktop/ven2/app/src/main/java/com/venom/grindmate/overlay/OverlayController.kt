package com.venom.grindmate.overlay

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.venom.grindmate.KrixChatActivity
import com.venom.grindmate.R

/**
 * The "talk to KRIX" surface, reworked into a single Google-Assistant-style overlay:
 *
 *  • A full-screen, touchable scrim — tapping anywhere outside the dock dismisses KRIX.
 *  • A bottom dock holding an input pill (text box + mic button) and, above it, a caption bubble.
 *  • The caption is shown ONLY while KRIX is speaking and fades out when it finishes.
 *  • The mic button starts listening; the text box opens [KrixChatActivity] (a real activity that
 *    hosts the keyboard reliably) for typing.
 *
 * There is no floating face icon anymore — the mic lives in the bar.
 */
class OverlayController(private val context: Context) {

    companion object {
        // Full-screen, touchable (so the scrim can catch a tap-to-dismiss anywhere) but NOT
        // focusable — typing is handled by the chat activity, so the overlay never needs the IME
        // and so can never steal the keyboard from the app behind it.
        private const val SCRIM_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        /** Small grace after KRIX stops speaking before the caption fades, to avoid flicker. */
        private const val CAPTION_HIDE_GRACE_MS = 300L
    }

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var rootView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var shown = false

    private var captionView: TextView? = null
    private var micView: View? = null
    private var inputView: TextView? = null

    private var captionEnabled = true
    private var chatForeground = false
    private var hideCaptionRunnable: Runnable? = null

    fun isShowing(): Boolean = shown

    /**
     * Shows the assistant bar.
     * @param captionEnabled whether to surface KRIX's spoken text as a caption bubble.
     * @param onMicTapped    invoked when the mic button is tapped (start listening).
     * @param onDismiss      invoked when the user taps the scrim to dismiss KRIX.
     */
    fun show(
        captionEnabled: Boolean,
        onMicTapped: () -> Unit,
        onDismiss: () -> Unit
    ) {
        if (shown) return
        this.captionEnabled = captionEnabled
        chatForeground = false

        val view = LayoutInflater.from(context)
            .inflate(R.layout.overlay_assistant, null, false) as FrameLayout
        captionView = view.findViewById(R.id.assistant_caption)
        micView = view.findViewById(R.id.assistant_mic)
        inputView = view.findViewById(R.id.assistant_input)

        // Tap the scrim (anywhere outside the dock) → dismiss.
        view.setOnClickListener { onDismiss() }
        micView?.setOnClickListener { onMicTapped() }
        inputView?.setOnClickListener { launchChat() }

        // Keep the dock clear of the navigation bar.
        val dock = view.findViewById<View>(R.id.assistant_dock)
        val basePadBottom = dock.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(dock) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.updatePadding(bottom = basePadBottom + nav)
            insets
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            SCRIM_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = context.getString(R.string.overlay_window_title)
        }

        windowManager.addView(view, params)
        rootView = view
        this.params = params
        shown = true
        ViewCompat.requestApplyInsets(view)
    }

    /** Opens the real typing screen (which hosts the keyboard) seeded with the latest caption. */
    private fun launchChat() {
        val current = captionView?.text?.toString().orEmpty()
        try {
            context.startActivity(
                Intent(context, KrixChatActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(KrixChatActivity.EXTRA_CAPTION, current)
            )
        } catch (_: Exception) {}
    }

    // ── Caption (shown only while KRIX speaks) ─────────────────────────────────

    /** Sets the caption text and shows it (KRIX produced a new line). */
    fun updateCaption(text: String) {
        if (!captionEnabled) return
        cancelCaptionHide()
        val c = captionView ?: return
        c.text = text
        if (!chatForeground) c.visibility = View.VISIBLE
    }

    /** KRIX started speaking — make sure the caption is visible. */
    fun showCaption() {
        if (!captionEnabled) return
        cancelCaptionHide()
        if (!chatForeground) captionView?.visibility = View.VISIBLE
    }

    /** KRIX finished speaking — fade the caption out after a short grace. */
    fun hideCaptionSoon() {
        cancelCaptionHide()
        val r = Runnable {
            hideCaptionRunnable = null
            captionView?.visibility = View.GONE
        }
        hideCaptionRunnable = r
        handler.postDelayed(r, CAPTION_HIDE_GRACE_MS)
    }

    private fun cancelCaptionHide() {
        hideCaptionRunnable?.let { handler.removeCallbacks(it) }
        hideCaptionRunnable = null
    }

    // ── Mic state ───────────────────────────────────────────────────────────────

    /** Tints the mic button green while listening, amber when idle. */
    fun setListening(active: Boolean) {
        micView?.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(context, if (active) R.color.venom_green else R.color.venom_red)
        )
    }

    // ── Chat-screen coordination ──────────────────────────────────────────────

    /**
     * While the full-screen chat (typing) screen is on top, hide the whole bar — the chat screen
     * has its own input + caption. Restored when the chat screen leaves.
     */
    fun setChatForeground(foreground: Boolean) {
        chatForeground = foreground
        val v = rootView ?: return
        v.visibility = if (foreground) View.GONE else View.VISIBLE
        // Also make the (invisible) scrim non-touchable while the chat screen is up, so its taps
        // reach the chat activity below instead of being swallowed by this overlay.
        params?.let { p ->
            p.flags = if (foreground)
                SCRIM_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else SCRIM_FLAGS
            try { windowManager.updateViewLayout(v, p) } catch (_: Exception) {}
        }
    }

    fun hide() {
        cancelCaptionHide()
        val v = rootView ?: return
        try { windowManager.removeView(v) } catch (_: Exception) {}
        rootView = null
        params = null
        shown = false
        captionView = null
        micView = null
        inputView = null
    }

    private fun overlayType() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
}
