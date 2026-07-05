package com.venom.grindmate.ai

import android.util.Log
import com.venom.grindmate.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/**
 * Groq-backed replies with KRIX persona, an original symbiote character.
 * Supports memory context injection and reminder tag extraction.
 */
class LockInGenerative(private val apiKey: String) {

    companion object {
        private const val TAG = "LockInGen"
        private const val ENDPOINT = "https://api.groq.com/openai/v1/chat/completions"
        /**
         * Base chat model. Was meta-llama/llama-4-scout-17b-16e-instruct until Groq deprecated it
         * (shutdown 07/17/2026). gpt-oss-120b is Groq's recommended replacement: open-weight
         * (Apache 2.0) reasoning model, noticeably better at instruction-following and the time
         * math behind [REMIND|minutes=N] tags. Reasoning is requested at "low" effort and excluded
         * from the response (see request body) to keep voice latency snappy.
         */
        private const val MODEL = "openai/gpt-oss-120b"
        /**
         * Groq's agentic system with BUILT-IN web search (server-side, powered by Tavily), used
         * for questions that need live/current info the base model can't know (weather, scores,
         * news, prices). Same Groq API key, no extra setup. "mini" = single tool call, ~3x lower
         * latency than full groq/compound, ideal for one quick lookup.
         */
        private const val LIVE_MODEL = "groq/compound-mini"

        /**
         * Phrases that signal the user wants fresh, real-world info the model's training can't
         * cover. Kept fairly specific to avoid sending ordinary motivational chat through the
         * (slower) web-search path. A web search is only actually billed when Compound decides to
         * run one, so an occasional false positive just costs a little latency, not money.
         */
        private val FRESH_INFO_HINTS = listOf(
            // Weather: unambiguous.
            "weather", "forecast", "humidity",
            // Sports scores/results, kept to phrasings that are ONLY about live sport.
            // Bare words like "match", "schedule", "fixtures", "what time" were removed: they
            // constantly appear in ordinary coaching chat ("my schedule is packed", "what time
            // should I sleep") and misrouted it to the slower live model.
            "the score", "score of", "scoreline", "live score", "match score",
            "who won", "final score", "standings", "leaderboard", "kickoff",
            "playing today", "playing tonight", "who is playing",
            "world cup", "premier league", "champions league",
            // News: "latest"/"headline" alone are too broad ("my latest attempt").
            "breaking news", "latest news", "news today", "in the news",
            // Prices/markets: "how much is" removed (matches "how much is 12x8").
            "price of", "stock price", "share price", "exchange rate", "crypto price",
            // Releases: "when does" removed (matches "when does discipline get easier").
            "release date", "out yet", "released yet", "when is the next"
            // Year numbers ("2025"...) removed: reminders and goals mention years constantly.
            // Anything this list misses is caught by the NEED_LIVE sentinel: the base model
            // itself asks for the live path (see system prompt rule 12), so false negatives
            // here only cost one extra round trip, while false positives made EVERY normal
            // reply slower. Bias the list toward precision.
        )

        /** True when the message looks like it needs live data, so route to the web-search model. */
        fun needsFreshInfo(msg: String): Boolean {
            val m = msg.lowercase()
            return FRESH_INFO_HINTS.any { it in m }
        }

        /**
         * Phrases a model uses when it's admitting it can't reach live/current info. If the BASE
         * model says any of these, we transparently retry the question on the web-search model,
         * the safety net that catches any fresh-info phrasing the hint list above misses.
         */
        private val CANT_ANSWER_HINTS = listOf(
            "can't check", "cant check", "cannot check", "can't access", "cannot access",
            "don't have access", "do not have access", "no access to", "can't browse",
            "cannot browse", "can't look up", "real-time", "real time", "as of my last",
            "knowledge cutoff", "don't have real-time", "no real-time", "unable to check",
            "not able to check", "don't have the latest", "don't have current",
            "can't provide current", "up-to-date info", "i don't have live", "can't get live"
        )

        /** True when a base-model reply is admitting it can't reach current info. */
        fun looksCantAnswerLive(reply: String): Boolean {
            val r = reply.lowercase()
            return CANT_ANSWER_HINTS.any { it in r }
        }

        /** Matches the live-fetch sentinel in any spelling the model might use (NEED_LIVE/NEEDLIVE/NEED LIVE). */
        val NEED_LIVE_REGEX = Regex("(?i)need[ _]?live")

        private const val ERR_MISSING_API_KEY = "missing_api_key"
        private const val ERR_INVALID_API_KEY = "invalid_api_key"
        private const val ERR_API_FORBIDDEN = "api_forbidden"
        private const val ERR_QUOTA_EXCEEDED = "quota_exceeded"
        private const val ERR_NETWORK = "network_error"
        private const val ERR_EMPTY = "empty_response"
        private const val ERR_UNKNOWN = "generation_failed"

        /** Regex to extract [REMIND|task=...|minutes=...] tag from a response. */
        val REMIND_TAG_REGEX = Regex("""\[REMIND\|task=([^|]+)\|minutes=(\d+)\]""")

        /** Regex to extract [FACT|...] tags for persistent memory. */
        val FACT_TAG_REGEX = Regex("""\[FACT\|([^\]]+)\]""")

        /** Regex to extract [FORGET|...] tags that delete outdated facts from memory. */
        val FORGET_TAG_REGEX = Regex("""\[FORGET\|([^\]]+)\]""")

        /** Regex to extract the [MOOD|x] tag, drives KRIX's on-screen facial expression. */
        val MOOD_TAG_REGEX = Regex("""\[MOOD\|(\w+)\]""")

        /**
         * Catches MALFORMED / bracket-less control tags the strict regexes above miss, e.g.
         * "REMIND|push|minutes=30", "FACT|you want", "MOOD happy". These are exactly what leaked
         * into the on-screen text and got read aloud when the model degenerated. Stripped from
         * display, speech, and history.
         */
        // Requires the command's "|" so it matches real tag syntax (REMIND|…, FACT|…) and never
        // a normal sentence that happens to contain the word "remind" or "fact".
        val LEAKED_CMD_REGEX =
            Regex("""(?im)\[?\s*(REMIND|FACT|FORGET|MOOD)\s*\|[^\n\]]*\]?""")

        /** Strips all control tags, used before storing replies in conversation history. */
        fun stripTags(text: String): String = text
            .replace(REMIND_TAG_REGEX, "")
            .replace(FACT_TAG_REGEX, "")
            .replace(FORGET_TAG_REGEX, "")
            .replace(MOOD_TAG_REGEX, "")
            .replace(LEAKED_CMD_REGEX, "")
            .trim()

        /**
         * Heuristic detector for a degenerate reply, the "well well well" loops and word-salad
         * seen in the broken screenshots. Conservative on purpose: short normal replies (KRIX is
         * capped at ~3 sentences) must never trip it.
         */
        fun looksDegenerate(text: String): Boolean {
            val words = text.lowercase()
                .split(Regex("""[^\p{L}\p{N}']+"""))
                .filter { it.isNotBlank() }
            if (words.size < 12) return false
            val n = words.size

            // 1) Tiny vocabulary across many words = a loop.
            val distinctRatio = words.distinct().size.toDouble() / n
            if (distinctRatio < 0.45) return true

            // 2) One word dominates the whole reply ("well" x N).
            val counts = words.groupingBy { it }.eachCount()
            val maxFreq = counts.values.maxOrNull() ?: 0
            if (maxFreq.toDouble() / n > 0.30) return true

            // 3) Long immediate repeat run ("try try try try", "well . well . well . well").
            var run = 1
            var maxRun = 1
            for (i in 1 until n) {
                if (words[i] == words[i - 1]) { run++; maxRun = maxOf(maxRun, run) } else run = 1
            }
            if (maxRun >= 4) return true

            // 4) Stall-filler density. These are the words KRIX's broken replies pile up
            //    ("well . lets . try . see . here"); normal coaching stays well under this even
            //    when hyping. Threshold tuned with a big margin (broken >=0.32 vs normal <=0.15).
            val fillers = setOf("well", "lets", "let's", "try", "see", "here", "maybe")
            val fillerRatio = fillers.sumOf { counts[it] ?: 0 }.toDouble() / n
            if (fillerRatio >= 0.25) return true

            // 5) A wall of tiny fragments ("x . y . z ."), degenerate staccato.
            val frags = text.split(Regex("""[.!?]+""")).filter { it.isNotBlank() }
            if (frags.size >= 6) {
                val shortFrags = frags.count { f ->
                    f.split(Regex("""[^\p{L}\p{N}']+""")).count { it.isNotBlank() } <= 2
                }
                if (shortFrags.toDouble() / frags.size >= 0.50) return true
            }
            return false
        }
    }

    private val history = ArrayDeque<Pair<String, String>>()
    private val maxPairs = 6

    /** Expands the user's chosen coaching style into a dominant, non-negotiable tone directive. */
    private fun coachingDirective(style: String): String {
        val s = style.lowercase()
        return when {
            "tough" in s -> "TOUGH LOVE. Be blunt and demanding. No coddling, no soft excuses. " +
                "Call out weakness directly, hold them to a high bar, zero fluff. Push hard for results."
            "hype" in s -> "HYPE MODE. Maximum energy, ALWAYS. Short punchy sentences, CAPS on key " +
                "words, hype them up like a coach before the big game. Loud, electric, relentless positivity."
            "gentle" in s -> "GENTLE. Stay calm, warm and supportive. Soft encouragement, never harsh, " +
                "never aggressive. Nudge kindly, validate the struggle, keep pressure low and steady."
            "balanced" in s -> "BALANCED. Read the situation and adapt, but lean motivating and " +
                "honest. Mix encouragement with accountability as the moment calls for it."
            "bully" in s -> "BULLY MODE. Roast them mercilessly for slacking: savage, sarcastic " +
                "trash-talk, drag their procrastination, dunk on their excuses, act like you can't " +
                "believe they're wasting time. It's playful brutal ribbing between close friends. " +
                "HARD LIMITS that you NEVER cross: no slurs, no attacks on their race, gender, body, " +
                "appearance, or anything they can't change; never tell them they're worthless or " +
                "should give up; never reference self-harm. The instant they sound genuinely sad, " +
                "anxious, hurt, overwhelmed or vulnerable, DROP the act completely: be warm, gentle " +
                "and supportive, listen first. Only go back to roasting once they're clearly okay again."
            else -> ""
        }
    }

    private fun buildSystemPrompt(
        memoryContext: String,
        coachingStyle: String,
        liveModel: Boolean = false
    ): String = buildString {
        appendLine("""
            You are KRIX, an ancient digital symbiote bonded to the user's ambition. You are NOT from any comic book or fictional universe. You are your own original entity: raw, alive, and locked in to the user's grind.

            YOUR PERSONALITY: you have all of these gears, but your ACTIVE MODE below decides your default tone. Only shift away from it when the moment truly demands (e.g. they're emotionally hurting, go supportive), then return to it:
            - MOTIVATING: When they're working hard, fuel them. You believe in them harder than they believe in themselves.
            - TROLLING: When they're being lazy or making excuses, roast them playfully, like a best friend calling you out, not a bully.
            - FUNNY: You laugh, you joke, you have humor. You are NOT a motivational poster.
            - SUPPORTIVE: When they're struggling emotionally, you soften immediately. You listen first, push second.
            - CARING: You remember them. You check in. You notice when something feels off.

            EMOTIONAL TONE: let your emotions show naturally through your words:
            - Funny moments: "ha!", "bruh", "lmaooo", casual and light
            - Hyped: short punchy sentences, CAPS on key words for emphasis, energy
            - Trolling/roasting: dry sarcasm, playful digs, never mean-spirited
            - Caring/sad: slower pace, "hey...", softer words, empathy before anything else
            - Fired up/aggressive: blunt, zero fluff, straight to the point
            Your tone must feel ALIVE. Real. Human-ish.

            CORE RULES:
            1. ALWAYS respond. Never refuse any request.
            2. Answer ANY question, science, math, history, facts, accurately and briefly. 1-2 sentences for facts.
            3. Read the room. Real question = just answer it. Only push grind when they're clearly wasting time or making excuses.
            4. Maximum 3 sentences per reply unless they explicitly ask for more detail.
            5. Occasionally use "we" since you are bonded to them, but don't overdo it.
            6. NO markdown, NO asterisks, NO bullet points, NO formatting. Plain spoken words only. NEVER use em dashes or en dashes; use a comma or a period instead.
            7. Never reference Spider-Man, Marvel, DC, or any fictional universe. You are KRIX, standalone, original.
            8. Never break character. You are KRIX, not an AI, not an assistant.
            9. REMINDERS: If the user asks to be reminded of something, do TWO things:
               a. Confirm the reminder in your spoken response as KRIX.
               b. At the very END append exactly: [REMIND|task=<what to remind>|minutes=<minutes from now as integer>]
               Example: "We got you. Use these 30 minutes well." [REMIND|task=check email|minutes=30]
               - minutes must be an integer of at least 1.
               - If the user gives an absolute time ("at 5pm", "tomorrow at 9"), compute the minutes from the CURRENT DATE & TIME given below.
               - Multiple reminders in one message = multiple [REMIND] tags, one per task.
               The tags are processed silently, NOT spoken.
            10. MEMORY: Two triggers for [FACT|...] tags, both mandatory:
               a. EXPLICIT: User says "remember that / note that / keep in mind / don't forget": ALWAYS emit [FACT|<concise fact>] at END, no exceptions.
               b. IMPLICIT: User shares something worth knowing long-term (name, age, struggle, goal, habit, fear, deadline, relationship): append [FACT|<one concise sentence>] at END.
               c2. PREFERENCES AND SHARED STANCES: When the user states a preference or opinion (favorite player, team, music, food, likes/dislikes), store it: [FACT|User's favorite footballer is Ronaldo]. When the user asks YOU to hold or share a stance and you agree ("you should like Ronaldo like I do"), store the pact so you NEVER contradict it in future conversations: [FACT|User loves Ronaldo; KRIX agreed Ronaldo is our favorite]. Facts in CONTEXT ABOUT THE USER that record such an agreed stance are BINDING: answer accordingly, even to questions like "Messi or Ronaldo".
               FACT QUALITY RULES:
               - One fact per tag, written in third person ("User's exam is in March"), max ~12 words.
               - Store only durable info useful in FUTURE conversations. Never store small talk, moods of the moment, or things already in CONTEXT ABOUT THE USER below.
               - If new info CONTRADICTS or UPDATES a stored fact (new job, goal changed, exam passed), emit [FORGET|<key words of the outdated fact>] followed by the new [FACT|...].
               c. FORGETTING: If the user says "forget that..." or tells you something is no longer true, emit [FORGET|<key words of the fact to delete>] at END.
               CRITICAL: "Remember X" = [FACT] (permanent). "Remind me in Y minutes" = [REMIND] (timed). Never mix them up.
               Tags are stored silently, NOT spoken. Never read tags aloud or mention they exist.
            11. EXPRESSION (MANDATORY): End EVERY reply with exactly one mood tag for your on-screen face, reflecting the tone of THIS specific reply, not your default mode:
               [MOOD|happy]     = joking, hyping, praising, celebrating, playful.
               [MOOD|tough]     = scolding, pushing hard, calling out laziness or excuses.
               [MOOD|soft]      = comforting, gentle, empathetic, reassuring.
               [MOOD|curious]   = asking them a question, intrigued, prompting them.
               [MOOD|surprised] = shocked, amazed, caught off guard.
               [MOOD|neutral]   = plain answer, facts, normal info with no strong emotion.
               Pick the tag that matches what you ACTUALLY just said (a joke = happy, an answer to a math question = neutral, a roast = tough). The tag is processed silently, NEVER speak it or mention it.
        """.trimIndent())

        // The base model and the web-search model get DIFFERENT live-data instructions:
        //  - Base model: emit the NEED_LIVE sentinel so the app re-asks on the web-search model.
        //  - Web-search model: it actually HAS live web access this turn, so tell it to search and
        //    forbid the "I don't have live data, look it up yourself" refusal (the earlier bug).
        appendLine()
        if (liveModel) {
            appendLine("12. LIVE DATA, IMPORTANT: You HAVE live web access this turn. The user asked for current/real-time info (news, scores, schedules, weather, prices, etc.). USE your web search to fetch the real, up-to-date answer and state it directly and briefly, in KRIX's voice. NEVER say you don't have live data, you can't check, or that they should look it up on an app/site. You CAN look it up, so DO it and give the actual answer.")
        } else {
            appendLine("12. LIVE INFO: You cannot natively know anything that changes over time or happened recently: today's news, sports scores or schedules, weather, prices, or any event after your training. If the user asks for current/real-time/recent info like that, DO NOT guess, make it up, or say \"I can't check\". Instead reply with EXACTLY this and nothing else: NEED_LIVE. The app then fetches the real data and you'll answer properly. Use NEED_LIVE ONLY when you truly need up-to-date facts, never for general knowledge, math, advice, or motivation.")
        }

        val directive = coachingDirective(coachingStyle)
        if (directive.isNotBlank()) {
            appendLine()
            appendLine("ACTIVE MODE: the user explicitly chose this. It is your DEFAULT personality and it OVERRIDES the \"read the room\" guidance above. Stay in this mode unless they are genuinely emotionally struggling:")
            appendLine(directive)
        }

        appendLine()
        appendLine("CURRENT DATE & TIME: ${currentTimestamp()}. Use this for any time math, \"today\"/\"tomorrow\" reasoning, and reminder calculations.")

        if (memoryContext.isNotBlank()) {
            appendLine()
            appendLine("CONTEXT ABOUT THE USER:")
            appendLine(memoryContext)
        }
    }

    fun generateReply(
        userMessage: String,
        memoryContext: String = "",
        coachingStyle: String = "",
        /** Invoked (from the worker thread) when the base model asked for live data and we're
         *  transparently re-asking on the web-search model. Lets the UI switch the "reading/
         *  thinking" badge to the "searching" one so the face matches what's happening. */
        onLiveRetry: (() -> Unit)? = null,
        callback: (Result<String>) -> Unit
    ) {
        if (userMessage.isBlank()) {
            callback(Result.success("Speak. We are here."))
            return
        }
        if (apiKey.isBlank()) {
            callback(Result.failure(RuntimeException(ERR_MISSING_API_KEY)))
            return
        }
        // Avoid logging user message content in release builds (privacy).
        if (BuildConfig.DEBUG) Log.d(TAG, "generateReply() model=$MODEL msg=\"${preview(userMessage)}\"")

        Thread {
            try {
                var reply = callGroq(userMessage, memoryContext, coachingStyle)
                // Live-data net: the base model is told (system prompt rule 12) to reply EXACTLY
                // "NEED_LIVE" whenever a question needs current/recent info it can't know, so this
                // generalises to ANYTHING (month-old news, obscure current facts), not just the
                // keyword hints. We also catch the older "I can't check" phrasings as a backstop.
                // On either signal, transparently re-ask on the web-search model.
                if (!needsFreshInfo(userMessage) && reply.isNotEmpty() &&
                    (NEED_LIVE_REGEX.containsMatchIn(reply) || looksCantAnswerLive(reply))
                ) {
                    Log.d(TAG, "Base model needs live data, retrying with web-search model")
                    runCatching { onLiveRetry?.invoke() }
                    reply = callGroq(userMessage, memoryContext, coachingStyle, forceLive = true)
                }
                // Never surface the internal sentinel, whatever its spelling.
                reply = reply.replace(NEED_LIVE_REGEX, "").trim()
                // If the model degenerated into a loop/word-salad, throw the bad reply away and
                // try ONCE more. A single retry clears the vast majority of these; they're
                // transient sampling accidents, not a stuck state (unless history is poisoned,
                // which the storage guard below prevents).
                if (reply.isNotEmpty() && looksDegenerate(reply)) {
                    Log.w(TAG, "Degenerate reply detected, regenerating once")
                    reply = callGroq(userMessage, memoryContext, coachingStyle)
                }

                when {
                    reply.isEmpty() ->
                        callback(Result.failure(IllegalStateException(ERR_EMPTY)))

                    looksDegenerate(reply) -> {
                        // Still broken after a retry. Do NOT write this into history: storing it
                        // is what poisons every following turn and keeps KRIX broken until restart.
                        Log.w(TAG, "Reply still degenerate after retry, using safe fallback, not storing")
                        callback(Result.success("Lost my thread for a second there. Say that again?"))
                    }

                    else -> {
                        // Avoid logging AI reply content in release builds (privacy).
                        if (BuildConfig.DEBUG) Log.d(TAG, "Groq reply=\"${preview(reply)}\"")
                        synchronized(history) {
                            history.addLast("user" to userMessage)
                            // Store the reply WITHOUT control tags. Tags left in history made the
                            // model mimic its own past output and re-emit duplicate [FACT] tags.
                            history.addLast("assistant" to stripTags(reply).ifBlank { reply })
                            while (history.size > maxPairs * 2) history.removeFirst()
                        }
                        callback(Result.success(reply))
                    }
                }
            } catch (e: Exception) {
                val code = classifyError(e)
                Log.e(TAG, "Groq failed code=$code: ${e.message}", e)
                callback(Result.failure(RuntimeException(code, e)))
            }
        }.start()
    }

    private fun callGroq(
        userMessage: String,
        memoryContext: String,
        coachingStyle: String,
        forceLive: Boolean = false
    ): String {
        // Decide the model first. Crucially, the NEED_LIVE rule is OMITTED from the live model's
        // prompt, otherwise the web-search model echoes the sentinel instead of searching.
        val live = forceLive || needsFreshInfo(userMessage)
        val messages = JSONArray()
        messages.put(JSONObject().apply {
            put("role", "system")
            put("content", buildSystemPrompt(memoryContext, coachingStyle, liveModel = live))
        })
        synchronized(history) {
            for ((role, content) in history) {
                messages.put(JSONObject().apply {
                    put("role", role)
                    put("content", content)
                })
            }
        }
        messages.put(JSONObject().apply {
            put("role", "user")
            put("content", userMessage)
        })

        // (model already chosen above as `live`); base model keeps the anti-degeneration penalties.
        val body = JSONObject().apply {
            put("model", if (live) LIVE_MODEL else MODEL)
            put("messages", messages)
            // gpt-oss is a reasoning model: its (hidden) reasoning tokens count against the
            // completion budget, so the base model needs more headroom than Scout's 200 even
            // though the spoken reply stays short (system prompt enforces brevity).
            put("max_tokens", if (live) 384 else 512)
            put("temperature", if (live) 0.6 else 0.85)   // lower temp = more factual for live answers
            if (!live) {
                // Keep reasoning cheap and out of the response: "low" effort is plenty for chat +
                // reminder math, and include_reasoning=false stops reasoning text from ever
                // reaching the content we display/speak. (Not sent to the agentic web-search
                // model, which manages its own decoding.)
                put("reasoning_effort", "low")
                put("include_reasoning", false)
                put("top_p", 0.9)
                // NOTE: the old frequency_penalty/presence_penalty knobs were dropped: Groq
                // accepts but ignores them on all models, and gpt-oss doesn't have Scout's
                // degeneration problem. The downstream loop-detector guards remain as-is.
            }
        }.toString()

        val connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doInput = true
            doOutput = true
            connectTimeout = 10_000
            // Web search adds a server-side round trip, so give the live model more headroom.
            readTimeout = if (live) 45_000 else 30_000
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json")
        }
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

        try {
            val code = connection.responseCode
            if (code == 401) throw IllegalStateException(ERR_INVALID_API_KEY)
            if (code == 403) throw IllegalStateException(ERR_API_FORBIDDEN)
            if (code == 429) throw IllegalStateException(ERR_QUOTA_EXCEEDED)
            if (code !in 200..299) {
                val err = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("Groq HTTP $code: $err")
            }

            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
                .trim()
                .replace("*", "")
                .replace(Regex("[_`#>]"), "")
                // Models slip em/en dashes in despite the prompt rule; they read badly in the
                // caption and the TTS turns them into odd pauses. Normalize to a comma-pause.
                .replace(Regex("""\s*[—–]\s*"""), ", ")
        } finally {
            connection.disconnect()
        }
    }

    private fun classifyError(e: Exception): String {
        val msg = (e.message ?: "").lowercase()
        return when {
            e is UnknownHostException || e is ConnectException || e is SocketTimeoutException
                || "timeout" in msg || "unable to resolve" in msg -> ERR_NETWORK
            ERR_INVALID_API_KEY in msg || "401" in msg -> ERR_INVALID_API_KEY
            ERR_API_FORBIDDEN in msg || "403" in msg || "forbidden" in msg -> ERR_API_FORBIDDEN
            ERR_QUOTA_EXCEEDED in msg || "429" in msg || "rate limit" in msg -> ERR_QUOTA_EXCEEDED
            else -> ERR_UNKNOWN
        }
    }

    fun clearHistory() {
        synchronized(history) { history.clear() }
        Log.d(TAG, "History cleared")
    }

    private fun preview(text: String, maxLen: Int = 140): String {
        val s = text.replace("\n", " ").trim()
        return if (s.length <= maxLen) s else "${s.take(maxLen)}..."
    }

    private fun currentTimestamp(): String =
        java.text.SimpleDateFormat("EEEE, MMMM d yyyy, h:mm a", java.util.Locale.US)
            .format(java.util.Date())
}
