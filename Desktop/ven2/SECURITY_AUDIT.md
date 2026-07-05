# Security Audit — Lock In (com.venom.grindmate)

**App:** Lock In / GrindMate, native Android (Kotlin), version 1.0.0-beta1
**Audit date:** 2026-06-17
**Scope:** Full source review (~4,800 LOC Kotlin), AndroidManifest, Gradle build config, `local.properties`, the committed release APK (`app/release/app-release.apk`), dependencies, network/storage/IPC surface.
**Method:** Manual static analysis (SAST), secret scanning, manifest/component review, dependency review, and string extraction from the shipped APK. No dynamic/runtime testing and no penetration of live services was performed (API keys were not exercised).

---

## Summary

| # | Finding | Severity |
|---|---------|----------|
| 1 | Live third-party API keys embedded in the app and extractable from the shipped APK | **Critical** |
| 2 | Secrets committed to `local.properties` in the working tree (Groq, ElevenLabs, Gemini) | **Critical** |
| 3 | R8/code-shrinking & resource-shrinking disabled in release build | **High** |
| 4 | 219 MB release APK (with embedded secrets) committed into the project tree | **High** |
| 5 | Third-party API keys used directly from the client (architectural) | **High** |
| 6 | Sensitive user PII stored unencrypted in SharedPreferences | **Medium** |
| 7 | PII + conversation content sent to third-party LLM; profile in system prompt | **Medium (privacy)** |
| 8 | User messages / AI replies written to logcat | **Medium** |
| 9 | Exported widget receiver lets any app toggle monitoring / summon overlay | **Low** |
| 10 | No certificate pinning on HTTPS API calls | **Low** |
| 11 | Build-time download of native AAR + voice model without checksum verification | **Low** |
| 12 | AdMob unit left as Google test ID (release blocker, not a vuln) | **Info** |
| 13 | No `FLAG_SECURE`; reflection into framework internals; misc | **Info** |

The headline issue is secret management: the same set of live API keys appears in `local.properties`, in `BuildConfig`, and **in plaintext inside the distributable APK**. Everything else is secondary to fixing that.

---

## Critical

### 1 & 2. Live API keys are embedded in the app and recoverable from the APK

`local.properties` contains real, active-looking credentials:

```
GEMINI_API_KEY=AIza…           (unused by current code, but still live)
GROQ_API_KEY=gsk_…
ELEVENLABS_API_KEY=sk_…
ELEVENLABS_VOICE_ID=pNInz6obpgDQGcFmaJgB
```

`app/build.gradle.kts` reads these and bakes them into `BuildConfig` string fields. `VenomGenerative` and `ElevenLabsTtsClient` then send them as `Authorization: Bearer …` / `xi-api-key` headers.

I confirmed by running `strings` over the committed `app/release/app-release.apk` that the **Groq key and the ElevenLabs key are present in cleartext** in the binary. Any person who obtains the APK (a tester, a leaked file, or eventually the Play Store download) can extract them in seconds and run up usage/billing on your accounts.

`local.properties` is correctly listed in `.gitignore` and the project is **not currently a git repo**, so it hasn't been pushed — but the keys still ship inside the APK regardless of git.

**Remediation (do these now, in order):**

1. **Rotate/revoke all three keys immediately** — Groq, ElevenLabs, and the Gemini key. Treat them as compromised; they have been written to a build artifact.
2. Do not commit `local.properties` or any APK anywhere.
3. Re-architect so the client never holds these secrets — see finding #5.

---

## High

### 3. R8 and resource shrinking are disabled in the release build

`app/build.gradle.kts`:

```kotlin
release {
    isMinifyEnabled = false      // left off as a "temporary diagnostic"
    isShrinkResources = false
    proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
}
```

The release APK is unobfuscated: full class/method names, readable strings, and the embedded keys are trivially browsable with `jadx`/`apktool`. The inline comment notes this was a temporary test of whether R8 broke TTS, with an instruction to revert to `true`.

**Remediation:** Re-enable `isMinifyEnabled = true` and `isShrinkResources = true`, fix the TTS keep rules in `proguard-rules.pro` if R8 stripped something (native/JNI and reflection targets — e.g. the `mLeftDragger` reflection and sherpa-onnx classes — need `-keep` rules). Note: obfuscation **raises the bar but does not protect string constants** — keys in `BuildConfig` are still recoverable even with R8 on. #5 is the real fix.

### 4. A 219 MB release APK is checked into the project tree

`app/release/app-release.apk` (plus `output-metadata.json` and baseline profiles) is sitting in the source tree and contains the embedded secrets from #1. If this tree is ever pushed to a remote, shared, or backed up, the keys leak with it. `.gitignore` does exclude `*.apk`, which is good, but the file is physically present.

**Remediation:** Delete build artifacts from the tree; produce release builds in CI or a clean output dir. Never distribute a build made from the current (keys-embedded, R8-off) configuration.

### 5. Third-party API keys are used directly from the client (architectural root cause)

Groq and ElevenLabs are called straight from the device with the secret key in the request. There is **no client-side way to keep a third-party API key secret** — obfuscation, encryption-at-rest of the string, and NDK hiding all only slow down extraction. This is the structural reason #1 exists.

**Remediation:** Stand up a thin backend proxy that holds the keys server-side. The app calls *your* endpoint (authenticated with a per-install/user token you can rotate and rate-limit); the proxy adds the real Groq/ElevenLabs key and forwards. This also lets you add abuse throttling and revoke access without shipping a new APK. If a backend is out of scope for now, at minimum keep ElevenLabs disabled (the app already uses on-device sherpa-onnx as the primary voice) and rate-limit the Groq key.

---

## Medium

### 6. User PII stored unencrypted in SharedPreferences

`VenomMemory` persists a detailed profile in plain `SharedPreferences` (`venom_memory`): name, gender, age, occupation, goal, current task, sleep hours, "biggest struggle," plus AI-learned **facts** and reminders. This is sensitive personal data in cleartext in the app's private storage.

Mitigating factor: `android:allowBackup="false"` and `fullBackupContent="false"` are set (good — blocks `adb backup` exfiltration). But on a rooted/compromised device the data is readable.

**Remediation:** Move profile/memory/reminders to `EncryptedSharedPreferences` (androidx.security-crypto) or DataStore with encryption. Consider letting the user clear all stored memory/profile from the UI.

### 7. PII and conversation content sent to a third-party LLM

`VenomGenerative.buildSystemPrompt()` embeds the full profile summary and learned facts into the system prompt sent to Groq on every message, along with the user's typed/spoken messages. This is a privacy consideration (personal data leaving the device to a third party), not a code defect.

**Remediation:** Disclose this clearly in a privacy policy (required for Play Store given the data + AdMob), minimize what profile data is sent, and ideally let users opt out / use a local-only mode.

### 8. User messages and AI replies are logged to logcat

`VenomGenerative` and `SpeechPipeline` log previews of `userMessage` and the model reply (`Log.d`). On Android 4.1+ apps can't read each other's logs by default, but logs are still exposed during USB debugging, on rooted devices, and in bug reports.

**Remediation:** Gate all content logging behind `if (BuildConfig.DEBUG)`, or strip with a `proguard` log-removal rule in release. Never log the API keys (currently they aren't logged — keep it that way).

---

## Low

### 9. Exported widget receiver accepts unauthenticated control actions

`KrixWidgetProvider` is `exported="true"` (required for widgets) and its `onReceive` handles `com.venom.grindmate.widget.TOGGLE` and `…TALK`, which start/stop the foreground service and summon the overlay. The actions are not permission-protected, so any other app on the device could broadcast them to toggle monitoring or pop the KRIX overlay (nuisance/DoS, not data theft). `BootReceiver` is also exported but only reacts to the system-only `BOOT_COMPLETED`, which is safe.

**Remediation:** If you want to lock it down, deliver these via `PendingIntent` only (already the case for the widget UI) and reject broadcasts that don't originate from the app — e.g. define a `signature`-level custom permission on the receiver, or verify the sender. Impact is low, so this is optional hardening.

### 10. No certificate pinning on API calls

Groq and ElevenLabs are reached over HTTPS (good — and cleartext is disabled by default at `targetSdk 35`), but there's no certificate/public-key pinning. A device trusting a malicious CA (corporate MITM, user-installed cert) could intercept traffic and capture the key in transit.

**Remediation:** Add a `network_security_config.xml` with pin sets for `api.groq.com` and `api.elevenlabs.io`. (Less urgent once #5 moves keys to your own proxy, where you'd pin instead.)

### 11. Build-time downloads without integrity verification

`app/build.gradle.kts` downloads the sherpa-onnx AAR (~15 MB native code) and the Piper voice model (~75 MB) from GitHub releases over HTTPS at configuration/build time, with **no SHA-256/checksum check** (only a `length() < 1_000_000` sanity test). A compromised mirror or MITM of the build machine could inject malicious native code that ships in your app.

**Remediation:** Pin and verify a known SHA-256 of each downloaded artifact before use; fail the build on mismatch.

---

## Info / Hygiene

- **AdMob unit is Google's test ID.** `MainActivity.AD_UNIT_ID = "ca-app-pub-3940256099942544/5224354917"` with a `TODO: revert to real unit before publishing`. Not a security issue, but a release blocker (no revenue, and shipping test ads can violate AdMob policy). The real AdMob *App ID* is in the manifest, which is expected/public.
- **No `FLAG_SECURE`** on the activity or overlay — screenshots/screen recording are allowed. Fine given no secrets are shown on screen; mentioned for completeness.
- **Reflection into `DrawerLayout.mLeftDragger` / `ViewDragHelper.mEdgeSize`** (`MainActivity.widenDrawerSwipeArea`). Wrapped in try/catch and harmless, but fragile across AndroidX updates and needs a ProGuard keep rule once #3 is fixed.
- **Permission set is sensitive** (RECORD_AUDIO, PACKAGE_USAGE_STATS, SYSTEM_ALERT_WINDOW, RECEIVE_BOOT_COMPLETED, FOREGROUND_SERVICE_*). All appear genuinely used and justified, but together they require a clear privacy disclosure and a strong Play Store data-safety form. The `specialUse` foreground-service subtype will need justification in Play review.
- **Dependencies are current** (OkHttp 4.12.0, play-services-ads 23.3.0, AndroidX core 1.15.0 / appcompat 1.7.0 / material 1.12.0 / lifecycle 2.8.7, coroutines 1.8.1). No known critical CVEs in these versions as of the audit date. Keep them patched.
- **Overlay touch handling is correct:** the effects overlay uses `FLAG_NOT_TOUCHABLE`, so it doesn't create a tapjacking surface over other apps.

---

## Recommended priority order

1. **Rotate the Groq, ElevenLabs, and Gemini keys today.** (#1, #2)
2. Delete the committed APK and any local copies built from the current config. (#4)
3. Move secrets behind a backend proxy; stop shipping keys in the client. (#5)
4. Re-enable R8 + resource shrinking and fix keep rules. (#3)
5. Encrypt stored profile/memory; gate content logging to debug builds. (#6, #8)
6. Add a privacy policy covering LLM + ads data flows before any public release. (#7)
7. Optional hardening: checksum build downloads, cert pinning, lock down the widget receiver. (#9–#11)
8. Restore the real AdMob unit before publishing. (#12)
