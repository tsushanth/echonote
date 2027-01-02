import java.net.URI
import java.security.MessageDigest

import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
    id("com.google.gms.google-services")
}

// Voice-data contribution ingest endpoint (opt-in feature). Blank in
// local.properties = uploads disabled but the build still compiles.
val localProperties = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun ingestProp(name: String) = (localProperties.getProperty(name) ?: "").replace("\"", "")

// Install lifecycle endpoint and per-app ingest key (see defaultConfig). The key never goes in the repo.
val lifecycleBaseUrl = ingestProp("clearvoice.lifecycleUrl").ifBlank { "https://shufmkocfnjnlwshqrue.supabase.co/functions/v1/lifecycle" }
val lifecycleAppKey = ((providers.gradleProperty("lifecycleAppKey").orNull ?: providers.gradleProperty("clearvoiceLifecycleKey").orNull)
    ?: ingestProp("clearvoice.lifecycleKey")).replace("\"", "")
if (lifecycleAppKey.isBlank() && gradle.startParameter.taskNames.any { it.endsWith("Release") }) {
    throw GradleException(
        "Release builds ship the install lifecycle ON and need its ingest key: add clearvoiceLifecycleKey to " +
            "~/.gradle/gradle.properties (Keychain item LIFECYCLE_KEY_CLEARVOICE) or pass -PlifecycleAppKey."
    )
}

// sherpa-onnx (Whisper + speaker diarization). The AAR is ~50 MB, so it is fetched
// into app/libs on first build instead of being committed, and checked against a
// pinned SHA-256 because it ships native code.
val sherpaVersion = "1.13.8"
val sherpaSha256 = "633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96"
val sherpaAar = layout.projectDirectory.file("libs/sherpa-onnx-$sherpaVersion.aar").asFile

val downloadSherpaOnnx by tasks.registering {
    outputs.file(sherpaAar)
    doLast {
        fun sha256(f: File): String = MessageDigest.getInstance("SHA-256")
            .digest(f.readBytes()).joinToString("") { "%02x".format(it) }
        if (!sherpaAar.exists() || sha256(sherpaAar) != sherpaSha256) {
            sherpaAar.parentFile.mkdirs()
            val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar"
            val tmp = File(sherpaAar.parentFile, sherpaAar.name + ".part")
            URI(url).toURL().openStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            check(sha256(tmp) == sherpaSha256) { "sherpa-onnx AAR checksum mismatch; refusing to use it" }
            tmp.renameTo(sherpaAar)
        }
    }
}
tasks.named("preBuild") { dependsOn(downloadSherpaOnnx) }

android {
    namespace = "com.kreativekoala.echonote"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.kreativekoala.echonote"
        minSdk = 26
        targetSdk = 36
        versionCode = 85
        versionName = "1.15.36"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Entitlement CHECK only: asks Google Play which legacy subscriptions are active. There is no purchase
        // UI and nothing in the app is gated by it. Compile-time, no remote config.
        buildConfigField("boolean", "ENTITLEMENT_CHECK_ENABLED", "true")
        buildConfigField("String", "INGEST_URL", "\"${ingestProp("clearvoice.ingestUrl")}\"")
        buildConfigField("String", "INGEST_KEY", "\"${ingestProp("clearvoice.ingestKey")}\"")
        // Failure reporting (diagnostics/FailureReporter). Blank = the reporter is completely inactive.
        buildConfigField("String", "REPORTER_KEY", "\"${ingestProp("clearvoice.reporterKey")}\"")
        // Per-language funnel (measurement/LanguageFunnel). Address of the remote flag file, https only. Blank = the funnel code
        // returns at once and does nothing, not even a network request. Never committed (local.properties).
        buildConfigField("String", "FUNNEL_FLAG_URL", "\"${ingestProp("clearvoice.funnelFlagUrl")}\"")
        // Optional anonymous usage information: daily heartbeat + short questions (lifecycle/, docs/lifecycle-capture.md).
        // Owner 2026-12-18: ON in release builds (LIFECYCLE_DEFAULT per build type below; the remote `lifecycle_capture` flag in
        // app-flags.json still overrides it). Debug builds stay OFF unless built with -PlifecycleDefault=true. The endpoint is public;
        // the write-only ingest key is kept out of the repo: `clearvoiceLifecycleKey` in ~/.gradle/gradle.properties (Keychain item
        // LIFECYCLE_KEY_CLEARVOICE), -PlifecycleAppKey, or `clearvoice.lifecycleKey` in local.properties. A release build without it fails.
        buildConfigField("String", "LIFECYCLE_BASE_URL", "\"$lifecycleBaseUrl\"")
        buildConfigField("String", "LIFECYCLE_APP_KEY", "\"$lifecycleAppKey\"")
    }

    signingConfigs {
        create("release") {
            // Credentials live outside the repo, in ~/.gradle/gradle.properties:
            // ANDROID_UPLOAD_STORE_FILE, ANDROID_UPLOAD_STORE_PASSWORD, ANDROID_UPLOAD_KEY_ALIAS, ANDROID_UPLOAD_KEY_PASSWORD
            val uploadStore = providers.gradleProperty("ANDROID_UPLOAD_STORE_FILE").orNull
            if (uploadStore != null) {
                storeFile = file(uploadStore)
                storePassword = providers.gradleProperty("ANDROID_UPLOAD_STORE_PASSWORD").get()
                keyAlias = providers.gradleProperty("ANDROID_UPLOAD_KEY_ALIAS").get()
                keyPassword = providers.gradleProperty("ANDROID_UPLOAD_KEY_PASSWORD").get()
            } else if (gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }) {
                throw GradleException("Release signing needs ANDROID_UPLOAD_* in ~/.gradle/gradle.properties (see build.gradle.kts).")
            }
        }
    }

    buildTypes {
        debug {
            // Installs next to the production app; never overwrites it. app/src/debug/google-services.json
            // carries the matching client and app/src/debug/AndroidManifest.xml turns analytics off.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            buildConfigField("boolean", "LIFECYCLE_DEFAULT", (providers.gradleProperty("lifecycleDefault").orNull == "true").toString())
        }
        release {
            buildConfigField("boolean", "LIFECYCLE_DEFAULT", (providers.gradleProperty("lifecycleDefault").orNull ?: "true").toString())
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // Keep every language in the bundle so the per-app language setting (Android 13+) can switch to a language other than
    // the phone's languages without falling back to English. With language splits on, Play delivers only the phone's languages.
    bundle {
        language {
            enableSplit = false
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        // RatingKit-Android :lint-checks: "HTTP 500" / "HTTP $code" text in the UI is an error here, not a warning, and
        // :app:checkNoRawHttpText (part of `check`) fails the build when lint reports one. UnguardedStartActivity,
        // ExceptionMessageInUi and SilentCatchInTapHandler stay warnings (listed in lint-results-debug.html).
        error += "RawHttpTextInUi"
        // The 24 lint errors already in the app on 2026-12-31 (ImpliedQuantity in 16 translations, NewApi false positives behind
        // SDK checks, media3 opt-in, LocalContext casts, one MediaCodec flag) are recorded here so lintDebug passes and
        // any NEW error fails it. Regenerate only to drop fixed entries: ./gradlew :app:updateLintBaseline
        baseline = file("lint-baseline.xml")
    }

    testOptions {
        // Robolectric tests (screen geometry, bad states) need the merged resources.
        unitTests.isIncludeAndroidResources = true
    }
}

// UnusedLibraryActivitiesTest reads the manifest as a file; declare it so a manifest-only edit re-runs the tests.
tasks.withType<Test>().configureEach {
    inputs.file("src/main/AndroidManifest.xml").withPropertyName("appManifest")
}

// Room writes one JSON per database version here; the migration test reads them. Commit every new version.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    // RatingKit-Android bad-state kit: lint rules (UnguardedStartActivity, RawHttpTextInUi, ExceptionMessageInUi,
    // SilentCatchInTapHandler) and the BadStateMatrix test helpers.
    lintChecks(project(":lint-checks"))
    testImplementation(project(":badstate-testing"))
    // Screen geometry kit (RatingKit-Android/screengeometry): fails on a tappable or text under a system bar, or clipped text.
    // Brings Robolectric + compose ui-test-junit4 to the unit tests.
    testImplementation(project(":screengeometry"))

    // CrossPromoKit
    implementation(project(":crosspromokit"))

    // RatingKit
    implementation(project(":ratingkit"))
    implementation(project(":whatsnew"))
    implementation(project(":update"))
    implementation(project(":enjoy"))
    implementation(project(":notices")) // fix notices: "we're fixing a problem you ran into" card (off until the Worker serves notices)
    // UserSignalKit: id-free Enjoy counters (feedback/RatingCounters.kt) to app_lifecycle, same server/key as the lifecycle record
    implementation(project(":usersignal"))
    // Play requires Billing Library >= 8.0.0 for any build that declares com.android.vending.BILLING; no code calls it.
    implementation("com.android.billingclient:billing-ktx:8.0.0")

    // Compose
    val composeBom = platform("androidx.compose:compose-bom:2025.01.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // AndroidX Core
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    implementation("androidx.lifecycle:lifecycle-process:2.9.0") // ProcessLifecycleOwner: is the app on screen (transcript-ready notice)
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.navigation:navigation-compose:2.9.8") // 2.9.x fixes the NavHost predictive-back IndexOutOfBounds crash (h-9bdb8a51c1)

    // Room (database — SwiftData equivalent)
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // Hilt (dependency injection)
    implementation("com.google.dagger:hilt-android:2.53.1")
    ksp("com.google.dagger:hilt-compiler:2.53.1")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    // Media3 / ExoPlayer (audio playback)
    val media3Version = "1.6.0"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-session:$media3Version")
    // MediaSessionCompat + MediaStyle notification for Listen's headset / lock-screen controls
    implementation("androidx.media:media:1.7.0")
    implementation("androidx.media3:media3-transformer:$media3Version")

    // Google Play Billing

    // Location
    implementation("com.google.android.gms:play-services-location:21.3.0")

    // In-App Review
    implementation("com.google.android.play:review-ktx:2.0.2")

    // DataStore (UserDefaults equivalent)
    implementation("androidx.datastore:datastore-preferences:1.1.4")

    // Vosk (offline speech recognition)
    implementation("com.alphacephei:vosk-android:0.3.75")

    // sherpa-onnx: Whisper engine + speaker labels (AAR fetched by downloadSherpaOnnx)
    implementation(files(sherpaAar))

    // Unpacks the .tar.bz2 the NeMo FastConformer model is published as (Apache 2.0)
    implementation("org.apache.commons:commons-compress:1.27.1")

    // WorkManager + Hilt-Work (background upload of opt-in voice contributions)
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.hilt:hilt-work:1.2.0")
    ksp("androidx.hilt:hilt-compiler:1.2.0")

    // OkHttp (multipart upload for opt-in voice contributions)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")


    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("io.mockk:mockk:1.13.13")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0") // download engine tests (modeldl)
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3") // runs the Room migration and the DAO SQL against real SQLite on the JVM
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")

    // Google Play Install Referrer API, used once per new install by measurement/PlayReferrerSource (flag install_referrer_read).
    // Version 1.0 of this library is already in the app through the Meta SDK; its permission is already merged through Firebase.
    implementation("com.android.installreferrer:installreferrer:2.2")

    // Firebase Analytics (for Google Ads conversion tracking)
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-analytics")

    // TikTok Events SDK (install attribution & event tracking)
    implementation("com.github.tiktok:tiktok-business-android-sdk:1.6.0")

    // Meta / Facebook SDK (app events for Meta Ads attribution)
    implementation("com.facebook.android:facebook-android-sdk:17.0.1")

    // Glance App Widget
    implementation("androidx.glance:glance-appwidget:1.1.1")
    implementation("androidx.glance:glance-material3:1.1.1")
}

// RawHttpTextInUi is enforced on its own (other lint findings stay warnings). Run: ./gradlew :app:checkNoRawHttpText
val checkNoRawHttpText by tasks.registering {
    group = "verification"
    description = "Fails if lint found raw HTTP status text in the UI (RawHttpTextInUi)."
    dependsOn("lintDebug")
    val report = layout.buildDirectory.file("reports/lint-results-debug.xml")
    doLast {
        val file = report.get().asFile
        if (!file.exists()) throw GradleException("lint report missing: ${file.path}")
        val hits = Regex("id=\"RawHttpTextInUi\"").findAll(file.readText()).count()
        if (hits > 0) throw GradleException("RawHttpTextInUi: $hits place(s) show raw HTTP text to users. See ${file.path}")
        logger.lifecycle("RawHttpTextInUi: 0 findings")
    }
}
tasks.named("check") { dependsOn(checkNoRawHttpText) }
