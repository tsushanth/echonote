package com.kreativekoala.echonote.uicheck

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.kreativekoala.echonote.ui.navigation.BottomNavItem
import com.kreativekoala.echonote.ui.organization.RecordingsListScreen
import com.kreativekoala.echonote.ui.playback.PlaybackScreen
import com.kreativekoala.echonote.ui.recording.RecordingScreen
import com.kreativekoala.echonote.ui.settings.SettingsScreen
import com.kreativekoala.screengeometry.ScreenGeometryTest
import kotlinx.coroutines.flow.flowOf
import java.io.File

/*
 * Screen geometry (release-process item 6): ClearVoice's key screens rendered on the JVM with a 48 dp 3-button bar, gesture
 * insets, and dark + German + 1.3x font. Each class runs three tests (RatingKit-Android/screengeometry). A test fails when a
 * tappable or text sits under a system bar, or text is clipped. The app has no paywall (free since 1.9.3).
 * PNGs + reports: android/app/build/outputs/screen-geometry/<screen>/.
 */

/** Recordings tab on first run: big Record button, sample + pick-a-file links, first-run language card. */
class RecordingsListEmptyGeometryTest : ScreenGeometryTest() {
    override val screenName = "recordings-empty"

    @Composable override fun Screen() {
        val context = LocalContext.current
        val owner = remember { FakeViewModelOwner(context) }
        val vm = remember { recordingsListViewModel(emptyRecordings()) }
        AppFrame(owner) {
            TabFrame(BottomNavItem.Recordings) { RecordingsListScreen(onRecordClick = {}, onRecordingClick = {}, viewModel = vm) }
        }
    }
}

/** Recordings tab with recordings: rows, import + Record buttons above the bottom navigation. */
class RecordingsListGeometryTest : ScreenGeometryTest() {
    override val screenName = "recordings-list"

    @Composable override fun Screen() {
        val context = LocalContext.current
        val owner = remember { FakeViewModelOwner(context) }
        val vm = remember { recordingsListViewModel(flowOf(sampleRecordings(File(context.filesDir, "Recordings")))) }
        AppFrame(owner) {
            TabFrame(BottomNavItem.Recordings) { RecordingsListScreen(onRecordClick = {}, onRecordingClick = {}, viewModel = vm) }
        }
    }
}

/** Recorder before recording: Record button, format / quality / stereo / gain panel. */
class RecorderIdleGeometryTest : ScreenGeometryTest() {
    override val screenName = "recorder-idle"

    @Composable override fun Screen() {
        val context = LocalContext.current
        val owner = remember { FakeViewModelOwner(context) }
        val vm = remember { RecorderFakes(recording = false).viewModel(context) }
        AppFrame(owner) { RecordingScreen(onDismiss = {}, viewModel = vm) }
    }
}

/** Recorder while recording: timer, meter, pause / stop / bookmark at the bottom. */
class RecorderRecordingGeometryTest : ScreenGeometryTest() {
    override val screenName = "recorder-recording"

    @Composable override fun Screen() {
        val context = LocalContext.current
        val owner = remember { FakeViewModelOwner(context) }
        val vm = remember { RecorderFakes(recording = true).viewModel(context) }
        AppFrame(owner) { RecordingScreen(onDismiss = {}, viewModel = vm) }
    }
}

/** Player with a transcript: waveform, transport controls, speakers' paragraphs. */
class PlaybackTranscriptGeometryTest : ScreenGeometryTest() {
    override val screenName = "playback-transcript"

    @Composable override fun Screen() {
        val context = LocalContext.current
        val owner = remember { FakeViewModelOwner(context) }
        val vm = remember {
            PlayerFakes().viewModel(context).apply { loadRecording(transcribedRecording(File(context.filesDir, "Recordings")), autoPlay = false) }
        }
        AppFrame(owner) { PlaybackScreen(viewModel = vm, onDismiss = {}) }
    }
}

/** Player before transcription: "No transcript yet", language line, Transcribe this recording. */
class PlaybackNoTranscriptGeometryTest : ScreenGeometryTest() {
    override val screenName = "playback-no-transcript"

    @Composable override fun Screen() {
        val context = LocalContext.current
        val owner = remember { FakeViewModelOwner(context) }
        val vm = remember {
            PlayerFakes().viewModel(context).apply { loadRecording(untranscribedRecording(File(context.filesDir, "Recordings")), autoPlay = false) }
        }
        AppFrame(owner) { PlaybackScreen(viewModel = vm, onDismiss = {}) }
    }
}

/** Settings tab: the long scrolling list down to About / Privacy Policy (the kit scrolls to the end and checks again). */
class SettingsGeometryTest : ScreenGeometryTest() {
    override val screenName = "settings"

    @Composable override fun Screen() {
        val context = LocalContext.current
        val owner = remember { FakeViewModelOwner(context) }
        val vm = remember { settingsViewModel(context) }
        AppFrame(owner) { TabFrame(BottomNavItem.Settings) { SettingsScreen(viewModel = vm) } }
    }
}
