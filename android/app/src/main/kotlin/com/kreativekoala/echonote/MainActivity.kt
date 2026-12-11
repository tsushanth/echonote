package com.kreativekoala.echonote

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kreativekoala.echonote.service.Funnel
import com.kreativekoala.echonote.ui.navigation.OpenRequest
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.kreativekoala.echonote.ui.navigation.EchoNoteNavigation
import com.kreativekoala.echonote.ui.theme.EchoNoteTheme
import com.kreativekoala.echonote.service.AppOpenTracker
import com.kreativekoala.echonote.service.AudioPlayerService
import com.kreativekoala.echonote.service.AudioRecorderService
import com.kreativekoala.echonote.tts.ListenController
import com.kreativekoala.echonote.ui.navigation.CONSENT_PREFS
import com.kreativekoala.echonote.ui.navigation.KEY_CONTRIBUTION_CONSENT_SHOWN
import com.kreativekoala.echonote.update.InAppUpdateManager
import com.kreativekoala.echonote.update.UpdateReadySnackbar
import com.kreativekoala.ratingkit.RatingKit
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject lateinit var recorder: AudioRecorderService
    @Inject lateinit var audioPlayer: AudioPlayerService
    @Inject lateinit var appOpenTracker: AppOpenTracker

    /** True once a Play update has downloaded and the "Update ready / Restart" bar should show. */
    private var updateReady by mutableStateOf(false)

    private val updateLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        updater.onUpdateResult(result.resultCode)
    }

    private val updater: InAppUpdateManager by lazy {
        InAppUpdateManager(
            activity = this,
            launcher = updateLauncher,
            canInterrupt = ::canInterruptForUpdate,
            onDownloaded = { updateReady = true },
        )
    }

    /**
     * False while a Play update dialog (or a restart into the update) would hurt: a recording running or paused,
     * a recording or Listen being played, the first launch, and the one-time voice-contribution consent screen.
     */
    private fun canInterruptForUpdate(): Boolean {
        if (recorder.isRecording.value) return false
        if (audioPlayer.isPlaying.value || ListenController.isActive()) return false
        val opens = appOpenTracker.getOpenCount()
        if (opens <= 1) return false
        val consentShown = getSharedPreferences(CONSENT_PREFS, MODE_PRIVATE).getBoolean(KEY_CONTRIBUTION_CONSENT_SHOWN, false)
        return consentShown || opens != 2
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    /** What the share target just added; the navigation shows it, then clears this. */
    private var openRequest by mutableStateOf<OpenRequest?>(null)

    private fun Intent.toOpenRequest(): OpenRequest? = when {
        hasExtra(EXTRA_OPEN_RECORDING_ID) -> OpenRequest(getStringExtra(EXTRA_OPEN_RECORDING_ID))
        getBooleanExtra(EXTRA_OPEN_LIST, false) -> OpenRequest(null)
        else -> null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        RatingKit.trackAppOpen(this)
        Funnel.mainOpened()
        requestPermissionsIfNeeded()
        // After a rotation or a process restart the old intent is still here; only a fresh launch may open a recording.
        if (savedInstanceState == null) openRequest = intent?.toOpenRequest()
        setContent {
            EchoNoteTheme {
                Box(Modifier.fillMaxSize()) {
                    EchoNoteNavigation(
                        openRequest = openRequest,
                        onOpenRequestHandled = { openRequest = null }
                    )
                    UpdateReadySnackbar(
                        visible = updateReady,
                        onRestart = { updateReady = false; updater.completeUpdate() },
                        onDismiss = { updateReady = false },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updater.onResume()
    }

    override fun onPause() {
        updater.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        updater.onDestroy()
        super.onDestroy()
    }

    /** The share target brings an already open app to the front with the new recording. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.toOpenRequest()?.let { openRequest = it }
    }

    companion object {
        const val EXTRA_OPEN_RECORDING_ID = "com.kreativekoala.echonote.OPEN_RECORDING_ID"
        const val EXTRA_OPEN_LIST = "com.kreativekoala.echonote.OPEN_LIST"
    }

    private fun requestPermissionsIfNeeded() {
        val permissions = mutableListOf<String>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissions.add(Manifest.permission.RECORD_AUDIO)
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permissions.isNotEmpty()) {
            permissionLauncher.launch(permissions.toTypedArray())
        }
    }
}
