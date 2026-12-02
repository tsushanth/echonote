package com.kreativekoala.echonote

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kreativekoala.echonote.service.Funnel
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.kreativekoala.echonote.ui.navigation.EchoNoteNavigation
import com.kreativekoala.echonote.ui.theme.EchoNoteTheme
import com.kreativekoala.ratingkit.RatingKit
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    /** A recording the share target just added; the navigation opens it, then clears this. */
    private var openRecordingId by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        RatingKit.trackAppOpen(this)
        Funnel.mainOpened()
        requestPermissionsIfNeeded()
        // After a rotation or a process restart the old intent is still here; only a fresh launch may open a recording.
        if (savedInstanceState == null) openRecordingId = intent?.getStringExtra(EXTRA_OPEN_RECORDING_ID)
        setContent {
            EchoNoteTheme {
                EchoNoteNavigation(
                    openRecordingId = openRecordingId,
                    onOpenRecordingHandled = { openRecordingId = null }
                )
            }
        }
    }

    /** The share target brings an already open app to the front with the new recording. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(EXTRA_OPEN_RECORDING_ID)?.let { openRecordingId = it }
    }

    companion object {
        const val EXTRA_OPEN_RECORDING_ID = "com.kreativekoala.echonote.OPEN_RECORDING_ID"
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
