import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// OneDrive under Desktop often locks build intermediates; Gradle then cannot delete merge resource
// output (AccessDeniedException on merged.dir\values). Emit :app build dir on local disk instead.
if (System.getProperty("os.name", "").lowercase().contains("win")) {
    val appData = System.getenv("LOCALAPPDATA")
    if (!appData.isNullOrBlank()) {
        layout.buildDirectory.set(file(File(appData, "GrindMateAppBuild2")))
    }
}

android {
    namespace = "com.venom.grindmate"
    compileSdk = 35

    defaultConfig {
        // applicationId = the package the OS uses for install identity + the Android/data/<id> and
        // Android/obb/<id> folder names. Renamed off "venom" → "com.lockin". (The `namespace` above
        // is only the internal R/BuildConfig package and isn't user-visible, so it's left as-is to
        // avoid a risky full source refactor.)
        applicationId = "com.lockin"
        minSdk = 26
        targetSdk = 35
        // BUMP BOTH ON EVERY BUILD YOU SHARE:
        //  • versionCode: an integer that must increase each release (1, 2, 3, …). Android uses
        //    it to decide what is "newer"; a tester can only update if this is higher than what
        //    they have installed.
        //  • versionName: the human-readable label testers see (e.g. 1.0.0-beta1, then -beta2 …).
        versionCode = 28
        versionName = "beta-0.3.3"

        val localProps = Properties()
        val lp = rootProject.file("local.properties")
        if (lp.exists()) lp.inputStream().use { localProps.load(it) }
        // GEMINI_API_KEY removed — the app uses Groq, not Gemini.
        // ELEVENLABS_* removed — that TTS backend is gone (on-device sherpa-onnx is primary,
        // system TTS is the fallback), and the unused key was still being baked into every APK.
        // .trim() is critical: Java Properties does NOT strip trailing whitespace, so a
        // copy-pasted value with a trailing space would silently corrupt the API key.
        val groqKey = localProps.getProperty("GROQ_API_KEY", "").trim().replace("\"", "\\\"")
        buildConfigField("String", "GROQ_API_KEY", "\"$groqKey\"")
    }

    buildTypes {
        release {
            // R8 minification + resource shrinking ON. This obfuscates code and strips the
            // shipped APK down. The TTS-related keep rules live in proguard-rules.pro (sherpa
            // JNI classes, the typed audio-callback invoke() bridges, and the DrawerLayout
            // reflection fields), so on-device voice keeps working after minification.
            //
            // NOTE: string CONSTANTS in BuildConfig (the API keys) are still recoverable even
            // with R8 on — obfuscation is defense-in-depth, not a substitute for moving the
            // keys behind a server-side proxy. See SECURITY_AUDIT.md.
            //
            // VERIFY ONCE after this change: install a release build and confirm KRIX speaks.
            // If voice ever breaks, flip isMinifyEnabled back to false as a quick rollback.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
    // Release builds were failing on Windows at lintVitalAnalyzeRelease with a file-lock
    // error ("file is being used by another process") on a lint-cache jar. Lint is only a
    // code-quality scan and is not required to produce a working APK, so don't let it run
    // during/abort the release build.
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// sherpa-onnx on-device TTS — engine AAR + Piper voice model are downloaded
// automatically on first build (then cached). No runtime network needed.
//
// To switch to a custom/other voice later: change piperVoiceName + the matching
// constants in SherpaTtsClient.kt, delete the old folder under src/main/assets/.
// ─────────────────────────────────────────────────────────────────────────────
val sherpaOnnxVersion = "1.13.2"
// "low" variant: ~3x faster synthesis and far lighter on CPU/RAM than medium —
// the medium model caused visible UI lag on budget phones during generation.
val piperVoiceName = "vits-piper-en_US-ryan-low"
val sherpaAarFile = file("libs/sherpa-onnx-$sherpaOnnxVersion.aar")
val voiceAssetsDir = file("src/main/assets/$piperVoiceName")

fun downloadFile(url: String, dest: File) {
    dest.parentFile.mkdirs()
    val tmp = File(dest.parentFile, "${dest.name}.part")
    URI(url).toURL().openStream().use { input ->
        tmp.outputStream().use { output -> input.copyTo(output) }
    }
    if (!tmp.renameTo(dest)) {
        tmp.copyTo(dest, overwrite = true)
        tmp.delete()
    }
}

fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

// Pinned hash of the sherpa-onnx native AAR. The engine is third-party native code pulled
// over the network at build time, so verify its integrity before it can ship inside the app
// — a tampered/MITM'd download would otherwise be packaged silently. If you intentionally
// bump sherpaOnnxVersion, update this to the new release's SHA-256.
val sherpaAarSha256 = "aa5505c0ec4f8bdaee5f214a64ba3012be64f2aecc022e82a64f33392b8dd245"

// The AAR must exist at CONFIGURATION time (IDE sync resolves dependencies without
// running tasks — a task-based download caused "Null extracted folder" sync errors).
// Runs once; later syncs/builds see the cached file and skip instantly.
if (!sherpaAarFile.exists() || sherpaAarFile.length() < 1_000_000) {
    sherpaAarFile.delete()
    logger.lifecycle("Downloading sherpa-onnx $sherpaOnnxVersion AAR (~15 MB, one-time)…")
    downloadFile(
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
            "v$sherpaOnnxVersion/sherpa-onnx-$sherpaOnnxVersion.aar",
        sherpaAarFile
    )
}

// Integrity check: fail the build (and delete the bad file) on any checksum mismatch.
val actualAarSha256 = sha256Of(sherpaAarFile)
if (!actualAarSha256.equals(sherpaAarSha256, ignoreCase = true)) {
    sherpaAarFile.delete()
    throw GradleException(
        "sherpa-onnx AAR checksum mismatch — refusing to build.\n" +
            "  expected: $sherpaAarSha256\n" +
            "  actual:   $actualAarSha256\n" +
            "The cached AAR was deleted; re-run the build to re-download it."
    )
}

val downloadPiperVoice = tasks.register("downloadPiperVoice") {
    onlyIf { !File(voiceAssetsDir, "tokens.txt").exists() }
    doLast {
        logger.lifecycle("Downloading Piper voice $piperVoiceName (~75 MB, one-time)…")
        val tarFile = File(layout.buildDirectory.get().asFile, "$piperVoiceName.tar.bz2")
        downloadFile(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
                "tts-models/$piperVoiceName.tar.bz2",
            tarFile
        )
        project.copy {
            from(project.tarTree(project.resources.bzip2(tarFile)))
            into(voiceAssetsDir.parentFile)
            exclude("**/MODEL_CARD", "**/*.py")
        }
        tarFile.delete()
    }
}

tasks.named("preBuild") {
    dependsOn(downloadPiperVoice)
}

dependencies {
    // On-device neural TTS (sherpa-onnx JNI + native libs)
    implementation(files("libs/sherpa-onnx-$sherpaOnnxVersion.aar"))
    implementation("androidx.core:core-ktx:1.15.0")
    // Encrypted-at-rest SharedPreferences for the user profile / memory facts (see SecurePrefs).
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.google.android.gms:play-services-ads:23.3.0")
    // OkHttp removed — it was only used by the deleted Edge TTS client; nothing imports it now.
}
