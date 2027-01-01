package com.kreativekoala.echonote.ui.navigation

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.graphics.Brush
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import com.kreativekoala.echonote.ui.components.AskForRatingWhenSettled
import com.kreativekoala.echonote.R
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.kreativekoala.echonote.data.repository.SettingsRepository
import com.kreativekoala.echonote.service.AppOpenTracker
import com.kreativekoala.echonote.ui.consent.ConsentScreen
import com.kreativekoala.echonote.ui.organization.FolderDetailScreen
import com.kreativekoala.echonote.ui.organization.FolderViewModel
import com.kreativekoala.echonote.ui.organization.RecordingsListScreen
import com.kreativekoala.echonote.ui.organization.FoldersScreen
import com.kreativekoala.echonote.ui.organization.FavoritesScreen
import com.kreativekoala.echonote.ui.organization.RecycleBinScreen
import com.kreativekoala.echonote.ui.find.FindMode
import com.kreativekoala.echonote.ui.find.FindScope
import com.kreativekoala.echonote.ui.find.FindScreen
import com.kreativekoala.echonote.ui.find.FindViewModel
import com.kreativekoala.echonote.ui.playback.PlaybackScreen
import com.kreativekoala.echonote.ui.playback.PlayerViewModel
import com.kreativekoala.echonote.ui.recording.RecordingScreen
import com.kreativekoala.echonote.ui.settings.SettingsScreen
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch

private const val CONSENT_PREFS = "consent_prefs"
private const val KEY_CONTRIBUTION_CONSENT_SHOWN = "contribution_consent_shown"

/**
 * Asks the navigation to show something: the recorder (the widget's "Tap to record"), or what the share target
 * added — one recording's player, or (null id) the list.
 */
data class OpenRequest(val recordingId: String?, val startRecording: Boolean = false) {
    companion object {
        /** Maps a launch intent's extras to a request; null when it asks for nothing (e.g. the app icon). */
        fun fromExtras(recordingId: String?, hasRecordingId: Boolean, openList: Boolean, startRecording: Boolean): OpenRequest? = when {
            hasRecordingId -> OpenRequest(recordingId)
            openList -> OpenRequest(null)
            startRecording -> OpenRequest(null, startRecording = true)
            else -> null
        }
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface NavigationEntryPoint {
    fun appOpenTracker(): AppOpenTracker
    fun settingsRepository(): SettingsRepository
}

sealed class BottomNavItem(val route: String, val labelResId: Int, val icon: ImageVector) {
    data object Recordings : BottomNavItem("recordings", R.string.nav_recordings, Icons.Default.Mic)
    data object Folders : BottomNavItem("folders", R.string.nav_folders, Icons.Default.Folder)
    data object Favorites : BottomNavItem("favorites", R.string.nav_favorites, Icons.Default.Favorite)
    data object Settings : BottomNavItem("settings", R.string.nav_settings, Icons.Default.Settings)
}

/**
 * NavHost whose back gesture is handled here. navigation-compose 2.8.x reads `currentBackStack[size - 2]` during a predictive
 * back without checking the size, so a back stack that shrinks mid-gesture crashes with IndexOutOfBounds (ScribeAI h-9bdb8a51c1).
 * The handler is composed after NavHost, so it wins over NavHost's own. On the first tab it is off and the system handles back.
 */
@Composable
internal fun TabsNavHost(
    navController: NavHostController,
    startDestination: String,
    modifier: Modifier = Modifier,
    builder: NavGraphBuilder.() -> Unit
) {
    NavHost(navController = navController, startDestination = startDestination, modifier = modifier, builder = builder)
    val currentEntry by navController.currentBackStackEntryAsState()
    BackHandler(enabled = currentEntry != null && navController.previousBackStackEntry != null) {
        // Checked again: the stack may have shrunk since the last composition, and the first tab must never be popped.
        if (navController.previousBackStackEntry != null) navController.popBackStack()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EchoNoteNavigation(
    /** What to show as soon as nothing is being recorded (set when audio is shared into the app). */
    openRequest: OpenRequest? = null,
    onOpenRequestHandled: () -> Unit = {}
) {
    val context = LocalContext.current
    val entryPoint = remember {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            NavigationEntryPoint::class.java
        )
    }
    val appOpenTracker = entryPoint.appOpenTracker()
    val settingsRepository = entryPoint.settingsRepository()
    val coroutineScope = rememberCoroutineScope()

    // Voice-data contribution consent: shown once ever, on the SECOND app open. Gated on
    // its own SharedPreferences flag.
    val consentPrefs = remember {
        context.getSharedPreferences(CONSENT_PREFS, Context.MODE_PRIVATE)
    }
    val contributionConsentShown = remember {
        consentPrefs.getBoolean(KEY_CONTRIBUTION_CONSENT_SHOWN, false)
    }
    var showConsentScreen by remember {
        mutableStateOf(!contributionConsentShown && appOpenTracker.getOpenCount() == 2)
    }

    val navController = rememberNavController()
    val items = listOf(
        BottomNavItem.Recordings,
        BottomNavItem.Folders,
        BottomNavItem.Favorites,
        BottomNavItem.Settings
    )

    // Shared view models scoped to navigation host
    val playerViewModel: PlayerViewModel = hiltViewModel()
    val folderViewModel: FolderViewModel = hiltViewModel()
    var showRecordingSheet by remember { mutableStateOf(false) }
    // Set by the big first-run button and the sample's "Record your own": the recorder starts at once.
    var recordAutoStart by remember { mutableStateOf(false) }
    var showSample by rememberSaveable { mutableStateOf(false) }
    fun openRecorder(autoStart: Boolean) {
        recordAutoStart = autoStart
        showRecordingSheet = true
    }
    // Saveable: a rotation keeps the player (and an open Listen sheet) instead of dropping back to the list.
    var showPlaybackScreen by rememberSaveable { mutableStateOf(false) }
    var showFolderDetail by remember { mutableStateOf(false) }
    var showRecycleBin by remember { mutableStateOf(false) }
    // Find / Ask overlay. Saveable so a rotation keeps the screen; the query itself lives in the activity-scoped view model.
    val findViewModel: FindViewModel = hiltViewModel()
    var showFind by rememberSaveable { mutableStateOf(false) }
    var findRecordingId by rememberSaveable { mutableStateOf<String?>(null) }
    var findRecordingTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var findAsk by rememberSaveable { mutableStateOf(false) }
    fun openFind(recordingId: String?, title: String?, ask: Boolean) {
        findRecordingId = recordingId; findRecordingTitle = title; findAsk = ask
        findViewModel.open(FindScope(recordingId, title), if (ask) FindMode.ASK else FindMode.FIND, fresh = true)
        showFind = true
    }

    // Audio shared into the app: open it in the player. A recording in progress is never interrupted; this waits for it.
    LaunchedEffect(openRequest, showRecordingSheet) {
        val request = openRequest
        if (request != null && request.startRecording) {
            // Widget "Tap to record": open the recorder; if it is already open, there is nothing more to do.
            if (!showRecordingSheet) {
                showPlaybackScreen = false; showRecycleBin = false; showFind = false
                showRecordingSheet = true
            }
            onOpenRequestHandled()
        } else if (request != null && !showRecordingSheet) {
            showRecycleBin = false; showFind = false; showFolderDetail = false
            val id = request.recordingId
            if (id != null) {
                playerViewModel.openRecordingAt(id, null) { showPlaybackScreen = true }
            } else {
                // Several files arrived: show the list they were added to.
                showPlaybackScreen = false
                navController.navigate(BottomNavItem.Recordings.route) {
                    popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
            }
            onOpenRequestHandled()
        }
    }

    val folders by folderViewModel.folders.collectAsState()
    val folderRecordings by folderViewModel.folderRecordings.collectAsState()
    val selectedFolderName by folderViewModel.selectedFolderName.collectAsState()

    // Optional usage information (lifecycle/): which screen the person is on, as a fixed id. No-op unless the feature is on.
    com.kreativekoala.echonote.ui.lifecycle.LifecycleScreenEffect(
        route = navController.currentBackStackEntryAsState().value?.destination?.route,
        recording = showRecordingSheet, playback = showPlaybackScreen
    )

    // Recording screen as a full-screen overlay
    if (showRecordingSheet) {
        RecordingScreen(
            autoStart = recordAutoStart,
            onDismiss = { showRecordingSheet = false; recordAutoStart = false },
            // A saved recording opens in the player (paused) and its transcription starts on its own; before 1.15.22 the
            // person had to find it in the list, open it and tap Transcribe, and two in three never did.
            onSaved = { id ->
                playerViewModel.openRecordingAt(id, null, autoPlay = false) {
                    showRecycleBin = false; showFind = false; showFolderDetail = false
                    showPlaybackScreen = true
                    playerViewModel.autoTranscribe()
                }
            }
        )
        return
    }

    // Bundled sample transcript (first run): fixed text, opens offline; "Record your own" goes straight to recording.
    if (showSample) {
        com.kreativekoala.echonote.ui.firstrun.SampleTranscriptScreen(
            onBack = { showSample = false },
            onRecordOwn = { showSample = false; openRecorder(autoStart = true) }
        )
        return
    }

    // Playback screen as a full-screen overlay
    if (showPlaybackScreen) {
        PlaybackScreen(
            viewModel = playerViewModel,
            onDismiss = { showPlaybackScreen = false },
            onFindInRecording = { id, title, ask -> openFind(id, title, ask) }
        )
        return
    }

    // Recycle Bin as a full-screen overlay
    if (showRecycleBin) {
        RecycleBinScreen(onBack = { showRecycleBin = false })
        return
    }

    // Find / Ask over all transcripts (or one recording); opening a result shows the player over it, back returns here
    if (showFind) {
        LaunchedEffect(Unit) {
            // re-created after rotation or process restart: make sure the index is running
            findViewModel.open(FindScope(findRecordingId, findRecordingTitle), if (findAsk) FindMode.ASK else FindMode.FIND, fresh = false)
        }
        BackHandler { showFind = false }
        FindScreen(
            viewModel = findViewModel,
            onBack = { showFind = false },
            onOpen = { id, startMs ->
                playerViewModel.openRecordingAt(id, startMs) { showPlaybackScreen = true }
            }
        )
        return
    }

    // Folder detail screen as a full-screen overlay
    if (showFolderDetail) {
        FolderDetailScreen(
            folderName = selectedFolderName,
            recordings = folderRecordings,
            onBack = {
                showFolderDetail = false
                folderViewModel.clearSelectedFolder()
            },
            onRecordingClick = { recording ->
                playerViewModel.loadRecording(recording)
                showPlaybackScreen = true
            },
            onToggleFavorite = { recording ->
                folderViewModel.toggleFavorite(recording)
            }
        )
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            bottomBar = {
                NavigationBar {
                    val navBackStackEntry by navController.currentBackStackEntryAsState()
                    val currentDestination = navBackStackEntry?.destination
                    items.forEach { item ->
                        NavigationBarItem(
                            icon = { Icon(item.icon, contentDescription = stringResource(item.labelResId)) },
                            label = { Text(stringResource(item.labelResId)) },
                            selected = currentDestination?.hierarchy?.any { it.route == item.route } == true,
                            onClick = {
                                navController.navigate(item.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        )
                    }
                }
            }
        ) { innerPadding ->
            TabsNavHost(
                navController = navController,
                startDestination = BottomNavItem.Recordings.route,
                modifier = Modifier.padding(innerPadding)
            ) {
                composable(BottomNavItem.Recordings.route) {
                    // A transcript that finished while the user was not on it (they left the player) is asked about here.
                    val finishedTranscripts by playerViewModel.finishedTranscripts.collectAsState()
                    val playing by playerViewModel.isPlaying.collectAsState()
                    AskForRatingWhenSettled(
                        successes = finishedTranscripts,
                        ready = !showConsentScreen && !playing,
                        enjoyPlacement = com.kreativekoala.echonote.ui.components.ENJOY_PLACEMENT_LIST,
                        // Same calm list as the WhatsNew card: never over the recording sheet or the player.
                        enjoyReady = !showRecordingSheet && !showPlaybackScreen,
                    )
                    // Home for in-app updates (RatingKit-Android :update): list screen only, never while recording, playing or on
                    // consent. After a saved recording or a finished transcript, Play's update dialog may open here (behind the
                    // remote flag); otherwise the "Update available / What's new" card (the module waits about 1.5 s itself).
                    val whatsNewActivity = LocalContext.current as? androidx.activity.ComponentActivity
                    val whatsNewReady = !showConsentScreen && !playing && !showRecordingSheet && !showPlaybackScreen
                    LaunchedEffect(whatsNewReady) {
                        if (whatsNewReady && whatsNewActivity != null) {
                            com.kreativekoala.update.InAppUpdate.onHomeResumed(whatsNewActivity)
                            // Fix notice card, after the other prompts; never in a session where one of them showed (the kit enforces it).
                            com.kreativekoala.notices.Notices.maybeShow(whatsNewActivity)
                        }
                    }
                    // Leaving the list, or the recorder / player covering it, cancels this visit's pending card / Play prompt.
                    androidx.compose.runtime.DisposableEffect(whatsNewReady) {
                        onDispose { if (whatsNewReady) com.kreativekoala.update.InAppUpdate.onHomeLeft() }
                    }
                    RecordingsListScreen(
                        onRecordClick = { openRecorder(autoStart = false) },
                        onFirstRecordClick = { openRecorder(autoStart = true) },
                        onSampleClick = { showSample = true },
                        // A file picked on the first-run screen opens like a saved recording, and its transcription starts on its own.
                        onFirstRunImported = { id ->
                            playerViewModel.openRecordingAt(id, null, autoPlay = false) {
                                showRecycleBin = false; showFind = false; showFolderDetail = false
                                showPlaybackScreen = true
                                playerViewModel.autoTranscribe()
                            }
                        },
                        onRecordingClick = { recording ->
                            playerViewModel.loadRecording(recording)
                            showPlaybackScreen = true
                        },
                        folders = folders,
                        onMoveToFolder = { recording, folderId ->
                            folderViewModel.moveRecordingToFolder(recording.id, folderId)
                        },
                        onRecycleBinClick = { showRecycleBin = true },
                        onSearchTranscripts = { openFind(null, null, false) }
                    )
                }
                composable(BottomNavItem.Folders.route) {
                    FoldersScreen(
                        onFolderClick = { folder ->
                            folderViewModel.selectFolder(folder)
                            showFolderDetail = true
                        }
                    )
                }
                composable(BottomNavItem.Favorites.route) {
                    FavoritesScreen(
                        onRecordingClick = { recording ->
                            playerViewModel.loadRecording(recording)
                            showPlaybackScreen = true
                        }
                    )
                }
                composable(BottomNavItem.Settings.route) { SettingsScreen() }
            }
        }

        // Optional usage information (lifecycle/): the one-time question and the rare short question. Draws nothing while off.
        com.kreativekoala.echonote.ui.lifecycle.LifecycleDialogsHost(blocked = showConsentScreen)

        // Voice-data contribution consent: shown once ever, on the second app open.
        if (showConsentScreen) {
            ConsentScreen(
                onAccept = {
                    coroutineScope.launch { settingsRepository.setContributeVoiceData(true) }
                    consentPrefs.edit().putBoolean(KEY_CONTRIBUTION_CONSENT_SHOWN, true).apply()
                    showConsentScreen = false
                },
                onDecline = {
                    consentPrefs.edit().putBoolean(KEY_CONTRIBUTION_CONSENT_SHOWN, true).apply()
                    showConsentScreen = false
                }
            )
        }
    }
}
