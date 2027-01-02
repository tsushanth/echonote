package com.kreativekoala.echonote.uicheck

import com.kreativekoala.echonote.ui.components.OneLineLabel
import com.kreativekoala.echonote.ui.components.navBarLabelSlot
import android.content.Context
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.TranscriptSegment
import com.kreativekoala.echonote.data.model.toJson
import com.kreativekoala.echonote.data.repository.LiveTranscriptSettings
import com.kreativekoala.echonote.data.repository.RecordingRepository
import com.kreativekoala.echonote.data.repository.SettingsRepository
import com.kreativekoala.echonote.recovery.RecordingJournal
import com.kreativekoala.echonote.service.AudioEditorService
import com.kreativekoala.echonote.service.AudioPlayerService
import com.kreativekoala.echonote.service.AudioRecorderService
import com.kreativekoala.echonote.service.LiveTranscriber
import com.kreativekoala.echonote.service.LiveTranscriptState
import com.kreativekoala.echonote.service.LocationService
import com.kreativekoala.echonote.service.PlaybackPositionStore
import com.kreativekoala.echonote.service.PremiumManager
import com.kreativekoala.echonote.service.TranscriptionRunner
import com.kreativekoala.echonote.service.TranscriptionService
import com.kreativekoala.echonote.service.summary.SummaryManager
import com.kreativekoala.echonote.service.summary.SummaryUiState
import com.kreativekoala.echonote.share.SharedAudioImporter
import com.kreativekoala.echonote.ui.navigation.BottomNavItem
import com.kreativekoala.echonote.ui.organization.RecordingsListViewModel
import com.kreativekoala.echonote.ui.playback.PlayerViewModel
import com.kreativekoala.echonote.ui.recording.RecordingViewModel
import com.kreativekoala.echonote.ui.settings.LanguageChoiceViewModel
import com.kreativekoala.echonote.ui.settings.LiveTranscriptSettingViewModel
import com.kreativekoala.echonote.ui.settings.SettingsViewModel
import com.kreativekoala.echonote.ui.theme.EchoNoteTheme
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import java.io.File

/*
 * Fakes for rendering ClearVoice screens on the JVM (screen geometry + bad-state tests). The screens take Hilt view models;
 * here each view model is built by hand with real settings (DataStore on Robolectric) and mocked services, so nothing
 * touches the microphone, the player, the network or Room.
 */

/** Three recordings of different lengths; one has a transcript. */
fun sampleRecordings(dir: File): List<Recording> {
    val now = 1_767_000_000_000L
    return listOf(
        Recording(id = "r1", title = "Team standup: launch checklist and owners", dateCreated = now, duration = 754_000,
            fileUri = audioFile(dir, "r1").path, fileSize = 1_800_000, transcript = SAMPLE_TEXT, isFavorite = true),
        Recording(id = "r2", title = "Interview with the plumber about the boiler", dateCreated = now - 86_400_000, duration = 2_410_000,
            fileUri = audioFile(dir, "r2").path, fileSize = 5_200_000, locationName = "Kraków"),
        Recording(id = "r3", title = "Voice memo", dateCreated = now - 3 * 86_400_000, duration = 18_000,
            fileUri = audioFile(dir, "r3").path, fileSize = 40_000),
    )
}

const val SAMPLE_TEXT = "Okay so the plan for this week is to finish the launch checklist, confirm the owners for each item " +
    "and send the summary to the whole team by Thursday. Maria will take the store listing and Tom the release notes."

fun sampleSegments(): List<TranscriptSegment> {
    var t = 0L
    return SAMPLE_TEXT.split(' ').mapIndexed { i, w ->
        val seg = TranscriptSegment(w, t, t + 350, speaker = if (i < 22) 0 else 1)
        t += 400
        seg
    }
}

/** A recording with word timings, as the player shows it after transcription. */
fun transcribedRecording(dir: File) = Recording(
    id = "rt", title = "Team standup: launch checklist and owners", duration = 754_000, fileUri = audioFile(dir, "rt").path,
    fileSize = 1_800_000, transcript = SAMPLE_TEXT, transcriptSegmentsJson = sampleSegments().toJson()
)

fun untranscribedRecording(dir: File) = Recording(
    id = "ru", title = "Interview with the plumber about the boiler", duration = 2_410_000, fileUri = audioFile(dir, "ru").path,
    fileSize = 5_200_000
)

private fun audioFile(dir: File, name: String): File =
    File(dir, "$name.m4a").apply { if (!exists()) { parentFile?.mkdirs(); writeBytes(ByteArray(16)) } }

// ---- view models ----

fun recordingsListViewModel(recordings: Flow<List<Recording>>, importer: SharedAudioImporter = mockk(relaxed = true)): RecordingsListViewModel {
    val repo = mockk<RecordingRepository>(relaxed = true)
    every { repo.getAllRecordings() } returns recordings
    val premium = mockk<PremiumManager>(relaxed = true)
    every { premium.canCreateRecording(any()) } returns true
    return RecordingsListViewModel(repo, premium, importer)
}

class RecorderFakes(recording: Boolean) {
    val isRecording = MutableStateFlow(recording)
    val service = mockk<AudioRecorderService>(relaxed = true).also {
        every { it.isRecording } returns isRecording
        every { it.isPaused } returns MutableStateFlow(false)
        every { it.currentAmplitude } returns MutableStateFlow(0.4f)
        every { it.elapsedTimeMs } returns MutableStateFlow(if (recording) 83_000L else 0L)
        every { it.meterLevels } returns MutableStateFlow(if (recording) List(40) { i -> (i % 7) / 7f } else emptyList())
    }

    fun viewModel(context: Context): RecordingViewModel {
        val live = mockk<LiveTranscriber>(relaxed = true)
        every { live.state } returns MutableStateFlow(LiveTranscriptState())
        return RecordingViewModel(
            context, service, mockk<LocationService>(relaxed = true), SettingsRepository(context), live,
            LiveTranscriptSettings(context), mockk<RecordingJournal>(relaxed = true), mockk<RecordingRepository>(relaxed = true)
        )
    }
}

class PlayerFakes {
    val outcomes = MutableSharedFlow<TranscriptionRunner.Outcome>(extraBufferCapacity = 8)
    val runningId = MutableStateFlow<String?>(null)
    /** What a tap on Transcribe does: by default nothing comes back (a cancelled run emits no outcome). */
    var onStart: (String) -> Unit = {}

    val runner = mockk<TranscriptionRunner>(relaxed = true).also {
        every { it.outcomes } returns outcomes
        every { it.runningId } returns runningId
        every { it.start(any(), any(), any(), any()) } answers { onStart(firstArg()) }
    }

    fun viewModel(context: Context): PlayerViewModel {
        val player = mockk<AudioPlayerService>(relaxed = true)
        every { player.isPlaying } returns MutableStateFlow(false)
        every { player.currentPositionMs } returns MutableStateFlow(161_000L)
        every { player.durationMs } returns MutableStateFlow(754_000L)
        every { player.playbackSpeed } returns MutableStateFlow(1.0f)
        every { player.skipSilence } returns MutableStateFlow(false)
        every { player.generateWaveformData(any(), any()) } returns FloatArray(200) { i -> ((i * 37) % 100) / 100f }
        val service = mockk<TranscriptionService>(relaxed = true)
        every { service.isTranscribing } returns MutableStateFlow(false)
        every { service.progress } returns MutableStateFlow(0f)
        every { service.statusMessage } returns MutableStateFlow(null)
        every { service.partialTranscript } returns MutableStateFlow("")
        val summary = mockk<SummaryManager>(relaxed = true)
        coEvery { summary.loadStored(any(), any()) } returns SummaryUiState.None
        return PlayerViewModel(
            context, player, mockk<RecordingRepository>(relaxed = true), service, runner, mockk<AudioEditorService>(relaxed = true),
            SettingsRepository(context), summary, PlaybackPositionStore(context)
        )
    }
}

fun settingsViewModel(context: Context): SettingsViewModel {
    val repo = mockk<RecordingRepository>(relaxed = true)
    coEvery { repo.getAllRecordingsOnce() } returns emptyList()
    return SettingsViewModel(context, SettingsRepository(context), repo)
}

// ---- composition helpers ----

/**
 * Stands in for Hilt inside the screens: composables that call hiltViewModel() for a small view model (the first-run language
 * card, the live-transcript switch) find one already in this store under the default key, built here. Not a
 * HasDefaultViewModelProviderFactory on purpose: hiltViewModel() would then wrap it in Hilt's factory, which needs a Hilt activity.
 */
class FakeViewModelOwner(context: Context) : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    init {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T = when (modelClass) {
                LanguageChoiceViewModel::class.java -> LanguageChoiceViewModel(context, SettingsRepository(context))
                LiveTranscriptSettingViewModel::class.java -> LiveTranscriptSettingViewModel(LiveTranscriptSettings(context))
                else -> error("No fake for ${modelClass.name}")
            } as T
        }
        val provider = ViewModelProvider.create(viewModelStore, factory)
        provider[LanguageChoiceViewModel::class]
        provider[LiveTranscriptSettingViewModel::class]
    }
}

/**
 * Answers every activity-result launch (permission dialog, file picker) at once with [answer], like the system would after
 * the user chose. Return null to answer "cancelled" (no file, permission refused).
 */
class InstantResults(private val answer: (ActivityResultContract<*, *>, Any?) -> Any?) : ActivityResultRegistryOwner {
    val launched = mutableListOf<Any?>()
    override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            launched += input
            @Suppress("UNCHECKED_CAST")
            dispatchResult(requestCode, answer(contract, input) as O)
        }
    }

    companion object {
        fun permission(granted: Boolean) = InstantResults { _, _ -> granted }
        fun file(uri: Uri?) = InstantResults { _, _ -> uri }
    }
}

/** The app theme plus the fakes; [results] answers launches (default: every permission refused, every picker cancelled). */
@Composable
fun AppFrame(owner: ViewModelStoreOwner, results: ActivityResultRegistryOwner? = null, content: @Composable () -> Unit) {
    val r = results ?: InstantResults { c, _ -> if (c is androidx.activity.result.contract.ActivityResultContracts.RequestPermission) false else null }
    CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalActivityResultRegistryOwner provides r) {
        EchoNoteTheme { content() }
    }
}

/** The bottom navigation the tab screens sit in (EchoNoteNavigation): same NavigationBar, same padding. */
@Composable
fun TabFrame(selected: BottomNavItem, content: @Composable () -> Unit) {
    val items = listOf(BottomNavItem.Recordings, BottomNavItem.Folders, BottomNavItem.Favorites, BottomNavItem.Settings)
    Scaffold(
        bottomBar = {
            androidx.compose.foundation.layout.BoxWithConstraints { val barWidth = maxWidth
            NavigationBar {
                items.forEach { item ->
                    NavigationBarItem(
                        icon = { Icon(item.icon, contentDescription = stringResource(item.labelResId)) },
                        label = { OneLineLabel(stringResource(item.labelResId), slotWidth = navBarLabelSlot(barWidth, items.size)) },
                        selected = item == selected,
                        onClick = {}
                    )
                }
            }
            }
        }
    ) { inner -> androidx.compose.foundation.layout.Box(Modifier.padding(inner)) { content() } }
}

fun emptyRecordings(): Flow<List<Recording>> = flowOf(emptyList())
