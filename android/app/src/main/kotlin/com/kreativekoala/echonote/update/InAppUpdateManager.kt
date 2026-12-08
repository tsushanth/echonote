package com.kreativekoala.echonote.update

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import com.kreativekoala.echonote.BuildConfig
import com.kreativekoala.echonote.service.Funnel

/**
 * Offers the Google Play in-app update (FLEXIBLE). Call [onResume] / [onPause] from the main activity and register
 * [onUpdateResult] as the result callback of an ActivityResultContracts.StartIntentSenderForResult launcher.
 *
 * Every failure (no Play, no network, a throwing call) is logged and swallowed: this must never crash or block the app.
 * Only builds installed from Google Play can be offered an update; sideloaded and debug builds do nothing.
 */
class InAppUpdateManager(
    private val activity: Activity,
    private val launcher: ActivityResultLauncher<IntentSenderRequest>,
    /** False while a prompt would hurt (recording, playback, first run). Evaluated on the main thread. */
    private val canInterrupt: () -> Boolean,
    /** An update finished downloading and [completeUpdate] will restart the app. */
    private val onDownloaded: () -> Unit,
) {
    private val prefs = activity.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private var manager: AppUpdateManager? = null
    private var listenerRegistered = false

    private val listener = InstallStateUpdatedListener { state ->
        try {
            when (state.installStatus()) {
                InstallStatus.DOWNLOADED -> {
                    Funnel.updateDownloaded()
                    if (canInterrupt()) onDownloaded()
                }
                else -> Unit
            }
        } catch (e: Exception) {
            Log.w(TAG, "install state handling failed: ${e.message}")
        }
    }

    fun onResume() {
        try {
            logCompletedIfUpdated()
            if (!installedFromPlay()) return
            val m = manager ?: AppUpdateManagerFactory.create(activity.applicationContext).also { manager = it }
            if (!listenerRegistered) {
                m.registerListener(listener)
                listenerRegistered = true
            }
            m.appUpdateInfo
                .addOnSuccessListener { info -> safely { handle(m, info) } }
                .addOnFailureListener { e -> Log.i(TAG, "update info unavailable: ${e.message}") }
        } catch (e: Exception) {
            Log.w(TAG, "update check failed: ${e.message}")
        }
    }

    fun onPause() = release()

    fun onDestroy() = release()

    private fun release() {
        try {
            if (listenerRegistered) manager?.unregisterListener(listener)
        } catch (e: Exception) {
            Log.w(TAG, "unregister failed: ${e.message}")
        }
        listenerRegistered = false
    }

    /** Restarts the app into the downloaded update. Does nothing if Play is unavailable. */
    fun completeUpdate() {
        try {
            if (!canInterrupt()) return
            manager?.completeUpdate()
        } catch (e: Exception) {
            Log.w(TAG, "completeUpdate failed: ${e.message}")
        }
    }

    /** Result of the Play update dialog. RESULT_OK = the user accepted, RESULT_CANCELED = declined, anything else = failed. */
    fun onUpdateResult(resultCode: Int) {
        try {
            if (resultCode == Activity.RESULT_OK) Funnel.updateAccepted()
            else Log.i(TAG, "update dialog result $resultCode")
        } catch (e: Exception) {
            Log.w(TAG, "update result handling failed: ${e.message}")
        }
    }

    private fun handle(m: AppUpdateManager, info: AppUpdateInfo) {
        // Downloaded earlier (or while the app was in the background): offer the restart again.
        if (info.installStatus() == InstallStatus.DOWNLOADED) {
            if (canInterrupt()) onDownloaded()
            return
        }
        val flow = UpdatePromptPolicy.chooseFlow(info.updatePriority())
        val type = if (flow == UpdateFlow.IMMEDIATE) AppUpdateType.IMMEDIATE else AppUpdateType.FLEXIBLE
        // An IMMEDIATE update the user already started must be resumed, or the app sits behind Play's screen.
        if (UpdatePromptPolicy.IMMEDIATE_ENABLED &&
            info.updateAvailability() == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS
        ) {
            start(m, info, AppUpdateType.IMMEDIATE)
            return
        }
        val now = System.currentTimeMillis()
        val go = UpdatePromptPolicy.shouldPrompt(
            installerIsPlay = true,
            updateAvailable = info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE,
            flexibleAllowed = info.isUpdateTypeAllowed(type),
            stalenessDays = info.clientVersionStalenessDays(),
            versionCode = info.availableVersionCode(),
            lastPromptedVersion = prefs.getInt(KEY_VERSION, 0),
            lastPromptedAtMillis = prefs.getLong(KEY_AT, 0L),
            nowMillis = now,
            canInterrupt = canInterrupt(),
        )
        if (!go) return
        if (start(m, info, type)) {
            prefs.edit().putInt(KEY_VERSION, info.availableVersionCode()).putLong(KEY_AT, now).apply()
            Funnel.updatePromptShown()
        }
    }

    private fun start(m: AppUpdateManager, info: AppUpdateInfo, type: Int): Boolean =
        try {
            m.startUpdateFlowForResult(info, launcher, AppUpdateOptions.newBuilder(type).build())
        } catch (e: Exception) {
            Log.w(TAG, "could not start update flow: ${e.message}")
            false
        }

    /** After Play restarts the app into the new version, the running version has reached the one we prompted for. */
    private fun logCompletedIfUpdated() {
        val prompted = prefs.getInt(KEY_VERSION, 0)
        if (prompted == 0 || BuildConfig.VERSION_CODE < prompted) return
        if (prefs.getInt(KEY_COMPLETED, 0) >= prompted) return
        prefs.edit().putInt(KEY_COMPLETED, prompted).apply()
        Funnel.updateCompleted()
    }

    private fun installedFromPlay(): Boolean {
        val pm = activity.packageManager
        val installer = try {
            if (Build.VERSION.SDK_INT >= 30) pm.getInstallSourceInfo(activity.packageName).installingPackageName
            else @Suppress("DEPRECATION") pm.getInstallerPackageName(activity.packageName)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
        return installer == UpdatePromptPolicy.PLAY_INSTALLER
    }

    private inline fun safely(block: () -> Unit) {
        try { block() } catch (e: Exception) { Log.w(TAG, "update handling failed: ${e.message}") }
    }

    private companion object {
        const val TAG = "InAppUpdate"
        const val PREFS = "in_app_update"
        const val KEY_VERSION = "last_prompted_version"
        const val KEY_AT = "last_prompted_at"
        const val KEY_COMPLETED = "completed_logged_version"
    }
}
