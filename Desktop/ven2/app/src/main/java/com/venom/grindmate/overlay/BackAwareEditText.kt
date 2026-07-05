package com.venom.grindmate.overlay

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import androidx.appcompat.widget.AppCompatEditText

/**
 * An EditText that reports the BACK key press BEFORE the IME consumes it.
 *
 * Problem this solves: inside a focusable overlay window the system IME eats the BACK press
 * to hide the keyboard but never tells the app, so KRIX's panel stayed focusable — the
 * keyboard felt "stuck on KRIX" (couldn't be dismissed with Back, and kept stealing input
 * from every other app). [onKeyPreIme] runs before the IME, so we can hand focus back and
 * dismiss the keyboard ourselves on every Android version (this isn't dependent on the
 * newer WindowInsets IME APIs).
 */
class BackAwareEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatEditText(context, attrs) {

    /** Invoked when BACK is pressed while this field holds IME focus. */
    var onImeBack: (() -> Unit)? = null

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            // Act on UP, but consume BOTH down and up: if we let the DOWN through, the system
            // IME would auto-hide the keyboard before our UP handler runs, so we'd lose track of
            // which staged-BACK step we're on (close keyboard vs. dismiss the panel).
            if (event.action == KeyEvent.ACTION_UP) onImeBack?.invoke()
            return true
        }
        return super.onKeyPreIme(keyCode, event)
    }
}
