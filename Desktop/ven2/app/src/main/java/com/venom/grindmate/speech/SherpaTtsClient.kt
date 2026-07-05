package com.venom.grindmate.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File

/**
 * Fully on-device neural TTS using sherpa-onnx + a Piper VITS voice.
 *
 * No network, no API keys, no rate limits. Synthesis runs locally and is faster
 * than real-time on modern phones, so time-to-first-voice is a few hundred ms.
 * Audio streams to an [AudioTrack] sentence-by-sentence as it is generated.
 *
 * Model files ship in the APK assets (downloaded at build time by Gradle, see
 * app/build.gradle.kts). On first run they are copied once to internal storage,
 * because the native engine and espeak-ng read from the filesystem.
 *
 * To use a different/custom voice: replace the model folder in assets, then
 * update [MODEL_DIR] and [MODEL_FILE]. Any Piper/VITS onnx export works,
 * including custom-trained voices.
 */
class SherpaTtsClient(private val context: Context) {

    companion object {
        private const val TAG = "SherpaTts"

        /** Asset folder containing the voice (must match piperVoiceName in build.gradle.kts). */
        private const val MODEL_DIR = "vits-piper-en_US-ryan-low"
        private const val MODEL_FILE = "en_US-ryan-low.onnx"

        /** <1.0 = slower, heavier delivery. Tune for the KRIX character. */
        private const val SPEED = 0.92f
        private const val SPEAKER_ID = 0

        /** Bump when changing the bundled model so the on-storage copy refreshes. */
        private const val COPY_VERSION_MARKER = ".complete-v2"

        // Process-wide shared engine. The native model load (and, on first run, the ~75 MB asset
        // copy) is the slow part. Paying it the moment KRIX is summoned is exactly the lag where
        // "the caption is instant but the voice arrives seconds later". We warm ONE engine at app
        // start ([prewarm]) and reuse it everywhere, so a summon finds it already loaded.
        @Volatile private var shared: SherpaTtsClient? = null

        /** The single shared engine for this process, created on first use. */
        fun shared(context: Context): SherpaTtsClient =
            shared ?: synchronized(this) {
                shared ?: SherpaTtsClient(context.applicationContext).also { shared = it }
            }

        /** Kick off model load early (e.g. Application.onCreate) so the first spoken line is fast. */
        fun prewarm(context: Context) {
            shared(context).initializeAsync(null)
        }
    }

    @Volatile private var tts: OfflineTts? = null
    @Volatile private var initFailed = false
    @Volatile private var audioTrack: AudioTrack? = null
    private val initLock = Any()

    /**
     * Monotonic "which speak() owns the engine right now" token. Every speak() bumps it and
     * captures its own value; stop()/a newer speak() bump it again. A speak's worker threads stay
     * alive only while their captured token is still the latest. This replaces the old single
     * shared `cancelled` boolean, which two overlapping speak() calls could stomp on each other
     * (a fresh speak() set cancelled=false and re-pointed audioTrack while the previous call's
     * threads were still draining, occasionally wedging the pipeline so no voice came out).
     */
    private val generation = java.util.concurrent.atomic.AtomicLong(0L)

    val isReady: Boolean get() = tts != null

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Loads the model on a background thread. First-ever run also copies the model
     * out of assets (~75 MB, one-time). Subsequent launches take ~1 s.
     */
    fun initializeAsync(onReady: ((Boolean) -> Unit)? = null) {
        Thread {
            // Background priority: model loading shouldn't make the UI stutter
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val ok = ensureInitialized()
            onReady?.invoke(ok)
        }.start()
    }

    /**
     * Synthesizes and plays [text]. Audio streams to the speaker as it is generated
     * (sherpa-onnx emits samples sentence-by-sentence), so playback starts almost
     * immediately. [onError] fires if the engine is unavailable or synthesis fails.
     *
     * [onStart] fires the moment the FIRST audio samples are written to the speaker, i.e. when
     * the voice actually becomes audible. Callers use it to reveal the caption in sync with the
     * voice instead of seconds ahead of it (the caption-before-audio gap users noticed is the
     * first sentence's synthesis time, which this callback waits out).
     */
    fun speak(
        text: String,
        onStart: (() -> Unit)? = null,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        // Claim the engine for THIS call; any older call's threads see a stale token and bow out.
        val gen = generation.incrementAndGet()
        fun isCurrent() = generation.get() == gen
        Thread {
            // Synthesis is CPU-heavy; run below UI priority so the phone stays responsive
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            if (!ensureInitialized()) {
                onError("sherpa_tts_unavailable")
                return@Thread
            }
            val engine = tts ?: run { onError("sherpa_tts_unavailable"); return@Thread }
            var track: AudioTrack? = null
            try {
                val sampleRate = engine.sampleRate()
                track = buildAudioTrack(sampleRate)
                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    throw IllegalStateException(
                        "AudioTrack failed to initialize (state=${track.state}, rate=$sampleRate)"
                    )
                }
                // Only publish our track as "the live one" if we're still current. If a newer
                // speak() already superseded us, abort before making any sound.
                synchronized(this) {
                    if (!isCurrent()) { try { track.release() } catch (_: Exception) {}; onDone(); return@Thread }
                    audioTrack = track
                }
                track.play()

                val out = track
                var framesWritten = 0L

                // DELIVERY: split into sentences with per-sentence pacing and real silence
                // injected between them. Piper reads a whole blob in one flat flow; this is
                // what gives KRIX beats, pauses, and rhythm.
                val chunks = splitForDelivery(normalizeForSpeech(text))

                // ── Pipelined synthesis ──────────────────────────────────────────────
                // A PRODUCER thread synthesizes each sentence FULLY into a PCM buffer and hands
                // it to a small bounded queue; THIS thread is the CONSUMER and plays buffers as
                // they arrive, injecting the trailing pause. Because the producer runs ~1-2
                // sentences ahead, the next sentence's audio is already synthesized by the time
                // the current one finishes playing. That removes the multi-second gaps that
                // appeared on slower phones, where each sentence used to be synthesized only
                // AFTER the previous finished; the inter-sentence pause became "however long the
                // CPU needs", which is exactly the inconsistent pacing users heard.
                val queue = java.util.concurrent.ArrayBlockingQueue<AudioPiece>(3)
                val producerError = arrayOfNulls<String>(1)

                Thread {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    try {
                        for (chunk in chunks) {
                            if (!isCurrent()) break
                            val samples = synthesizeToBuffer(engine, chunk, gen)
                            if (!isCurrent()) break
                            // Offer with a timeout so we never block forever once the queue is
                            // full and this call was superseded.
                            while (isCurrent() && !queue.offer(
                                    AudioPiece(samples, chunk.pauseMs, false),
                                    100, java.util.concurrent.TimeUnit.MILLISECONDS)) { /* wait for room */ }
                        }
                    } catch (t: Throwable) {
                        if (isCurrent()) producerError[0] = t.message ?: "sherpa_tts_failed"
                        Log.e(TAG, "Synthesis failed: ${t.message}")
                    } finally {
                        // Always post an end-of-stream marker so the consumer can finish.
                        while (isCurrent() && !queue.offer(
                                AudioPiece(FloatArray(0), 0, true),
                                100, java.util.concurrent.TimeUnit.MILLISECONDS)) { /* wait for room */ }
                    }
                }.start()

                // Consumer: play each finished sentence, then its trailing pause.
                var startSignalled = false
                while (isCurrent()) {
                    val piece = queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    if (piece.end) break
                    if (piece.samples.isNotEmpty()) {
                        // First audible samples are about to play. Tell the caller NOW so the
                        // caption/face reveal lands in sync with the voice.
                        if (!startSignalled) {
                            startSignalled = true
                            try { onStart?.invoke() } catch (_: Throwable) {}
                        }
                        val w = out.write(piece.samples, 0, piece.samples.size, AudioTrack.WRITE_BLOCKING)
                        if (w > 0) framesWritten += w
                    }
                    if (piece.pauseMs > 0) {
                        val silence = FloatArray((sampleRate * piece.pauseMs / 1000f).toInt())
                        val w = out.write(silence, 0, silence.size, AudioTrack.WRITE_BLOCKING)
                        if (w > 0) framesWritten += w
                    }
                }

                // Synthesis died before ANY audio played: surface it so the caller can fall
                // back to Android TTS. If some audio already played, finish cleanly instead.
                if (producerError[0] != null && framesWritten == 0L && isCurrent()) {
                    throw IllegalStateException(producerError[0])
                }
                Log.d(TAG, "Playback done, ${chunks.size} chunk(s), framesWritten=$framesWritten")

                // Generation finished: wait until the buffered tail actually plays out
                while (isCurrent() && audioTrack === track &&
                    track.playbackHeadPosition.toLong() < framesWritten
                ) {
                    Thread.sleep(40)
                }
                onDone()
            } catch (t: Throwable) {
                if (!isCurrent()) {
                    onDone() // superseded/stopped cleanly; don't leave the pipeline busy
                } else {
                    Log.e(TAG, "Synthesis/playback failed: ${t.message}", t)
                    onError(t.message ?: "sherpa_tts_failed")
                }
            } finally {
                synchronized(this) {
                    if (audioTrack === track) audioTrack = null
                }
                try { track?.release() } catch (_: Exception) {}
            }
        }.start()
    }

    /** Stops playback and aborts in-progress generation. Safe to call anytime. */
    fun stop() {
        // Supersede whatever is currently speaking; its worker threads will see the stale token.
        generation.incrementAndGet()
        synchronized(this) {
            try {
                audioTrack?.pause()
                audioTrack?.flush()
            } catch (_: Exception) {}
            // release() happens in the speak thread's finally block
        }
    }

    fun shutdown() {
        stop()
        synchronized(initLock) {
            try { tts?.release() } catch (_: Exception) {}
            tts = null
        }
    }

    /** A fully-synthesized sentence ready to play, plus the pause to play after it. */
    private class AudioPiece(val samples: FloatArray, val pauseMs: Int, val end: Boolean)

    /**
     * Synthesizes one sentence to a single PCM buffer (blocking). Runs on the producer thread.
     * The callback MUST be an explicit Function1 object, not a lambda: the sherpa JNI resolves
     * the streaming callback by its typed signature invoke([F)Ljava/lang/Integer; a Kotlin
     * lambda compiles to an erased invoke(Object) bridge the native code can't find (it would
     * abort the process). It also must never let an exception escape into native code.
     */
    private fun synthesizeToBuffer(engine: OfflineTts, chunk: Chunk, gen: Long): FloatArray {
        val parts = ArrayList<FloatArray>()
        val collector = object : Function1<FloatArray, Int> {
            override fun invoke(samples: FloatArray): Int {
                return try {
                    if (generation.get() != gen) 0 // superseded: tell native code to stop generating
                    else { parts.add(samples.copyOf()); 1 } // copy: the native buffer may be reused
                } catch (t: Throwable) {
                    Log.e(TAG, "Collector error (stopping generation): ${t.message}")
                    0
                }
            }
        }
        engine.generateWithCallback(chunk.text, SPEAKER_ID, chunk.speed, collector)

        val total = parts.sumOf { it.size }
        val out = FloatArray(total)
        var pos = 0
        for (p in parts) { System.arraycopy(p, 0, out, pos, p.size); pos += p.size }
        return out
    }

    // ── Initialization ────────────────────────────────────────────────────────

    private fun ensureInitialized(): Boolean {
        tts?.let { return true }
        if (initFailed) return false
        synchronized(initLock) {
            tts?.let { return true }
            if (initFailed) return false
            return try {
                val t0 = System.currentTimeMillis()
                val modelRoot = copyModelToStorageIfNeeded()
                // VALIDATE before touching native code: sherpa-onnx C++ calls abort()
                // on missing/invalid files, which kills the whole app (SIGABRT) and
                // cannot be caught from Kotlin. Fail softly to the system voice instead.
                if (!validateModelFiles(modelRoot)) {
                    File(modelRoot, COPY_VERSION_MARKER).delete() // force re-copy next launch
                    initFailed = true
                    return false
                }

                // Synthesis threads: 2 is fine on mid/high phones, but on a low-RAM/low-core
                // budget device pinning 2 cores is a big chunk of the lag the UI feels during
                // a reply. Drop to 1 thread there: slightly slower synthesis, far less jank.
                val am = context.getSystemService(Context.ACTIVITY_SERVICE)
                    as? android.app.ActivityManager
                val lowEnd = am?.isLowRamDevice == true ||
                    Runtime.getRuntime().availableProcessors() <= 4
                val ttsThreads = if (lowEnd) 1 else 2
                Log.d(TAG, "Synthesis threads=$ttsThreads (lowEnd=$lowEnd)")

                val config = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        vits = OfflineTtsVitsModelConfig(
                            model = File(modelRoot, MODEL_FILE).absolutePath,
                            tokens = File(modelRoot, "tokens.txt").absolutePath,
                            dataDir = File(modelRoot, "espeak-ng-data").absolutePath
                        ),
                        numThreads = ttsThreads,
                        debug = false,
                        provider = "cpu"
                    )
                )
                tts = OfflineTts(null, config)
                Log.d(
                    TAG,
                    "Initialized $MODEL_DIR in ${System.currentTimeMillis() - t0} ms, " +
                        "sampleRate=${tts?.sampleRate()}"
                )
                true
            } catch (t: Throwable) {
                initFailed = true
                Log.e(TAG, "Initialization failed: ${t.message}", t)
                false
            }
        }
    }

    /** Logs and checks every file the native engine needs. Returns false if anything is off. */
    private fun validateModelFiles(modelRoot: File): Boolean {
        val model = File(modelRoot, MODEL_FILE)
        val tokens = File(modelRoot, "tokens.txt")
        val espeak = File(modelRoot, "espeak-ng-data")
        val espeakCount = espeak.list()?.size ?: 0
        Log.d(
            TAG,
            "Model check: ${model.name}=${model.length() / 1024} KB, " +
                "tokens=${tokens.length()} B, espeak-ng-data entries=$espeakCount"
        )
        val problems = mutableListOf<String>()
        if (!model.exists() || model.length() < 1_000_000) problems.add("model file missing/truncated")
        if (!tokens.exists() || tokens.length() == 0L) problems.add("tokens.txt missing/empty")
        if (!espeak.isDirectory || espeakCount == 0) problems.add("espeak-ng-data missing/empty")
        if (problems.isNotEmpty()) {
            Log.e(TAG, "Model validation FAILED: $problems, using system voice fallback")
            return false
        }
        return true
    }

    /**
     * Copies the model folder from APK assets to internal storage (one-time).
     * The native engine + espeak-ng require real filesystem paths.
     */
    private fun copyModelToStorageIfNeeded(): File {
        val ttsRoot = File(context.filesDir, "tts")
        val modelRoot = File(ttsRoot, MODEL_DIR)
        val marker = File(modelRoot, COPY_VERSION_MARKER)
        if (marker.exists()) return modelRoot

        Log.d(TAG, "First run: copying voice model from assets to storage")
        modelRoot.deleteRecursively()
        copyAssetPath(MODEL_DIR, ttsRoot)
        marker.createNewFile()
        return modelRoot
    }

    /** Recursively copies an asset file/folder into [destParent]. */
    private fun copyAssetPath(assetPath: String, destParent: File) {
        val children = context.assets.list(assetPath) ?: emptyArray()
        val dest = File(destParent, assetPath.substringAfterLast('/'))
        if (children.isEmpty()) {
            dest.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
        } else {
            dest.mkdirs()
            children.forEach { child -> copyAssetPath("$assetPath/$child", dest) }
        }
    }

    // ── Audio ─────────────────────────────────────────────────────────────────

    private fun buildAudioTrack(sampleRate: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        )
        return AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            (minBuf * 2).coerceAtLeast(8192),
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        )
    }

    // ── Text delivery ───────────────────────────────────────────────────────────
    //
    // Piper reads a whole blob in one flat flow. To give KRIX rhythm we normalise the
    // text, split it into sentences, synthesize each separately and inject real silence
    // between them (see speak()). Each [Chunk] carries its own delivery speed + the pause
    // to play AFTER it.

    private data class Chunk(
        val text: String,
        val speed: Float,
        val pauseMs: Int
    )

    /** Cleans AI output into something the neural voice reads cleanly. */
    private fun normalizeForSpeech(text: String): String =
        collapseWordRuns(
            text
                .replace(Regex("""\[[^\[\]\n]{0,40}\]"""), " ") // never read control tags aloud ([MOOD|x], [happy]…)
                // bracket-less malformed tags ("REMIND|push|minutes=30", "MOOD happy"): last line
                // of defence so a leaked command is never spelled out by the voice.
                .replace(Regex("""(?im)\[?\s*(REMIND|FACT|FORGET|MOOD)\s*\|[^\n\]]*\]?"""), " ")
                .replace(Regex("[*_`#>~\\[\\]|]"), " ") // stray markdown / pipes / leftover brackets
                .replace(Regex("\\s+"), " ")           // collapse newlines / runs of spaces
                .replace(" .", ".")
                .replace(" ,", ",")
                .trim()
        )

    /**
     * Collapses a run of the SAME word down to a single instance, so even if a degenerate
     * "well well well well" reply slips past the upstream guards, the neural voice never babbles
     * it. Case-insensitive, ignores trailing punctuation ("well. well. well" also collapses).
     */
    private fun collapseWordRuns(text: String): String {
        val words = text.split(" ")
        val out = ArrayList<String>(words.size)
        var prevKey = ""
        for (w in words) {
            val key = w.lowercase().trim('.', ',', '!', '?', ';', ':')
            if (key.isNotEmpty() && key == prevKey) continue // drop the repeat
            out.add(w)
            if (key.isNotEmpty()) prevKey = key
        }
        return out.joinToString(" ")
    }

    /**
     * Splits normalised text into sentence chunks with a trailing pause each.
     * Punctuation only ends a sentence when followed by whitespace/end, so "U.S." or
     * "3.5" don't get chopped. Falls back to a single pause-less chunk when there are
     * no sentence breaks.
     */
    private fun splitForDelivery(text: String): List<Chunk> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()

        val sentences = mutableListOf<String>()
        val sb = StringBuilder()
        for (i in clean.indices) {
            val c = clean[i]
            sb.append(c)
            val isEnder = c == '.' || c == '!' || c == '?'
            val nextIsBoundary = i == clean.lastIndex || clean[i + 1].isWhitespace()
            if (isEnder && nextIsBoundary) {
                sentences.add(sb.toString().trim())
                sb.setLength(0)
            }
        }
        if (sb.isNotBlank()) sentences.add(sb.toString().trim())

        val chunks = sentences
            .filter { it.isNotBlank() }
            .map { s ->
                val pause = when {
                    s.endsWith("!") || s.endsWith("?") -> 280
                    s.endsWith(".") -> 220
                    else -> 160
                }
                Chunk(text = s, speed = SPEED, pauseMs = pause)
            }
        return chunks.ifEmpty { listOf(Chunk(clean, SPEED, 0)) }
    }
}
