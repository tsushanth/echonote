package com.kreativekoala.echonote

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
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
import com.kreativekoala.echonote.measurement.LanguageFunnel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class EchoNoteApplication : Application(), Configuration.Provider {

    @Inject lateinit var appOpenTracker: AppOpenTracker
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var entitlements: EntitlementRepository
    @Inject lateinit var settings: SettingsRepository

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        // First, so a crash while the SDKs below start is reported too. Inactive without a key and in debug or test runs.
        FailureReporter.init(this, BuildConfig.REPORTER_KEY, BuildConfig.VERSION_NAME, BuildConfig.DEBUG)
        FirebaseAnalyticsHelper.initialize(this)
        Funnel.init(this, LanguageFunnel)
        // Per-language funnel (docs/language-funnel.md): returns at once, doing nothing, unless the build has a flag address.
        LanguageFunnel.init(this, BuildConfig.FUNNEL_FLAG_URL, settings.transcriptionLanguage, appScope)
        TikTokHelper.initialize(this)
        FacebookSDKHelper.initialize(this)
        RatingKit.init(this, appId = "clearvoice", config = CLEARVOICE_RATING_CONFIG)
        appOpenTracker.incrementOpenCount()
        // Restore on launch: ask Google Play which legacy subscriptions are active. Read-only; gates nothing.
        appScope.launch { entitlements.refresh() }
    }
}
