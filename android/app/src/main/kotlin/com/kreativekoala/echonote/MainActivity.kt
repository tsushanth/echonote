package com.kreativekoala.echonote

import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kreativekoala.echonote.feedback.ExitFeedback
import com.kreativekoala.echonote.feedback.ExitFeedbackHost
import com.kreativekoala.echonote.feedback.QuietApology
import com.kreativekoala.echonote.feedback.QuietApologyHost
import com.kreativekoala.echonote.data.repository.RecordingRepository
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import com.kreativekoala.echonote.lifecycle.LifecycleReporter
import com.kreativekoala.echonote.service.Funnel
import com.kreativekoala.echonote.ui.navigation.OpenRequest
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.kreativekoala.echonote.ui.navigation.EchoNoteNavigation
import com.kreativekoala.echonote.ui.theme.EchoNoteTheme
import com.kreativekoala.ratingkit.RatingKit
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject lateinit var recordingRepository: RecordingRepository
    @Inject lateinit var transcriptionRunner: com.kreativekoala.echonote.service.TranscriptionRunner

    /** What the share target just added; the navigation shows it, then clears this. */
    private var openRequest by mutableStateOf<OpenRequest?>(null)

    private fun Intent.toOpenRequest(): OpenRequest? = OpenRequest.fromExtras(
        recordingId = getStringExtra(EXTRA_OPEN_RECORDING_ID),
        hasRecordingId = hasExtra(EXTRA_OPEN_RECORDING_ID),
        openList = getBooleanExtra(EXTRA_OPEN_LIST, false),
        startRecording = getBooleanExtra(EXTRA_START_RECORDING, false)
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        RatingKit.trackAppOpen(this)
        Funnel.mainOpened()
        if (savedInstanceState == null) LifecycleReporter.onSessionStart() // no-op unless the optional usage information is on
        if (savedInstanceState == null) ExitFeedback.onColdStart(this) // Settings "Send feedback" question: sends anything left queued
        if (savedInstanceState == null) QuietApology.onColdStart(this) // decides once whether the empty-transcripts apology is owed
        // A transcription the system cut short (process killed) is started again, once per recording.
        if (savedInstanceState == null) transcriptionRunner.resumeInterrupted()
        // No permission is asked at launch: the microphone is asked when Record is first tapped (RecordingScreen, 1.15.29),
        // notifications when the first recording stops, location when place tagging is turned on.
        // After a rotation or a process restart the old intent is still here; only a fresh launch may open a recording.
        if (savedInstanceState == null) openRequest = intent?.toOpenRequest()
        if (savedInstanceState == null) com.kreativekoala.echonote.service.TranscriptNotifier.onLaunchIntent(intent)
        setContent {
            EchoNoteTheme {
                EchoNoteNavigation(
                    openRequest = openRequest,
                    onOpenRequestHandled = { openRequest = null }
                )
                ExitFeedbackHost()
                QuietApologyHost(onTryAgain = { openMostRecentRecording() })
            }
        }
    }

    /** "Try again" on the apology: the newest recording, or the recordings list when there is none. */
    private fun openMostRecentRecording() {
        lifecycleScope.launch {
            val latest = try { recordingRepository.getAllRecordingsOnce().firstOrNull()?.id } catch (_: Exception) { null }
            openRequest = OpenRequest(latest)
        }
    }

    /** The share target brings an already open app to the front with the new recording. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        com.kreativekoala.echonote.service.TranscriptNotifier.onLaunchIntent(intent)
        intent.toOpenRequest()?.let { openRequest = it }
    }

    companion object {
        const val EXTRA_OPEN_RECORDING_ID = "com.kreativekoala.echonote.OPEN_RECORDING_ID"
        const val EXTRA_OPEN_LIST = "com.kreativekoala.echonote.OPEN_LIST"
        /** Set by the home-screen widget's "Tap to record": open the recorder straight away. */
        const val EXTRA_START_RECORDING = "com.kreativekoala.echonote.START_RECORDING"
    }
}
