package com.kreativekoala.echonote.uicheck

import android.Manifest
import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import com.kreativekoala.badstate.testing.BadState
import com.kreativekoala.badstate.testing.BadStateMatrix
import com.kreativekoala.badstate.testing.BadStateSubject
import com.kreativekoala.badstate.testing.RobolectricBadStates
import com.kreativekoala.badstate.testing.Visible
import com.kreativekoala.badstate.testing.VisibleLog
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason
import com.kreativekoala.echonote.service.TranscriptionRunner
import com.kreativekoala.echonote.share.ShareFailure
import com.kreativekoala.echonote.share.SharedAudioImporter
import com.kreativekoala.echonote.ui.navigation.BottomNavItem
import com.kreativekoala.echonote.ui.organization.RecordingsListScreen
import com.kreativekoala.echonote.ui.playback.PlaybackScreen
import com.kreativekoala.echonote.ui.recording.RecordingScreen
import com.kreativekoala.echonote.ui.settings.SettingsScreen
import com.kreativekoala.echonote.util.UiFeedback
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/*
 * Bad states (release-process item 7, RatingKit-Android :badstate-testing): ClearVoice's key screens driven through offline,
 * microphone / location refused for good, no app to open a link or share, empty vs failed, and cancelled. Every state except
 * CANCELLED must put something on screen (owner rule 2026-12-29: a tap must never silently do nothing). ClearVoice has no
 * accounts, so SESSION_EXPIRED does not exist here (skipped, not passed); the recordings list is local, so it has no OFFLINE.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
abstract class BadStateScreenTest {
    @get:Rule val compose = createComposeRule()

    protected val context: Context get() = RuntimeEnvironment.getApplication()
    protected val log = VisibleLog()
    protected val reported = mutableListOf<ReportReason>()
    private lateinit var oldSink: (Context, Int) -> Unit
    private lateinit var oldReport: (ReportFlow, Throwable?, ReportReason) -> Unit

    @Before fun swapFeedback() {
        RobolectricBadStates.reset()
        oldSink = UiFeedback.sink
        oldReport = UiFeedback.report
        UiFeedback.sink = { c, res -> log.message(c.getString(res)) }
        UiFeedback.report = { _, _, reason -> reported += reason }
    }

    @After fun restoreFeedback() {
        UiFeedback.sink = oldSink
        UiFeedback.report = oldReport
    }

    protected fun str(id: Int, vararg args: Any) = context.getString(id, *args)

    /** Every text on screen (dialogs and popups included), plus messages and started activities so far. */
    protected fun seen(): List<Visible> {
        compose.waitForIdle()
        for (v in RobolectricBadStates.seen()) when (v) {
            is Visible.Message -> log.message(v.text, *v.actions.toTypedArray())
            is Visible.Navigation -> log.navigated(v.destination)
            is Visible.Screen -> log.screen(v.description)
        }
        // Before setContent (a state whose act is the first render) there is no screen yet: nothing is visible.
        val texts = try {
            compose.onAllNodes(SemanticsMatcher("has text") { it.config.contains(SemanticsProperties.Text) }, useUnmergedTree = true)
                .fetchSemanticsNodes().flatMap { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { Visible.Screen(it.text) } }
        } catch (_: IllegalStateException) { emptyList() }
        return (log.all() + texts).distinct()
    }

    /** Fails with every broken state listed. */
    protected fun check(state: BadState, subject: () -> BadStateSubject) {
        val runs = BadStateMatrix(subject).assertAll(state)
        assertTrue("$state was skipped", runs.none { it.skipped })
    }

    protected fun subject(arrange: () -> Unit, act: () -> Unit, extra: () -> List<Visible> = { emptyList() }) = object : BadStateSubject {
        override fun arrange(state: BadState): Boolean { arrange(); return true }
        override fun act() { act(); compose.waitForIdle() }
        override fun visible() = seen() + extra()
        override fun reportedFailures() = reported.map { IllegalStateException(it.name) }
    }
}

/** Recorder: the microphone asked at the Record tap. */
class RecorderBadStateTest : BadStateScreenTest() {
    private fun show() {
        val vm = RecorderFakes(recording = false).viewModel(context)
        compose.setContent { AppFrame(FakeViewModelOwner(context), InstantResults.permission(false)) { RecordingScreen(onDismiss = {}, viewModel = vm) } }
    }

    private fun tapRecord() = compose.onNodeWithContentDescription(str(R.string.recordings_record)).performClick()

    /** Refused for good: the dialog says why and offers Open Settings (asking again would return at once). */
    @Test fun microphoneRefusedForGood() = check(BadState.PERMISSION_DENIED_FOREVER) {
        subject(arrange = { RobolectricBadStates.denyForever(Manifest.permission.RECORD_AUDIO); show() }, act = ::tapRecord)
    }

    /** Open Settings on a phone with no Settings page for apps: says so (it used to close the dialog and do nothing). */
    @Test fun noSettingsApp() = check(BadState.NO_HANDLER_APP) {
        subject(
            arrange = {
                RobolectricBadStates.denyForever(Manifest.permission.RECORD_AUDIO)
                show(); tapRecord(); compose.waitForIdle()
                RobolectricBadStates.noHandlerApps()
            },
            act = { compose.onNodeWithText(str(R.string.battery_opt_open_settings)).performClick() }
        )
    }
}

/** Player: Transcribe this recording, and Share. */
class PlaybackBadStateTest : BadStateScreenTest() {
    private val fakes = PlayerFakes()
    private val dir get() = File(context.filesDir, "Recordings")
    private lateinit var vm: com.kreativekoala.echonote.ui.playback.PlayerViewModel

    private fun show(recording: com.kreativekoala.echonote.data.model.Recording = untranscribedRecording(dir)) {
        vm = fakes.viewModel(context).apply { loadRecording(recording, autoPlay = false) }
        compose.setContent { AppFrame(FakeViewModelOwner(context)) { PlaybackScreen(viewModel = vm, onDismiss = {}) } }
    }

    private fun failWith(message: String, quiet: Boolean = false) {
        fakes.onStart = { id -> fakes.outcomes.tryEmit(TranscriptionRunner.Outcome.Failed(id, message, quiet)) }
    }

    private fun tapTranscribe() = compose.onNodeWithText(str(R.string.transcript_transcribe_this)).performScrollTo().performClick()

    private fun spinner(): List<Visible> = if (vm.isTranscribing.value) listOf(Visible.Screen("loading transcription")) else emptyList()

    /** The first model download needs the internet: the error card says to check the connection. */
    @Test fun offline() = check(BadState.OFFLINE) {
        subject(arrange = { failWith(str(R.string.err_model_load)); show() }, act = ::tapTranscribe, extra = ::spinner)
    }

    /** An unexpected failure: the generic message (TranscriptionService no longer shows the exception's own text). */
    @Test fun failed() = check(BadState.ERROR) {
        subject(arrange = { failWith(str(R.string.err_transcription_failed, str(R.string.err_unknown))); show() }, act = ::tapTranscribe, extra = ::spinner)
    }

    /** Nothing to transcribe: "No speech detected", which must not read like a failure of the app. */
    @Test fun noSpeech() = check(BadState.EMPTY) {
        subject(arrange = { failWith(str(R.string.err_no_speech)); show() }, act = ::tapTranscribe, extra = ::spinner)
    }

    /** A run cancelled with the screen (no outcome comes back): no error card, no spinner left, nothing reported. */
    @Test fun cancelled() = check(BadState.CANCELLED) {
        subject(arrange = { show() }, act = ::tapTranscribe, extra = ::spinner)
    }

    /** Share with no app that takes audio: a message, not a dead button. */
    @Test fun shareWithNoApp() = check(BadState.NO_HANDLER_APP) {
        subject(arrange = { show(transcribedRecording(dir)); RobolectricBadStates.noHandlerApps() },
            act = { compose.onNodeWithContentDescription(str(R.string.playback_share)).performClick() })
    }
}

/** Recordings tab: first run, import, share from the row menu. */
class RecordingsListBadStateTest : BadStateScreenTest() {
    private val importer = mockk<SharedAudioImporter>(relaxed = true)
    private val dir get() = File(context.filesDir, "Recordings")

    private fun show(recordings: List<com.kreativekoala.echonote.data.model.Recording>, results: InstantResults? = null) {
        val vm = recordingsListViewModel(flowOf(recordings), importer)
        compose.setContent {
            AppFrame(FakeViewModelOwner(context), results) {
                TabFrame(BottomNavItem.Recordings) { RecordingsListScreen(onRecordClick = {}, onRecordingClick = {}, viewModel = vm) }
            }
        }
    }

    /** No recordings yet: the first-run screen (Tap to record, sample, pick a file), not a blank list. */
    @Test fun empty() = check(BadState.EMPTY) {
        subject(arrange = {}, act = { show(emptyList()) })
    }

    /** An imported file that cannot be read: the snackbar says why and nothing is added. */
    @Test fun importFails() = check(BadState.ERROR) {
        subject(
            arrange = {
                coEvery { importer.import(any(), any()) } returns SharedAudioImporter.Outcome.Fail(ShareFailure.UNREADABLE)
                show(sampleRecordings(dir), InstantResults.file(Uri.parse("content://media/external/audio/1")))
            },
            act = { compose.onNodeWithContentDescription(str(R.string.cd_import_media)).performClick() }
        )
    }

    /** The user backs out of the first-run file picker: no message, nothing imported, nothing reported. */
    @Test fun pickerCancelled() {
        check(BadState.CANCELLED) {
            subject(arrange = { show(emptyList(), InstantResults.file(null)) },
                act = { compose.onNodeWithText(str(R.string.firstrun_pick_file)).performScrollTo().performClick() })
        }
        coVerify(exactly = 0) { importer.import(any(), any()) }
    }

    /** Share from a row's menu with no app that takes audio: a message. */
    @Test fun shareWithNoApp() = check(BadState.NO_HANDLER_APP) {
        val recordings = sampleRecordings(dir)
        subject(
            arrange = {
                show(recordings)
                compose.onNodeWithText(recordings[0].title).performSemanticsAction(SemanticsActions.OnLongClick)
                compose.waitForIdle()
                RobolectricBadStates.noHandlerApps()
            },
            act = { compose.onNodeWithText(str(R.string.context_share)).performClick() }
        )
    }
}

/** Settings: links out, and place tagging (location asked when switched on). */
class SettingsBadStateTest : BadStateScreenTest() {
    private fun show() {
        val vm = settingsViewModel(context)
        compose.setContent {
            AppFrame(FakeViewModelOwner(context), InstantResults.permission(false)) { TabFrame(BottomNavItem.Settings) { SettingsScreen(viewModel = vm) } }
        }
    }

    /** The switch in the same row as [label]. */
    private fun switchNear(label: String): SemanticsMatcher {
        val textNode = compose.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode()
        var n: SemanticsNode? = textNode.parent
        while (n != null) {
            val toggle = descendants(n).firstOrNull { it.config.contains(SemanticsProperties.ToggleableState) }
            if (toggle != null) return SemanticsMatcher("node ${toggle.id}") { it.id == toggle.id }
            n = n.parent
        }
        error("no switch near \"$label\"")
    }

    private fun descendants(n: SemanticsNode): List<SemanticsNode> = n.children.flatMap { listOf(it) + descendants(it) }

    /** Privacy Policy with no browser: a message. */
    @Test fun privacyPolicyWithNoBrowser() = check(BadState.NO_HANDLER_APP) {
        subject(arrange = { show(); RobolectricBadStates.noHandlerApps() },
            act = { compose.onNodeWithText(str(R.string.settings_privacy_policy)).performScrollTo().performClick() })
    }

    /** Location refused for good: the switch stays off and the message says where to turn it on (Settings). */
    @Test fun locationRefusedForGood() = check(BadState.PERMISSION_DENIED_FOREVER) {
        subject(
            arrange = {
                RobolectricBadStates.denyForever(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
                show()
            },
            act = {
                val label = str(R.string.settings_auto_tag_location)
                compose.onNodeWithText(label).performScrollTo()
                compose.onNode(switchNear(label), useUnmergedTree = true).performClick()
            }
        )
    }
}

