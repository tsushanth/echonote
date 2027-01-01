package com.kreativekoala.echonote

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.kreativekoala.echonote.recovery.RecordingJournal
import com.kreativekoala.echonote.recovery.RecordingRecovery
import com.kreativekoala.echonote.service.AppOpenTracker
import com.kreativekoala.echonote.service.CLEARVOICE_RATING_CONFIG
import com.kreativekoala.echonote.service.FacebookSDKHelper
import com.kreativekoala.echonote.service.FirebaseAnalyticsHelper
import com.kreativekoala.echonote.service.Funnel
import com.kreativekoala.echonote.service.TikTokHelper
import com.kreativekoala.ratingkit.RatingKit
import dagger.hilt.android.HiltAndroidApp
import com.kreativekoala.echonote.billing.EntitlementRepository
import com.kreativekoala.echonote.data.repository.SettingsRepository
import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason
import com.kreativekoala.echonote.diagnostics.StartupSteps
import android.os.Process
import android.os.SystemClock
import com.kreativekoala.echonote.lifecycle.LifecycleReporter
import com.kreativekoala.echonote.measurement.LanguageFunnel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import com.kreativekoala.echonote.util.Constants
import java.io.File
import javax.inject.Inject

@HiltAndroidApp
class EchoNoteApplication : Application(), Configuration.Provider {

    @Inject lateinit var appOpenTracker: AppOpenTracker
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var entitlements: EntitlementRepository
    @Inject lateinit var settings: SettingsRepository
    @Inject lateinit var recordingRecovery: RecordingRecovery
    @Inject lateinit var recordingJournal: RecordingJournal
    @Inject lateinit var liveSettings: com.kreativekoala.echonote.data.repository.LiveTranscriptSettings
    @Inject lateinit var fastModelPrefetcher: com.kreativekoala.echonote.service.FastModelPrefetcher

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        // Main-thread time per step, reported when the start is slow (diagnostics/StartupSteps.kt): a Play ANR at launch
        // (h-650ec32618) showed only that the main thread was still in onCreate, not which step had taken the time.
        val steps = StartupSteps { SystemClock.elapsedRealtime() }
        // Process start to here: bindApplication and the content providers (Firebase, Meta, WorkManager startup) run first.
        val beforeOnCreateMs = try { SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() } catch (_: Throwable) { null }
        startStartupWatchdog(steps, beforeOnCreateMs)
        super.onCreate()
        steps.mark("hilt")
        // Device facts on every UserSignalKit answer and counter (robot filtering, owner 2026-12-25). Evaluated on the sender's thread.
        com.kreativekoala.usersignal.WireExtras.supplier = { com.kreativekoala.ratingkit.DeviceTags.fields(this) }
        // First, so a crash while the SDKs below start is reported too. Inactive without a key and in debug or test runs.
        FailureReporter.init(this, BuildConfig.REPORTER_KEY, BuildConfig.VERSION_NAME, BuildConfig.DEBUG)
        steps.mark("reporter")
        FirebaseAnalyticsHelper.initialize(this)
        steps.mark("firebase")
        Funnel.init(this, LanguageFunnel)
        steps.mark("funnel")
        // Per-language funnel (docs/language-funnel.md): returns at once, doing nothing, unless the build has a flag address.
        LanguageFunnel.init(this, BuildConfig.FUNNEL_FLAG_URL, settings.transcriptionLanguage, appScope)
        steps.mark("language_funnel")
        // Optional anonymous usage information (docs/lifecycle-capture.md): returns at once unless the build has an address and a key.
        LifecycleReporter.init(this)
        steps.mark("lifecycle")
        TikTokHelper.initialize(this)
        steps.mark("tiktok")
        FacebookSDKHelper.initialize(this)
        steps.mark("facebook")
        RatingKit.init(this, appId = "clearvoice", config = CLEARVOICE_RATING_CONFIG)
        // Counters, reasons and timings only: tells us whether the review ask is ever reached.
        // Also id-free daily counters on our own server (feedback/RatingCounters.kt, app_lifecycle.prompt_counters), like the other apps.
        RatingKit.setEventListener {
            Funnel.rating(it.analyticsName, it.analyticsParams)
            com.kreativekoala.echonote.feedback.RatingCounters.onRating(it)
        }
        steps.mark("ratingkit")
        // In-app updates (RatingKit-Android :update): Play's update dialog at a calm moment (a saved recording or a finished
        // transcript, then back on the calm recordings list), behind the remote flag kreativekoala.llc/app-flags/<pkg>.json
        // (missing = off), and the "Update available / What's new" card (:whatsnew, started here): one background feed fetch,
        // silent on failure. InAppUpdate owns WhatsNew's listener; whatsnew_* and update_prompt_shown, ... (version codes and
        // surface only) go to analytics like the rating events.
        com.kreativekoala.update.InAppUpdate.init(this, com.kreativekoala.update.InAppUpdate.Config(
            whatsNewConfig = com.kreativekoala.whatsnew.WhatsNew.Config(notificationSmallIcon = R.drawable.ic_mic_notification),
            whatsNewListener = { name, params -> Funnel.rating(name, params) },
            analytics = { name, params -> Funnel.rating(name, params) },
        ))
        steps.mark("update")
        // "Enjoying ClearVoice?" (RatingKit-Android :enjoy): answers to kreativekoala.llc/api/feedback; never decides whether
        // Play's review card shows. Events (enjoy_*, never the typed text) go to analytics like the rating events.
        com.kreativekoala.enjoy.Enjoy.init(this, com.kreativekoala.enjoy.Enjoy.Config(appName = getString(R.string.app_name)))
        steps.mark("enjoy")
        // What the person just did (feedback/ActionTrail.kt): last action, outcome, error code, install hash on enjoy_* events and the
        // Yes/No post (owner 2026-12-29). Ids and codes only; the install file is read on a background thread.
        com.kreativekoala.enjoy.SessionTrail.init(this)
        com.kreativekoala.enjoy.Enjoy.setContextProvider { com.kreativekoala.echonote.feedback.ActionTrail.context() } // + last transcription length, wait, engine
        steps.mark("session_trail")
        // The ONE Enjoy listener (a second setEventListener call would replace it): analytics plus the id-free daily counters
        // (feedback/RatingCounters.kt, app_lifecycle.prompt_counters).
        com.kreativekoala.echonote.feedback.RatingCounters.init(this)
        steps.mark("counters")
        // Feature outcome counters step.<name> (feedback/FeatureEvents.kt, app_lifecycle.prompt_counters), same key and rules.
        com.kreativekoala.echonote.feedback.FeatureEvents.init(this)
        steps.mark("feature_events")
        com.kreativekoala.enjoy.Enjoy.setEventListener { name, params ->
            Funnel.rating(name, params)
            com.kreativekoala.echonote.feedback.RatingCounters.onEnjoy(name, params)
        }
        // Fix notices (RatingKit-Android :notices): "we're fixing a problem you ran into" / "it's fixed", from the fix harness via the
        // failure-reporter Worker. Inert until the Worker serves notices. Ids are hashed on the phone: the lifecycle install id.
        com.kreativekoala.notices.Notices.init(this, com.kreativekoala.notices.Notices.Config(
            appId = "clearvoice",
            ids = { listOf(LifecycleReporter.installId.value) },
            analytics = { name, params -> Funnel.rating(name, params) },
        ))
        steps.mark("notices")
        appOpenTracker.incrementOpenCount()
        steps.mark("open_count")
        // Live words ON for fresh installs of 1.15.30+ (writes once; earlier installs keep their setting).
        appScope.launch {
            liveSettings.seedDefault()
            prefetchFastModel()
        }
        // Restore on launch: ask Google Play which legacy subscriptions are active. Read-only; gates nothing.
        appScope.launch { entitlements.refresh() }
        // A new process has no recorder running, so anything still marked in progress, or any audio file with no row, is a
        // recording an earlier process lost track of. Put it back in the list. Never deletes audio; never blocks launch.
        appScope.launch {
            try {
                val recovered = recordingRecovery.run(File(filesDir, Constants.RECORDINGS_DIRECTORY), isLive = recordingJournal::isLive)
                LifecycleReporter.onRecordingsRecovered(recovered.recovered + recovered.interrupted + recovered.adopted)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Recovery is best effort; the next launch tries again.
            }
        }
        steps.mark("background_jobs")
        steps.finish()
        // Sent from a background thread; nothing more runs on the main thread for it. Null when the watchdog already reported.
        steps.slowStartContext(beforeOnCreateMs)?.let { ctx ->
            appScope.launch { FailureReporter.failure(ReportFlow.APP_START, reason = ReportReason.SLOW_START, context = ctx) }
        }
    }

    /**
     * A daemon thread that, once onCreate has run [StartupSteps.SLOW_MS] without returning, reports the step the main thread is
     * in right now. Android can kill a launch that hits an ANR before onCreate returns, and then the end-of-onCreate report
     * never goes out (h-650ec32618). Waits for the reporter to be armed; ends when onCreate returns or after a minute.
     */
    private fun startStartupWatchdog(steps: StartupSteps, beforeOnCreateMs: Long?) {
        try {
            Thread({
                try {
                    Thread.sleep(StartupSteps.SLOW_MS)
                    val giveUp = SystemClock.elapsedRealtime() + 60_000
                    while (!steps.isFinished && SystemClock.elapsedRealtime() < giveUp) {
                        if (FailureReporter.isArmed) {
                            steps.watchdogContext(beforeOnCreateMs)?.let { ctx ->
                                FailureReporter.failure(ReportFlow.APP_START, reason = ReportReason.SLOW_START, context = ctx)
                            }
                            return@Thread
                        }
                        Thread.sleep(100)
                    }
                } catch (_: Throwable) {
                    // Diagnostics only; never a reason for the start to fail.
                }
            }, "startup-watchdog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
        } catch (_: Throwable) {
        }
    }

    /**
     * Start the Fast (Vosk) model download at launch so a new user's first recording has live words and its transcript does
     * not wait for a download (2026-12-29). Only when the first transcription would download the same zip anyway, or, for
     * live words alone, on an unmetered network. Best effort; never blocks launch.
     */
    private suspend fun prefetchFastModel() {
        try {
            val language = settings.transcriptionLanguage.first()
            val engine = settings.transcriptionEngine.first()
            val fastRuns = engine == com.kreativekoala.echonote.data.model.TranscriptionEngine.FAST &&
                com.kreativekoala.echonote.service.EnginePlan.fastIsUsable(language)
            val go = com.kreativekoala.echonote.service.FastModelPrefetchCore.shouldPrefetchAtLaunch(
                hasVosk = language.hasVosk,
                onDisk = fastModelPrefetcher.isOnDisk(language),
                fastRunsTranscription = fastRuns,
                liveEnabled = liveSettings.enabled.first(),
                unmetered = fastModelPrefetcher.unmetered(),
            )
            if (go) fastModelPrefetcher.request(language)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }
}
