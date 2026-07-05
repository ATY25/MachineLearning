# KRIX — Product Strategy & Idea Bank

Planning doc for three open challenges. This is a **brainstorm**, not a spec — pick what fits, ignore the rest. Each section ends with a "top picks" shortlist if you just want a starting point.

---

## Challenge 1 — The summon is too easy to dismiss

**Core principle: never remove the user's control — make *using* it cost something.** Hard blocks trigger *reactance* (rage + uninstall). Friction + consequence changes behavior without the rebellion. Let the user pre-commit to their own strictness when calm; charge a small psychological/effort price at the moment of dismissal.

### A. Friction-to-dismiss (slow the reflex, don't block it)
- Hold-to-dismiss: press and hold 3–5s instead of one tap.
- Type a reason: "I'm closing KRIX because ___" or type a fixed phrase like "I choose to keep scrolling."
- Forced breath: a 3-second breathing animation must finish before the close button works.
- Ask first: "How many more minutes do you *actually* need?" → they pick, then a real countdown runs.
- Tiny task gate: solve a one-line math problem / trace a swipe pattern (mild, deliberate friction).
- Delayed close button: dismiss button greyed out for the first 3 seconds.
- Double-confirm: "Are you sure? KRIX is watching." (one extra tap of conscious choice).
- Full-screen slide-to-dismiss: an effortful gesture, not a corner tap.
- Watch KRIX react: face shows disappointment for 2s before the exit appears.

### B. Escalating / adaptive friction (same UI, rising cost)
- First dismissal cheap (KRIX backs off 5 min); 2nd/3rd in a short window get harder.
- Hold-time grows with each repeat dismissal in a session.
- Tone escalation: gentle → playful roast → cold, the more they ignore it.
- Shrinking cooldown: snooze 5 min → 2 min → immediate nag on repeat offenses.
- "Strikes" within a day; 3 strikes unlocks a harder intervention they opted into.
- KRIX's face/color visibly degrades across dismissals (emotional feedback loop).

### C. Alternatives to blocking (redirect instead of wall)
- Snooze-with-countdown replaces the close button — honest "I'm choosing distraction" act.
- KRIX shrinks into a persistent floating bubble that keeps watching until they leave the app.
- Greyscale / dim the distracting app instead of blocking it (kills the dopamine, not the access).
- Add artificial lag: the distracting app opens 5s slower while KRIX is active.
- Replace the urge: offer a 60s alternative (breathing, 10 push-ups, re-read their goal).
- "Park the urge": "note what you wanted to check — I'll resurface it at your next break."

### D. User-chosen commitment (this dissolves the dilemma)
- Strictness tiers chosen when calm: Gentle (easy dismiss) / Tough (hold + reason) / Lockdown (timed self-block).
- Self-imposed lockdown windows that can't be undone once started (Ulysses pact).
- "Hardcore mode" toggle the user opts into — their choice, so no reactance.
- Pre-commit: "Tomorrow, be strict with me" set the night before.
- Scheduled strict hours (study block = near-unclosable, by their own design).
- Money on the line: forfeit a small stake / donation if they dismiss (commitment contract).
- Accountability partner gets notified when they blow past a self-set limit.

### E. Accountability & consequence (make dismissal visible, never free)
- Every dismissal logs as a "KRIX ignored" event shown in stats.
- Dismissing damages a visible **Bond/Trust meter**; honoring KRIX raises it.
- KRIX remembers and references it next session ("yesterday you blew me off 6 times").
- Weekly report surfaces ignore-rate as a headline number.
- Breaking a self-set rule costs XP / streak / "focus shield."

### F. Character / emotional cost (you have a symbiote — use it)
- KRIX's face shows genuine hurt; the symbiote visibly "starves"/weakens as it's ignored.
- KRIX celebrates loudly when you *don't* dismiss (positive reinforcement, not just guilt).
- Relationship framing: ignoring KRIX damages a bond you've spent days building.
- Tuned guilt-trip lines (calibrated — never cruel, drops the act if user seems genuinely low).

### G. Smart timing (the best fix: don't earn the dismiss reflex)
- Context-aware summons: only fire on genuine doomscroll, not legitimate use (maps, banking, a quick reply).
- Learn when the user actually complies and time interventions for those windows.
- Detect intent (1am Instagram vs noon Maps) and stay silent on real needs — fewer false alarms = less reflexive closing.

> **Top picks:** user-chosen strictness tiers (D) + hold-to-dismiss with escalation (A+B) + every dismissal logged to a visible Bond meter (E) + context-aware timing so summons are rarely spurious (G).

---

## Challenge 2 — Stats users can cheat

**Core principle: don't let the player also be the referee.** Customization should control *when KRIX intervenes*, never *what gets measured*. Measure reality from the OS; make settings changes forward-only; compute streaks from immutable history.

### A. Objective measurement (ground truth they can't move)
- Source stats from Android UsageStats raw minutes (you already read this in `AppUsageMonitor`), not from self-set thresholds.
- Show absolute usage ("4h 12m on Instagram today"), not just pass/fail against a movable line.
- Pull OS-level hard signals: screen unlocks, pickups, notification counts, time-of-first-pickup.
- Capture a baseline in week one and lock it as the permanent reference point.

### B. Anti-tamper (kill the in-the-moment cheat)
- Setting changes take effect **tomorrow**, never retroactively.
- 24h cooldown before any *weakened* limit applies (you can always make it stricter instantly).
- Can't change limits mid-session / mid-binge.
- Every settings change is logged with a timestamp and shown in history.
- "You changed your limit 4 times this week" becomes a stat itself.

### C. Streak redesign (less brittle, less gameable)
- Replace binary "X-day streak" with a **self-relative trend**: "down 30% vs your 7-day average." Nothing to game — it's you vs your past.
- Multiple streaks: focus streak, honesty streak, early-night streak (harder to fake all at once).
- Streaks from KRIX-honored events (interventions obeyed), not just a number.
- Earned, limited "streak freeze / grace day" to reduce rage-quit and gaming pressure.
- "Comeback" mechanics so a broken streak invites return instead of uninstall.

### D. Metric reframes (mirror, not scoreboard)
- Total distraction minutes (raw, undeniable).
- Improvement % vs personal baseline.
- "Worst app of the week."
- Time-of-day heatmap of when you slip.
- Focus sessions completed.
- Compliance rate: interventions honored vs ignored.
- A single "Reality Score" blending several hard OS signals.

### E. Make cheating self-defeating
- If they set the timer huge to dodge the nag, still show raw usage: "You stopped tracking — here's what actually happened."
- Display "configured limit" next to "actual usage" side by side — the gap is the story.
- Anomaly flags: timer set to 10h, or settings changed during heavy use → KRIX gently calls it out ("nice try setting it to 10 hours").
- "Honesty mode" badge for users who don't game it.
- Align every metric with the user's *real* goal so gaming only cheats themselves.

### F. Trust & accountability (optional, opt-in)
- Accountability partner sees the real, un-gameable stats.
- Exportable/shareable weekly reports (also a growth loop — see Challenge 3).

> **Top picks:** raw OS usage as the source of truth (A) + forward-only settings with a 24h cooldown (B) + self-relative trend instead of a gameable streak (C) + side-by-side configured-vs-actual display (E).

---

## Challenge 3 — Monetization people are *eager* to buy

**Hard constraint that shapes everything:** you pay Groq + ElevenLabs **per call**, so an unlimited free tier bleeds money. That's not a problem — it's your paywall, drawn naturally. Free = zero-marginal-cost stuff (on-device Piper voice, capped replies). Premium = the cloud voice and the emotional depth.

### A. What to gate behind premium
- **ElevenLabs premium voice** vs on-device Piper — your single most demoable upgrade (robotic → real).
- Voice variety / custom voice / voice cloning.
- Unlimited LLM replies (free = daily cap).
- All coaching personalities (bully, hype, custom persona) — free gets balanced only.
- Custom KRIX name + personality.
- Deep long-term memory ("KRIX really knows you").
- Advanced analytics, weekly reports, insights.
- Multi-app monitoring (free = 1 app).
- Lockdown / strict modes & scheduling/routines.
- KRIX face skins / themes / cosmetic evolution as you progress.
- Smarter/faster model on premium.
- Cloud backup of memory & stats; widgets; priority (no-cooldown) interventions.

### B. Pricing models
- Freemium + subscription: monthly, discounted annual (anchor), lifetime option for the commitment-averse.
- **7-day full-power free trial → downgrade** (the conversion engine — see C).
- Tiered: Free / Plus / Pro.
- Usage credits for voice minutes (aligns price with your real cost).
- Founder / lifetime deal for early adopters (cash now + loyalty + word of mouth).
- Student discount if you target students; family/duo plan.
- One-time cosmetic purchases (skins) and "boosts" (extra strict day, focus pack) alongside the sub.

### C. Conversion psychology (what creates *eagerness*)
- **Trial then loss aversion** — once they've bonded with the real KRIX voice, the Piper fallback feels like a loss. Strongest lever you have.
- **Sell at emotional highs**, not paywalled lows: pop the upgrade after a 14-day streak — "you've built something real, protect it."
- **Narrative unlock:** premium = "fully bond / evolve KRIX." The upgrade is the character arc, not a transaction — almost no competitor has this hook.
- Identity / sunk cost: "Protect your streak / your bond."
- Demo the premium voice during onboarding so they *hear* what they're missing from day one.
- Social proof (outcome stats, testimonials), scarcity (founder pricing, limited skins), reciprocity (give real value free first).
- Place the paywall at "aha" moments, never mid-frustration.

### D. Keeping the free tier sustainable
- Free = on-device Piper voice only (zero marginal cost to you).
- Cap free LLM calls/day; use a cheaper/smaller model on free, premium model on paid.
- Cache common responses; rate-limit cloud synthesis.
- Optional: a *tiny* free ElevenLabs allowance (a few replies) purely as a taste, then cap.

### E. Payment tech (Android specifics)
- **Google Play Billing is required** for in-app digital subscriptions (Play policy forbids Stripe/PayPal for digital goods).
- Wrap it with **RevenueCat** — handles Play Billing, entitlements, trials, and receipts with far less code; keeps you portable if you go iOS later.
- Configure intro pricing / free trial in Play Console; do server-side receipt validation.
- Stripe is fine *only* for a web companion, not in-app digital purchases.

### F. Growth loops that raise revenue indirectly
- Referral: invite a friend → both get a free premium week.
- Shareable streak / stats cards (organic reach).
- Accountability partner = built-in network effect + retention.
- Strong daily-streak retention → higher lifetime value → more conversions over time.
- Emotionally hook users in onboarding *before* the paywall ever appears.

> **Top picks:** freemium with on-device voice free + ElevenLabs voice as the hero premium feature (A/D) → 7-day trial then loss-aversion downgrade (B/C) → sell at streak milestones with the "evolve KRIX" narrative (C) → Play Billing via RevenueCat (E).

---

## Suggested sequencing (if you want a path)
1. **Fix stats first** — it's the foundation; monetizing or enforcing on cheatable data undermines everything. Raw OS measurement + forward-only settings.
2. **Then the summon UX** — ship user-chosen strictness tiers + escalating friction + the Bond meter.
3. **Then monetize** — once stats are trustworthy and KRIX is sticky, the premium voice + trial + streak-milestone selling will convert far better.

## Open questions to resolve next
- Which strictness tier is the *default* for a brand-new user?
- What's the free daily reply cap, and the trial length?
- Do you want cosmetics (skins) as a second revenue stream, or subscription only?
- Is an accountability-partner / social layer in scope, or solo-only for v1?

---

# Detailed Design v1 — Summon Flow + Stats

This is the concrete, build-ready design for the decisions made so far. Everything here is **toggleable** (see the Settings matrix at the end). Defaults are marked **[default: …]** — change freely.

## A. The new intervention flow (state machine)

```
Limit reached on a monitored app
        │
        ▼
┌───────────────────────────┐
│ 1. BREATHE LOCK (5s)       │  full-screen, can't dismiss yet
│    breathing animation     │  KRIX face + expanding/contracting ring
│    countdown 5 → 0         │  [default: 5s, range 3–10s]
└───────────────────────────┘
        │  (timer hits 0)
        ▼
┌───────────────────────────┐
│ 2. CHOICE PROMPT           │  KRIX speaks + two buttons
│    [ Close app ]           │
│    [ Give me X more min ]  │
└───────────────────────────┘
     │                    │
 close│                   │extend
     ▼                    ▼
(stays on app?)     ┌─────────────────────────┐
     │              │ 3. TEMP GRACE            │
 yes │              │   +X min, no re-summon   │
     ▼              │   KRIX eye follows touch │  ← playful, see C
┌──────────────┐    │   diminishing each time  │
│ MAIN GRACE    │   └─────────────────────────┘
│ re-triggers,  │            │ (grace expires)
│ but fun/light │            ▼
│ (escalates)   │      back to BREATHE LOCK
└──────────────┘
```

### 1. Breathe screen lock (5s)
- Full-screen overlay: dim/blur the distracting app, KRIX face centered, a ring that expands ("in…") and contracts ("out…"), with a 5→0 countdown.
- **No dismiss possible during the countdown** — this is the one forced beat, and it's short enough (5s) to not read as a "block," just a pause. Breaks the autopilot scroll.
- Built on your existing overlay stack: a new **state** in `OverlayController.kt`, rendered via `VenomEffectsOverlay`/a new breathe view, face from `KrixFaceView`. Countdown = `CountDownTimer`; breathing = `ValueAnimator` scaling the ring. WindowManager overlay you already use.
- Toggle: **Breathe pause** on/off, duration slider **[default: 5s]**.

### 2. Choice prompt (Close vs Extend)
- After the countdown, reveal two buttons and KRIX says a line (e.g. *"Breathe done. Close it, or you want a few more?"*).
- "Close app" → sends user home / closes the foreground app (your monitor already knows the package).
- "Give me X more min" → grants a temp grace (next).
- Toggle: if extensions are disabled, this becomes a single "Okay" / "Close" acknowledgement screen.

### 3. Extension → temporary grace (diminishing, so it can't be abused)
- Granting an extension opens a **temp grace window**: KRIX won't re-summon for X minutes.
- **Diminishing returns [default: on]** so it can't be used to cheat forever: 1st extension **+10 min**, 2nd **+5**, 3rd **+2**, then **no more today**. (All numbers configurable.)
- **Daily cap [default: 3 extensions/day]**.
- Every extension is **logged** — it's a signal in stats and something KRIX can comment on ("third time you've asked me to back off today…"). Ties into the anti-cheat principle: the user can buy time, but never invisibly.
- Storage: track `extensionsUsedToday`, `lastExtensionAt` in `SecurePrefs`/`VenomMemory`; reset at local midnight.
- Toggle: **Extensions** on/off, base length, diminishing on/off, daily cap.

## B. "Close but still on the app" → main grace, made fun not naggy
- If they tap Close but don't actually leave, the **main grace** (the normal limit logic) keeps running and re-triggers when reached.
- **Anti-annoyance escalation ladder** instead of repeating the same hard lock:
  1. First re-trigger: KRIX **peeks from the screen edge** with a witty one-liner (light, dismissible).
  2. Second: a bigger nudge / the bubble parks itself on screen.
  3. Third: the full breathe lock returns.
- **Variety engine:** rotate KRIX's lines and face animations each time so it never feels like the same nag twice (a small pool of quips, picked at random / by mood). This is the single biggest "less annoying" lever.
- Toggle: **Re-trigger style** = Gentle / Normal / Strict **[default: Normal]**, and "Rotate KRIX's reactions" on/off.

## C. Interactive KRIX eye (the fun layer) — feasible, here's how
- **Yes, this is very doable.** During grace (and optionally idle bubble mode), KRIX's pupils track the user's finger like googly eyes.
- Implementation in `KrixFaceView.kt`: capture touch/drag coordinates (overlay `onTouchEvent`, or a transparent touch layer), compute a vector from each eye-center to the touch point, clamp its length to the iris radius, and offset the pupil by that vector on redraw. Add idle blinks + a small "lag/spring" so it feels alive, not robotic.
- Cheap to run (just pupil offset on invalidate); no sensors, no perf concern.
- Bonus playful behaviors (optional): eyes go wide if you flick fast, squint if you hold still, follow then "lose interest" and drift back to center.
- Toggle: **Playful KRIX (eye-follow)** on/off **[default: on]**.

## D. Settings / toggle matrix
| Setting | Type | Default |
|---|---|---|
| Breathe pause | on/off | on |
| Breathe duration | 3–10s | 5s |
| Extensions allowed | on/off | on |
| Extension base length | minutes | 10 |
| Diminishing extensions | on/off | on |
| Max extensions/day | number | 3 |
| Re-trigger style | Gentle / Normal / Strict | Normal |
| Rotate KRIX reactions | on/off | on |
| Playful KRIX (eye-follow) | on/off | on |

---

# Detailed Design v1 — Stats

## A. Per-app usage graph
- Replace the current (gameable, low-value) stats with a **chart of each monitored app and how much it was used** — bar chart per app, with a daily/weekly toggle.
- Data source: `AppUsageMonitor` / Android `UsageStats` (ground-truth minutes, not self-set thresholds).
- Charting: **MPAndroidChart** (mature, easy bar/line) or a lightweight custom Canvas view if you want zero dependencies. Recommend MPAndroidChart for speed.
- Show absolute minutes per app + a total; optionally a trend line vs the previous period.

## B. "Best day" challenge (beat your record)
- Compute and highlight the user's **best overall day** — the day with the lowest distraction / highest focus.
- Define "best" by a simple **Focus Score** per day (e.g. `100 − normalized distraction minutes`, or total minutes under monitored apps). Store **one immutable snapshot per day** so it can't be rewritten by changing settings later (this is also the anti-cheat backbone).
- Surface it as a **challenge**: "Your best day was Tuesday — 41 min on distractions. Beat it today." Progress bar vs the record during the day.
- When a new record is set: KRIX celebrates (face + line + maybe a cosmetic reward later).

## C. KRIX knows the stats (connect data → persona)
- Feed a compact **stats summary** into KRIX's context so it can reference real numbers — this is what makes KRIX feel aware and is a huge engagement lever.
- Implementation: extend `SpeechPipeline.buildMemoryContext()` (or add a parallel `buildStatsContext()`) to append a short block into the system prompt in `VenomGenerative.buildSystemPrompt`, e.g.:
  > `STATS: today 1h12m on monitored apps (Instagram 48m, YouTube 24m). Best day this week: Tue, 41m. Current vs best: 31m behind. Extensions used today: 2/3.`
- Keep it short (a few lines) to avoid bloating the prompt / cost. Update it each reply.
- Now KRIX can say things like *"You're 30 minutes off your best day — lock back in,"* or *"Instagram again? That's 48 minutes today."* The stats stop being a passive screen and become KRIX's ammunition.

## D. Notes / decisions to confirm
- **Focus Score formula** — simplest is total distraction minutes (lower = better). Want a single blended score, or just raw minutes per app?
- **Best-day scope** — all-time record, or rolling (best in last 30 days)? Rolling is friendlier (records stay beatable).
- **History storage** — daily snapshots in `VenomMemory` (Secure prefs/JSON) or a small Room DB if you want richer history/graphs. Room is the cleaner long-term choice once graphs get involved.

---

## Build order when you're ready to code
1. **Stats foundation** (daily snapshots + UsageStats wiring + Focus Score) — everything else references it.
2. **Per-app graph + best-day challenge UI.**
3. **Feed stats into KRIX's prompt** (small, high-impact).
4. **Breathe lock → choice → extension flow** (overlay state machine + diminishing grace).
5. **Playful eye-follow** in `KrixFaceView`.
6. **Settings screen** wiring every toggle above into `SecurePrefs`.
