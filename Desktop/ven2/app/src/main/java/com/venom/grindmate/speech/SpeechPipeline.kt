package com.venom.grindmate.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.venom.grindmate.BuildConfig
import com.venom.grindmate.R
import com.venom.grindmate.ai.LockInGenerative
import com.venom.grindmate.memory.LockInMemory
import java.util.Locale
import java.util.UUID

/**
 * Voice pipeline: TTS (on-device sherpa-onnx primary, Android TTS fallback),
 * speech recognition, and Groq AI replies.
 *
 *  - Synthesis is fully offline: no network, no API keys, near-zero latency.
 *  - onLockInIconTapped() STOPS current speech then starts listening.
 *  - typeMessage() lets users submit typed text; KRIX still responds with voice.
 *  - Listener.onCaption() fires with spoken text so the overlay can show captions.
 *  - [REMIND|...] / [FACT|...] / [FORGET|...] tags manage reminders and memory.
 */
class SpeechPipeline(
    private val context: Context,
    private val mainHandler: Handler = Handler(Looper.getMainLooper())
) {
    companion object {
        private const val TAG = "LockInSpeech"
        /**
         * Safety net: if a speak/generate cycle never reports completion (a dropped TTS callback,
         * a wedged native engine, a lost network reply), the busy lock would otherwise stay set
         * forever and KRIX would go permanently silent until the app restarts, the root of the
         * "voice sometimes just stops working" reports. The watchdog force-releases the lock after
         * this long. It's generous so it never clips a legitimately long reply; it only fires when
         * something genuinely got stuck.
         */
        private const val BUSY_WATCHDOG_MS = 90_000L
    }

    interface Listener {
        fun onListeningChanged(active: Boolean)
        fun onError(message: String)
        /** Called with the text KRIX is about to speak, use for captions. Default is no-op. */
        fun onCaption(text: String) = Unit
        /** Fires when KRIX starts/stops actually speaking, drives screen effects. */
        fun onSpeakingChanged(active: Boolean) = Unit
        /** KRIX is fetching/generating a reply. [kind] is "web" (searching) or "think". */
        fun onThinking(active: Boolean, kind: String) = Unit
        /** Emotional tone of what KRIX is about to say, for the face: "neutral", "listening",
         *  "happy", "tough", "soft", "surprised". Default is no-op. */
        fun onMood(mood: String) = Unit
    }

    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private val lockInGen = LockInGenerative(BuildConfig.GROQ_API_KEY)
    private val memory = LockInMemory(context.applicationContext)
    // Real device usage stats, so KRIX can reference actual numbers ("you're 30m off your best day").
    private val stats = com.venom.grindmate.monitor.StatsRepository(context.applicationContext, memory)

    // On-device neural TTS (sherpa-onnx + Piper), primary. Android TTS is the fallback.
    // Use the PROCESS-WIDE shared engine (pre-warmed at app start) so a summon doesn't pay the
    // model cold-start; that cold-start was the gap where the caption showed but the voice lagged.
    private val sherpaTts = SherpaTtsClient.shared(context.applicationContext)

    private var listener: Listener? = null
    private var ttsReady = false
    // Whether the on-device sherpa engine (the PRIMARY voice) has finished loading. The pipeline
    // is usable the moment EITHER engine is ready, see [engineReady]. Previously every entry
    // point gated solely on the system-TTS [ttsReady], so a cold summon from the widget left the
    // overlay completely dead until the *fallback* engine initialised (and forever dead on
    // devices with no usable system TTS engine, even though sherpa worked fine).
    @Volatile private var sherpaReady = false
    // An opening line asked for before any engine was ready. Spoken as soon as one comes up,
    // instead of being silently dropped (the old behaviour on cold start).
    @Volatile private var pendingOpenLine: String? = null
    // A typed message submitted before any engine was ready. Answered as soon as one comes up,
    // instead of being silently dropped (the old behaviour: requestGenerativeReply just bailed).
    @Volatile private var pendingUserMessage: String? = null
    private var pipelineBusy = false
    // Pending watchdog post that will force-release pipelineBusy if completion never arrives.
    private var busyWatchdog: Runnable? = null
    private var cachedVoice: Voice? = null
    // Guards against re-running the voice-list walk when engine.voices returned null last time.
    private var voiceLookupAttempted = false

    /** True once a usable TTS engine exists (on-device primary OR system fallback). */
    private fun engineReady(): Boolean = sherpaReady || ttsReady

    /**
     * Marks the pipeline busy for a speak/generate cycle and arms the watchdog. Must be paired
     * with [endBusy] on every completion/error path. Call on the main thread.
     */
    private fun beginBusy() {
        pipelineBusy = true
        busyWatchdog?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (pipelineBusy) {
                Log.w(TAG, "Busy watchdog fired, force-releasing a stuck speech lock")
                sherpaTts.stop()
                try { tts?.stop() } catch (_: Exception) {}
                pipelineBusy = false
                listener?.onSpeakingChanged(false)
            }
            busyWatchdog = null
        }
        busyWatchdog = r
        mainHandler.postDelayed(r, BUSY_WATCHDOG_MS)
    }

    /** Releases the busy lock and disarms the watchdog. Call on the main thread. */
    private fun endBusy() {
        pipelineBusy = false
        busyWatchdog?.let { mainHandler.removeCallbacks(it) }
        busyWatchdog = null
    }

    // ── Public API ────────────────────────────────────────────────────────────

    fun setListener(l: Listener?) {
        listener = l
    }

    fun initialize(onReady: () -> Unit) {
        Log.d(TAG, "initialize() primaryTts=SherpaOnnx (on-device)")
        // Load the on-device model in the background so the first reply is instant.
        // (First-ever run also copies the model out of assets, takes a few seconds.)
        sherpaTts.initializeAsync { ok ->
            Log.d(TAG, "SherpaTts ready=$ok")
            sherpaReady = ok
            if (!ok) listener?.onError("On-device TTS failed to load, using system voice")
            // If a summon/typed message arrived before any engine was up, handle it now.
            mainHandler.post { flushPendingOpenLine(); flushPendingUserMessage() }
        }
        mainHandler.post {
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) applyLockInVoiceProfile(tts)
                mainHandler.post {
                    onReady()
                    flushPendingOpenLine()
                    flushPendingUserMessage()
                }
            }
        }
    }

    /**
     * Speaks a queued opening line once an engine is ready. No-op if nothing is queued, no
     * engine is up yet, or the pipeline is already busy speaking something.
     */
    private fun flushPendingOpenLine() {
        val line = pendingOpenLine ?: return
        if (!engineReady() || pipelineBusy) return
        pendingOpenLine = null
        beginBusy()
        listener?.onCaption(line)
        // After the opener finishes, pick up any message the user typed while we were still loading.
        speakLockInInternal(line) { endBusy(); flushPendingUserMessage() }
    }

    /** Answers a typed message that was queued while no engine was ready yet. */
    private fun flushPendingUserMessage() {
        val msg = pendingUserMessage ?: return
        if (!engineReady() || pipelineBusy) return
        pendingUserMessage = null
        requestGenerativeReply(msg)
    }

    fun shutdown() {
        mainHandler.post {
            try { speechRecognizer?.destroy() } catch (_: Exception) {}
            speechRecognizer = null
            tts?.stop(); tts?.shutdown(); tts = null
            // Only stop playback, do NOT release the shared engine, so the next summon stays warm.
            sherpaTts.stop()
            ttsReady = false
            sherpaReady = false
            pendingOpenLine = null
            pendingUserMessage = null
            endBusy()
            // Drop the listener: it references the service; avoids holding it past shutdown.
            listener = null
        }
    }

    /** Speaks the opening intervention line. Does NOT open mic, waits for icon tap. */
    fun beginIntervention(openLine: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, "beginIntervention() line=\"${preview(openLine)}\"")
        mainHandler.post {
            lockInGen.clearHistory()
            stopListeningInternal()
            if (!engineReady()) {
                // Cold start (e.g. widget "Talk" summon): an engine is still loading. Queue the
                // line so it speaks the instant one is ready, and show the caption now so the
                // overlay panel isn't blank/dead-looking in the meantime.
                pendingOpenLine = openLine
                listener?.onCaption(openLine)
                return@post
            }
            beginBusy()
            listener?.onCaption(openLine)
            speakLockInInternal(openLine) { endBusy() }
        }
    }

    /**
     * Icon tapped.
     * If KRIX is currently speaking, stop it and start listening immediately.
     * If idle, start listening.
     */
    fun onLockInIconTapped() {
        Log.d(TAG, "onLockInIconTapped() pipelineBusy=$pipelineBusy engineReady=${engineReady()}")
        mainHandler.post {
            // Stop current speech so the user can talk back right now
            if (pipelineBusy) {
                sherpaTts.stop()
                try { tts?.stop() } catch (_: Exception) {}
                stopListeningInternal()
                endBusy()
            }
            if (!engineReady()) return@post
            if (!SpeechRecognizer.isRecognitionAvailable(context.applicationContext)) {
                listener?.onError("Speech recognition unavailable")
                return@post
            }
            listenOnceForSpeech()
        }
    }

    /**
     * Typed message submitted from the overlay panel.
     * Stops any in-progress speech, then processes the text as if spoken.
     */
    fun typeMessage(text: String) {
        if (text.isBlank()) return
        if (BuildConfig.DEBUG) Log.d(TAG, "typeMessage() text=\"${preview(text)}\"")
        mainHandler.post {
            if (pipelineBusy) {
                sherpaTts.stop()
                try { tts?.stop() } catch (_: Exception) {}
                stopListeningInternal()
                endBusy()
            }
            if (!engineReady()) {
                // Cold start (engine still loading): queue instead of dropping, so the reply
                // lands the moment an engine is ready rather than vanishing.
                pendingUserMessage = text
                return@post
            }
            requestGenerativeReply(text)
        }
    }

    /**
     * Turns the mic off without disturbing anything else, used when the user taps the text box to
     * type instead of talk. Only releases the busy lock if we were actually listening (so it never
     * cuts off KRIX mid-sentence).
     */
    fun cancelListening() {
        mainHandler.post {
            val wasListening = speechRecognizer != null
            stopListeningInternal()
            if (wasListening) {
                listener?.onListeningChanged(false)
                endBusy()
            }
        }
    }

    fun stopConversation() {
        sherpaTts.stop()
        pendingOpenLine = null  // user dismissed KRIX, don't let a queued opener fire later
        pendingUserMessage = null
        mainHandler.post {
            stopListeningInternal()
            try { tts?.stop() } catch (_: Exception) {}
            endBusy()
            listener?.onListeningChanged(false)
            listener?.onSpeakingChanged(false)
        }
    }

    /**
     * Speaks an announcement (reminder fire) without clearing conversation history.
     * [onDelivered] is invoked only when the pipeline actually queues the speech: callers
     *   should ack/delete the reminder here, not before.
     * [onRejected] is invoked when the pipeline is busy or not yet ready: callers should
     *   release any in-flight tracking so the announcement retries on the next tick.
     */
    fun speakAnnouncement(
        text: String,
        onDelivered: (() -> Unit)? = null,
        onRejected: (() -> Unit)? = null
    ) {
        mainHandler.post {
            if (!engineReady() || pipelineBusy) {
                onRejected?.invoke()
                return@post
            }
            beginBusy()
            listener?.onCaption(text)
            onDelivered?.invoke()
            speakLockInInternal(text) { endBusy() }
        }
    }

    // ── Private ───────────────────────────────────────────────────────────────

    private fun listenOnceForSpeech() {
        Log.d(TAG, "listenOnceForSpeech()")
        pipelineBusy = true
        stopListeningInternal()
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
        speechRecognizer = recognizer
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { listener?.onListeningChanged(true) }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { listener?.onListeningChanged(false) }
            override fun onError(error: Int) {
                Log.w(TAG, "SpeechRecognizer error=$error")
                listener?.onListeningChanged(false)
                endBusy()
                if (error != SpeechRecognizer.ERROR_NO_MATCH &&
                    error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    listener?.onError("Speech error $error")
                }
            }
            override fun onResults(results: Bundle?) {
                val said = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty()
                stopListeningInternal()
                requestGenerativeReply(said)
            }
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer.startListening(intent)
    }

    private fun buildMemoryContext(): String {
        val parts = mutableListOf<String>()
        memory.profileSummary().takeIf { it.isNotBlank() }?.let { parts.add(it) }
        memory.factsSummary().takeIf { it.isNotBlank() }?.let { parts.add(it) }
        // Live device usage so KRIX is aware of today's numbers, the best-day record, and streak.
        runCatching { stats.promptSummary() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        return parts.joinToString("\n")
    }

    private fun requestGenerativeReply(userText: String) {
        if (!engineReady()) {
            endBusy()  // release any lock set by the caller (e.g. listenOnceForSpeech)
            return
        }
        // Arm the watchdog around the whole network-reply + speak cycle.
        beginBusy()
        // Avoid logging user speech/text content in release builds (privacy).
        if (BuildConfig.DEBUG) Log.d(TAG, "requestGenerativeReply() userText=\"${preview(userText)}\"")
        val memCtx = buildMemoryContext()

        // Two badges only (the old third "read" state was removed):
        //   web   = the question needs live data and will hit the web-search model
        //   think = everything else, KRIX is working on a reply
        var thinkKind = if (LockInGenerative.needsFreshInfo(userText)) "web" else "think"
        listener?.onThinking(true, thinkKind)

        lockInGen.generateReply(
            userText, memCtx, memory.userMotivationStyle,
            onLiveRetry = {
                // Base model said it needs live data: the pipeline is now genuinely searching,
                // so switch the badge to the globe mid-flight.
                mainHandler.post {
                    listener?.onThinking(false, thinkKind)
                    thinkKind = "web"
                    listener?.onThinking(true, thinkKind)
                }
            }
        ) { result ->
            mainHandler.post {
                val rawReply = result.fold(
                    onSuccess = { it },
                    onFailure = { e ->
                        Log.w(TAG, "Groq failure: ${e.message}")
                        when (e.message) {
                            "missing_api_key"  -> context.getString(R.string.lockin_error_no_api_key)
                            "invalid_api_key"  -> context.getString(R.string.lockin_error_invalid_api_key)
                            "api_forbidden"    -> context.getString(R.string.lockin_error_api_forbidden)
                            "quota_exceeded"   -> context.getString(R.string.lockin_error_quota)
                            "model_unavailable"-> context.getString(R.string.lockin_error_model)
                            "network_error"    -> context.getString(R.string.lockin_error_network)
                            else               -> context.getString(R.string.lockin_error_generation)
                        }
                    }
                )

                // ── Extract & strip [FORGET|...] tags (process BEFORE facts so an
                //    update like "[FORGET|old job][FACT|new job]" deletes then re-adds) ──
                var cleaned = rawReply
                LockInGenerative.FORGET_TAG_REGEX.findAll(rawReply).forEach { match ->
                    val query = match.groupValues[1].trim()
                    if (query.isNotBlank()) {
                        val removed = memory.removeFactsMatching(query)
                        if (BuildConfig.DEBUG) Log.d(TAG, "Forgot $removed fact(s) matching: \"$query\"")
                    }
                    cleaned = cleaned.replace(match.value, "")
                }

                // ── Extract & strip [FACT|...] tags ───────────────────────────
                LockInGenerative.FACT_TAG_REGEX.findAll(cleaned).forEach { match ->
                    val fact = match.groupValues[1].trim()
                    if (fact.isNotBlank()) {
                        memory.addFact(fact)
                        if (BuildConfig.DEBUG) Log.d(TAG, "Saved fact: \"$fact\"")
                    }
                    cleaned = cleaned.replace(match.value, "")
                }

                // ── Extract & strip ALL [REMIND|...] tags (was: first only) ────
                // Sanity-guard: the tag's minutes value is the MODEL'S arithmetic, and models
                // sometimes mis-math it ("remind me in 10 minutes" with minutes=1, the early-firing
                // bug). When the user's own words contain exactly one explicit duration and the
                // reply has exactly one REMIND tag, the user's number wins.
                val remindMatches = LockInGenerative.REMIND_TAG_REGEX.findAll(cleaned).toList()
                val statedMinutes = if (remindMatches.size == 1) explicitMinutesIn(userText) else null
                remindMatches.forEach { match ->
                    val task = match.groupValues[1].trim()
                    // Clamp to >=1 min: a parse failure used to produce 0 and fire instantly
                    var minutes = (match.groupValues[2].toLongOrNull() ?: 1L).coerceAtLeast(1L)
                    if (statedMinutes != null && statedMinutes != minutes) {
                        Log.w(TAG, "Model tag said minutes=$minutes but user said $statedMinutes, trusting the user")
                        minutes = statedMinutes
                    }
                    if (task.isNotBlank()) {
                        memory.addReminder(task, System.currentTimeMillis() + minutes * 60_000L)
                        if (BuildConfig.DEBUG) Log.d(TAG, "Reminder set: \"$task\" in $minutes min")
                    }
                    cleaned = cleaned.replace(match.value, "")
                }

                // ── Extract & strip the [MOOD|x] tag, the model's own read of its tone ──
                var mood: String? = null
                LockInGenerative.MOOD_TAG_REGEX.find(cleaned)?.let { m ->
                    mood = normalizeMood(m.groupValues[1])
                    Log.d(TAG, "Mood tag: \"${m.groupValues[1]}\" -> $mood")
                }
                cleaned = cleaned.replace(LockInGenerative.MOOD_TAG_REGEX, "")
                // The model sometimes emits the mood in an off-spec shape the strict regex above
                // misses (e.g. "[MOOD][happy]", "[mood: happy]", "MOOD happy"): try to still read
                // the face from it before the catch-all strip removes it.
                if (mood == null) {
                    Regex("""mood\W{0,3}(happy|tough|soft|curious|surprised|neutral)""", RegexOption.IGNORE_CASE)
                        .find(cleaned)?.let { mood = normalizeMood(it.groupValues[1]) }
                }
                // SAFETY NET so tags are NEVER spoken: strip any leftover short bracketed token,
                // whatever its exact format ([MOOD][happy], [fact ...], [remind|...], etc.). KRIX's
                // spoken lines never contain real square-bracket text, so this is safe.
                cleaned = cleaned.replace(Regex("""\[[^\[\]\n]{0,40}\]"""), " ")
                // ...and the bracket-LESS malformed variants ("REMIND|push|minutes=30", "MOOD happy")
                // that the strict tag regexes above never matched: these are what leaked into the
                // caption text and got read aloud when the model glitched.
                cleaned = cleaned.replace(LockInGenerative.LEAKED_CMD_REGEX, " ")

                // Guard: if the model emitted only tags, don't send empty text to TTS
                val spokenReply = cleaned.replace(Regex("""\s+"""), " ").trim().ifBlank { "Done. We remember." }
                // HOLD the caption (and keep the thinking/searching badge up) until the voice is
                // actually audible. The first sentence still has to be synthesized after the reply
                // arrives, so revealing the caption here used to put text on screen seconds before
                // any sound. reveal() is idempotent and also runs from onComplete as a safety net,
                // so the badge can never get stuck if the engine dies before producing audio.
                var revealed = false
                val reveal: () -> Unit = {
                    if (!revealed) {
                        revealed = true
                        listener?.onThinking(false, thinkKind)
                        listener?.onCaption(spokenReply)
                    }
                }
                // Prefer the model's mood tag; fall back to keyword heuristic only if absent.
                speakLockInInternal(
                    spokenReply, mood,
                    onStart = { mainHandler.post(reveal) }
                ) {
                    reveal()
                    endBusy()
                }
            }
        }
    }

    /**
     * Parses an explicit duration the user themselves stated ("in 10 minutes", "2 hours",
     * "half an hour", "45 min timer") and returns it in minutes. Returns null when the message
     * contains no duration or MORE than one (ambiguous, leave the model's value alone).
     * Used to overrule the model's minutes arithmetic in [REMIND] tags when they disagree.
     */
    private fun explicitMinutesIn(text: String): Long? {
        val t = text.lowercase()
        val rx = Regex("""(\d+)\s*(h(?:ou)?rs?\b|minutes?\b|mins?\b)|\bhalf\s+an\s+hour\b|\ban\s+hour\b""")
        val matches = rx.findAll(t).toList()
        if (matches.size != 1) return null
        val m = matches[0]
        return when {
            m.value.contains("half") -> 30L
            m.groupValues[1].isEmpty() -> 60L  // "an hour"
            m.groupValues[2].startsWith("h") ->
                m.groupValues[1].toLongOrNull()?.times(60L)
            else -> m.groupValues[1].toLongOrNull()
        }?.coerceAtLeast(1L)
    }

    /** Maps a model mood tag onto a face expression token. "curious" maps to the listening face. */
    private fun normalizeMood(raw: String): String = when (raw.trim().lowercase()) {
        "happy", "tough", "soft", "surprised", "neutral" -> raw.trim().lowercase()
        "curious" -> "listening"
        else -> "neutral"
    }

    /** Fallback face mood from the spoken text + coaching style (used when no [MOOD] tag). */
    private fun moodFor(text: String): String {
        val t = text.lowercase()
        val happy = listOf("proud", "great", "let's go", "lets go", "love", "win", "crushing",
            "good job", "nice", "yes", "fire", "beast", "strong", "amazing", "keep going")
        val soft = listOf("breathe", "rest", "okay", "it's okay", "its okay", "hard", "feel",
            "here for you", "sorry", "take your time", "slow down", "i'm here", "im here", "easy")
        val tough = listOf("lazy", "pathetic", "excuse", "weak", "stop", "move", "now",
            "disappoint", "get up", "enough", "scrolling", "surrender", "wasting", "put it down")
        when {
            happy.any { t.contains(it) } -> return "happy"
            soft.any { t.contains(it) } -> return "soft"
            tough.any { t.contains(it) } -> return "tough"
            t.contains("?") -> return "listening"
        }
        val s = memory.userMotivationStyle.lowercase()
        return when {
            "bully" in s || "tough" in s -> "tough"
            "hype" in s -> "happy"
            "gentle" in s -> "soft"
            else -> "neutral"
        }
    }

    private fun speakLockInInternal(
        text: String,
        mood: String? = null,
        onStart: (() -> Unit)? = null,
        onComplete: () -> Unit
    ) {
        // The face's emotional expression follows the same sync rule as the caption: when an
        // onStart callback is provided (generated replies), the mood is HELD until the voice is
        // actually audible so the face doesn't react seconds before KRIX speaks. Callers without
        // onStart (openers, announcements) keep the immediate mood as before.
        val moodToShow = mood ?: moodFor(text)
        val started: (() -> Unit)? = if (onStart != null) {
            {
                mainHandler.post { listener?.onMood(moodToShow) }
                onStart()
            }
        } else {
            listener?.onMood(moodToShow)
            null
        }
        listener?.onSpeakingChanged(true)
        val complete: () -> Unit = {
            listener?.onSpeakingChanged(false)
            onComplete()
        }
        sherpaTts.speak(
            text = text,
            onStart = started,
            onDone = { mainHandler.post(complete) },
            onError = { errMsg ->
                Log.e(TAG, "Sherpa TTS error, falling back to Android TTS. Reason: $errMsg")
                mainHandler.post { speakWithAndroidTts(text, onStarted = started, onComplete = complete) }
            }
        )
    }

    private fun speakWithAndroidTts(
        text: String,
        onStarted: (() -> Unit)? = null,
        onComplete: () -> Unit
    ) {
        val engine = tts ?: run { onComplete(); return }
        applyLockInVoiceProfile(engine)
        val uid = UUID.randomUUID().toString()
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(u: String?) { onStarted?.let { mainHandler.post(it) } }
            override fun onDone(u: String?) { mainHandler.post(onComplete) }
            @Deprecated("Deprecated in Java")
            override fun onError(u: String?) { mainHandler.post(onComplete) }
        })
        engine.speak(text, TextToSpeech.QUEUE_FLUSH,
            Bundle().apply { putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, uid) }, uid)
    }

    private fun applyLockInVoiceProfile(engine: TextToSpeech?) {
        if (engine == null) return
        // Walk the voice list only once. Also skip if the lookup was already attempted but
        // engine.voices returned null: avoids an expensive re-scan on every utterance.
        if (!voiceLookupAttempted) {
            voiceLookupAttempted = true
            cachedVoice = engine.voices
                ?.filter { it.locale.language == "en" && !it.isNetworkConnectionRequired }
                ?.firstOrNull {
                    it.name.contains("male", ignoreCase = true) &&
                        !it.name.contains("female", ignoreCase = true)
                }
        }
        cachedVoice?.let { engine.voice = it }
        // Deep but still INTELLIGIBLE. The old 0.42 pitch / 0.68 rate drove the system voice so low
        // and slow it came out as a garbled growl, the "broken voice" users heard whenever sherpa
        // fell back to Android TTS. A gentle lowering keeps the KRIX character without the mush.
        engine.setPitch(0.8f)
        engine.setSpeechRate(0.95f)
    }

    private fun stopListeningInternal() {
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {}
        speechRecognizer = null
    }

    private fun preview(text: String, maxLen: Int = 140): String {
        val s = text.replace("\n", " ").trim()
        return if (s.length <= maxLen) s else "${s.take(maxLen)}..."
    }
}
