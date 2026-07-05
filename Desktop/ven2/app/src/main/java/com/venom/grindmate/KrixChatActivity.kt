package com.venom.grindmate

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.venom.grindmate.service.GrindForegroundService

/**
 * The KRIX typing screen. Deliberately a real (translucent) Activity rather than part of the
 * floating overlay: a normal Activity window reliably gets the soft keyboard, floats its content
 * above the keyboard (SOFT_INPUT_ADJUST_RESIZE), and gives staged Back for free (Back closes the
 * keyboard, Back again closes this screen). Overlay windows can't do any of that dependably.
 *
 * It shows KRIX's latest line, lets the user type, sends the text to [GrindForegroundService],
 * and live-updates as KRIX replies (the service broadcasts each spoken line). KRIX still speaks
 * out loud and the floating caption keeps updating underneath.
 */
class KrixChatActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CAPTION = "extra_caption"
    }

    private lateinit var caption: TextView
    private lateinit var input: EditText
    private lateinit var mic: View

    // Animated "thinking…" caption shown while KRIX fetches a reply.
    private val thinkingHandler = Handler(Looper.getMainLooper())
    private var thinkingBase = ""
    private var thinkingDots = 0
    private val thinkingRunnable = object : Runnable {
        override fun run() {
            thinkingDots = (thinkingDots + 1) % 4
            caption.text = thinkingBase + ".".repeat(thinkingDots)
            caption.visibility = View.VISIBLE
            thinkingHandler.postDelayed(this, 400L)
        }
    }

    private fun startThinking(kind: String) {
        thinkingBase = when (kind) {
            "web"  -> "Searching the web"
            "read" -> "Reading up"
            else   -> "Thinking"
        }
        thinkingDots = 0
        caption.text = thinkingBase
        caption.visibility = View.VISIBLE
        thinkingHandler.removeCallbacks(thinkingRunnable)
        thinkingHandler.postDelayed(thinkingRunnable, 400L)
    }

    private fun stopThinking() {
        thinkingHandler.removeCallbacks(thinkingRunnable)
    }

    /** Live-updates the on-screen line as KRIX speaks, and tints the mic while it's listening. */
    private val krixReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                GrindForegroundService.ACTION_KRIX_SAID -> {
                    stopThinking()  // real reply landed — stop the dots
                    intent.getStringExtra(GrindForegroundService.EXTRA_TEXT)?.let {
                        caption.text = it
                        caption.visibility = if (it.isBlank()) View.GONE else View.VISIBLE
                    }
                }
                GrindForegroundService.ACTION_KRIX_THINKING -> {
                    val active = intent.getBooleanExtra(GrindForegroundService.EXTRA_ACTIVE, false)
                    val kind = intent.getStringExtra(GrindForegroundService.EXTRA_TEXT) ?: "think"
                    if (active) startThinking(kind) else stopThinking()
                }
                GrindForegroundService.ACTION_KRIX_LISTENING ->
                    setMicListening(intent.getBooleanExtra(GrindForegroundService.EXTRA_ACTIVE, false))
            }
        }
    }

    private fun setMicListening(active: Boolean) {
        mic.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (active) R.color.venom_green else R.color.venom_red)
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Float the input above the keyboard and open it straight away. STATE_ALWAYS_VISIBLE (not
        // just STATE_VISIBLE) re-asserts the keyboard every time the window gains focus — important
        // because this is a TRANSLUCENT window launched from an overlay tap, a case where the
        // one-shot STATE_VISIBLE flag is routinely dropped and the IME never opens (the long-
        // standing "keyboard doesn't appear in the KRIX chat" bug). showKeyboard() below forces it
        // explicitly as well, for OEM IMEs that ignore the window flag on first focus.
        // ADJUST_NOTHING (not ADJUST_RESIZE): we move the panel ourselves via the ime() inset
        // below, so we don't want the system ALSO resizing/panning the window — that double-shift
        // is what threw the caption far off-screen. STATE_ALWAYS_VISIBLE still forces the keyboard.
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        )
        // Edge-to-edge so we own the inset handling: this is Google's recommended IME recipe.
        // We pad the bottom-anchored panel by the keyboard's height, so the caption + input box
        // ride exactly on top of the keyboard (and just above the nav bar when it's closed) instead
        // of being pinned to the screen bottom and hidden behind the keys.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_krix_chat)

        val root = findViewById<View>(R.id.chat_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            // Sit above the keyboard while it's up; above the nav bar while it's down.
            v.updatePadding(bottom = maxOf(ime, nav))
            insets
        }

        caption = findViewById(R.id.chat_caption)
        input = findViewById(R.id.chat_input)
        mic = findViewById(R.id.chat_mic)
        val send = findViewById<TextView>(R.id.chat_send)

        val initial = intent.getStringExtra(EXTRA_CAPTION).orEmpty()
        caption.text = initial
        caption.visibility = if (initial.isBlank()) View.GONE else View.VISIBLE

        send.setOnClickListener { sendMessage() }
        // Mic: drop the keyboard and tell the service to start listening.
        mic.setOnClickListener {
            WindowCompat.getInsetsController(window, input).hide(WindowInsetsCompat.Type.ime())
            try {
                startService(
                    Intent(this, GrindForegroundService::class.java)
                        .setAction(GrindForegroundService.ACTION_START_LISTENING)
                )
            } catch (_: Exception) {}
        }
        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEND ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) { sendMessage(); true } else false
        }

        // Tapping anywhere outside the input bar closes the text box (Back closes it too, for free).
        findViewById<android.view.View>(R.id.chat_root).setOnClickListener { finish() }

        showKeyboard()
    }

    /**
     * Re-asserting the IME whenever the window (re)gains focus is what actually fixes the
     * "keyboard never appears" bug: on a translucent activity launched from an overlay tap, the
     * window often isn't focused yet at onCreate time, so a single requestFocus() there is a no-op.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) showKeyboard()
    }

    /** Forces the soft keyboard up, belt-and-suspenders across Android versions / OEM IMEs. */
    private fun showKeyboard() {
        input.requestFocus()
        // Modern insets controller — the reliable path on API 30+.
        WindowCompat.getInsetsController(window, input).show(WindowInsetsCompat.Type.ime())
        // Fallback for IMEs/OEMs that ignore the controller request on first focus. Posted so the
        // input has a live window/InputConnection by the time we ask.
        input.post {
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(GrindForegroundService.ACTION_KRIX_SAID).apply {
            addAction(GrindForegroundService.ACTION_KRIX_LISTENING)
            addAction(GrindForegroundService.ACTION_KRIX_THINKING)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(krixReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(krixReceiver, filter)
        }
        // Tell a temporary bubble to stay up while this text box is open.
        sendBroadcast(Intent(GrindForegroundService.ACTION_CHAT_OPENED).setPackage(packageName))
    }

    override fun onPause() {
        super.onPause()
        stopThinking()
        try { unregisterReceiver(krixReceiver) } catch (_: IllegalArgumentException) {}
        sendBroadcast(Intent(GrindForegroundService.ACTION_CHAT_CLOSED).setPackage(packageName))
    }

    /**
     * Leaving the chat by ANY route — Back, Home, Recents, or tapping outside the bar — ends the
     * conversation. We tell the service to stop talking and reset, so KRIX's voice and the bubble's
     * mood/size return to normal immediately, instead of the audio and emote lingering until the
     * current line finishes.
     */
    override fun onStop() {
        super.onStop()
        sendBroadcast(Intent(GrindForegroundService.ACTION_STOP_CONVERSATION).setPackage(packageName))
    }

    private fun sendMessage() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.text.clear()
        try {
            startService(
                Intent(this, GrindForegroundService::class.java)
                    .setAction(GrindForegroundService.ACTION_TYPED_MESSAGE)
                    .putExtra(GrindForegroundService.EXTRA_TEXT, text)
            )
        } catch (_: Exception) {}
        // Keep the screen open so the user sees KRIX's reply land; they Back out when done.
    }
}
