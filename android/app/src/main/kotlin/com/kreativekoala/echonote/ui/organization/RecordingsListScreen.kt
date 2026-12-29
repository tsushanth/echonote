package com.kreativekoala.echonote.ui.organization

import com.kreativekoala.echonote.service.Funnel
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.RecordingFolder
import com.kreativekoala.echonote.ui.components.RecordingRowItem
import com.kreativekoala.echonote.ui.components.lip
import com.kreativekoala.echonote.ui.settings.FirstRunLanguageCard
import com.kreativekoala.echonote.ui.theme.*
import java.io.File
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun RecordingsListScreen(
    onRecordClick: () -> Unit,
    onRecordingClick: (Recording) -> Unit,
    folders: List<RecordingFolder> = emptyList(),
    onMoveToFolder: (Recording, String?) -> Unit = { _, _ -> },
    onRecycleBinClick: () -> Unit = {},
    onSearchTranscripts: () -> Unit = {},
    /** The big first-run Record button: opens the recorder and starts recording at once. */
    onFirstRecordClick: () -> Unit = onRecordClick,
    onSampleClick: () -> Unit = {},
    /** A file picked from the first-run screen is in the list: open it (its transcription starts on its own). */
    onFirstRunImported: (String) -> Unit = {},
    viewModel: RecordingsListViewModel = hiltViewModel()
) {
    val recordings by viewModel.recordings.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val sortOption by viewModel.sortOption.collectAsState()
    val selectedIds by viewModel.selectedIds.collectAsState()
    var showSortMenu by remember { mutableStateOf(false) }
    var showMoveSheet by remember { mutableStateOf(false) }
    var recordingToMove by remember { mutableStateOf<Recording?>(null) }
    var recordingToRename by remember { mutableStateOf<Recording?>(null) }
    var renameText by remember { mutableStateOf("") }
    val context = LocalContext.current

    val isSelectionMode = selectedIds.isNotEmpty()

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { viewModel.importFile(it) }
    }

    // First-run "Pick an audio file" (1.15.30): same importer, then the file opens like a fresh recording.
    val firstRunPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) {
            com.kreativekoala.echonote.service.Funnel.pickFileResult("first_run", "cancel")
        } else {
            viewModel.importFile(uri) { id ->
                com.kreativekoala.echonote.service.Funnel.pickFileResult("first_run", if (id != null) "ok" else "fail")
                if (id != null) onFirstRunImported(id)
            }
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) {
        viewModel.importFailures.collect { failure ->
            snackbarHostState.showSnackbar(context.getString(failure.message))
        }
    }


    // Rename dialog
    if (recordingToRename != null) {
        AlertDialog(
            onDismissRequest = {
                recordingToRename = null
                renameText = ""
            },
            title = { Text(stringResource(R.string.rename_title)) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text(stringResource(R.string.rename_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (renameText.isNotBlank()) {
                            recordingToRename?.let { viewModel.renameRecording(it, renameText.trim()) }
                            recordingToRename = null
                            renameText = ""
                        }
                    },
                    enabled = renameText.isNotBlank()
                ) {
                    Text(stringResource(R.string.rename_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    recordingToRename = null
                    renameText = ""
                }) {
                    Text(stringResource(R.string.rename_cancel))
                }
            }
        )
    }

    // Move-to-folder bottom sheet
    if (showMoveSheet && recordingToMove != null) {
        MoveToFolderSheet(
            folders = folders,
            currentFolderId = recordingToMove?.folderId,
            onFolderSelected = { folderId ->
                recordingToMove?.let { onMoveToFolder(it, folderId) }
                recordingToMove = null
            },
            onDismiss = {
                showMoveSheet = false
                recordingToMove = null
            }
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            if (isSelectionMode) {
                TopAppBar(
                    title = { Text(stringResource(R.string.recordings_selected_count, selectedIds.size)) },
                    navigationIcon = {
                        IconButton(onClick = { viewModel.clearSelection() }) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.recordings_cancel_selection))
                        }
                    },
                    actions = {
                        IconButton(onClick = { viewModel.deleteSelected() }) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = stringResource(R.string.recordings_delete_selected),
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                )
            } else {
                TopAppBar(
                    title = { Text(stringResource(R.string.recordings_title)) },
                    actions = {
                        IconButton(onClick = onSearchTranscripts) {
                            Icon(Icons.Default.Search, contentDescription = stringResource(R.string.find_open))
                        }
                        IconButton(onClick = onRecycleBinClick) {
                            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.bin_title))
                        }
                        Box {
                            IconButton(onClick = { showSortMenu = true }) {
                                Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = stringResource(R.string.recordings_sort))
                            }
                            DropdownMenu(
                                expanded = showSortMenu,
                                onDismissRequest = { showSortMenu = false }
                            ) {
                                SortOption.entries.forEach { option ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                when (option) {
                                                    SortOption.DATE -> stringResource(R.string.sort_date)
                                                    SortOption.NAME -> stringResource(R.string.sort_name)
                                                    SortOption.DURATION -> stringResource(R.string.sort_duration)
                                                    SortOption.SIZE -> stringResource(R.string.sort_size)
                                                }
                                            )
                                        },
                                        onClick = {
                                            viewModel.setSortOption(option)
                                            showSortMenu = false
                                        },
                                        trailingIcon = {
                                            if (sortOption == option) {
                                                Icon(
                                                    Icons.Default.Check,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                )
            }
        },
        floatingActionButton = {
            if (!isSelectionMode) {
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Box(modifier = Modifier.padding(bottom = 3.dp)) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .lip(CircleShape)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .then(
                                    Modifier.combinedClickable(
                                        onClick = { importLauncher.launch(arrayOf("audio/*", "video/*")) }
                                    )
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.FileUpload,
                                contentDescription = stringResource(R.string.cd_import_media),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                    // On the empty list the big centred Record button is the one to tap; a second red button would compete with it.
                    if (recordings.isNotEmpty() || searchQuery.isNotEmpty()) Box(modifier = Modifier.padding(bottom = 4.dp)) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .lip(CircleShape, color = EchoTheme.colors.recordWash, depth = 4.dp)
                                .clip(CircleShape)
                                .background(EchoTheme.colors.record)
                                .then(
                                    Modifier.combinedClickable(
                                        onClick = {
                                            com.kreativekoala.echonote.service.Funnel.recordTapped("list")
                                            if (viewModel.canCreateRecording()) onRecordClick()
                                        }
                                    )
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Mic,
                                contentDescription = stringResource(R.string.recordings_record),
                                tint = Color.White,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // Search bar
            if (!isSelectionMode) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { viewModel.setSearchQuery(it) },
                        placeholder = { Text(stringResource(R.string.recordings_search_placeholder), color = EchoTheme.colors.faint) },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { viewModel.setSearchQuery("") }) {
                                    Icon(Icons.Default.Clear, contentDescription = stringResource(R.string.recordings_clear), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(50),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                            focusedTextColor = MaterialTheme.colorScheme.onSurface,
                            unfocusedTextColor = MaterialTheme.colorScheme.onSurface
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            if (!isSelectionMode) FirstRunLanguageCard()

            if (recordings.isEmpty() && searchQuery.isEmpty()) {
                // First run / empty list (1.15.29): one big Record button that starts recording at once, and a sample transcript.
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    // The button shrinks to keep the label and both links (sample + "Pick an audio file", 1.15.30) on
                    // screen when the first-run language card (or a large font) takes the room: about 206 dp go below the
                    // button. Short screens with the card shown (S22: about 137 dp left) put the button and the two links
                    // side by side and drop the label until the card is closed. The content still scrolls as a last resort.
                    val compact = maxHeight < 256.dp
                    val buttonSize = if (compact) 64.dp else (maxHeight - 206.dp).coerceIn(56.dp, 120.dp)
                    val recordButton: @Composable () -> Unit = {
                        Box(modifier = Modifier.padding(top = 4.dp, bottom = 6.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(buttonSize)
                                    .lip(CircleShape, color = EchoTheme.colors.recordWash, depth = 6.dp)
                                    .clip(CircleShape)
                                    .background(EchoTheme.colors.record)
                                    .combinedClickable(onClick = {
                                        com.kreativekoala.echonote.service.Funnel.recordTapped("first_run")
                                        if (viewModel.canCreateRecording()) onFirstRecordClick()
                                    }),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.Default.Mic,
                                    contentDescription = stringResource(R.string.recordings_record),
                                    tint = Color.White,
                                    modifier = Modifier.size(buttonSize * 0.45f)
                                )
                            }
                        }
                    }
                    val links: @Composable () -> Unit = {
                        TextButton(onClick = onSampleClick) {
                            Text(stringResource(R.string.firstrun_see_sample))
                        }
                        TextButton(onClick = {
                            com.kreativekoala.echonote.service.Funnel.pickFileTapped("first_run")
                            if (viewModel.canCreateRecording()) firstRunPicker.launch(arrayOf("audio/*", "video/*"))
                        }) {
                            Text(stringResource(R.string.firstrun_pick_file))
                        }
                    }
                    if (compact) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.verticalScroll(rememberScrollState())
                        ) {
                            recordButton()
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(horizontalAlignment = Alignment.Start) { links() }
                        }
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(vertical = 8.dp)
                        ) {
                            recordButton()
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = stringResource(R.string.firstrun_tap_to_record),
                                style = MaterialTheme.typography.headlineMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            links()
                        }
                    }
                }
            } else if (recordings.isEmpty()) {
                // No search results
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = stringResource(R.string.recordings_no_results),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.recordings_try_different_search),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp)
                ) {
                    items(
                        items = recordings,
                        key = { it.id }
                    ) { recording ->
                        var showContextMenu by remember { mutableStateOf(false) }
                        val isSelected = selectedIds.contains(recording.id)

                        if (isSelectionMode) {
                            // Selection mode row
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                                        else MaterialTheme.colorScheme.surface
                                    )
                                    .combinedClickable(
                                        onClick = { viewModel.toggleSelection(recording.id) }
                                    )
                                    .padding(horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = isSelected,
                                    onCheckedChange = { viewModel.toggleSelection(recording.id) }
                                )
                                RecordingRowItem(
                                    recording = recording,
                                    onTap = { viewModel.toggleSelection(recording.id) },
                                    onFavoriteToggle = { viewModel.toggleFavorite(recording) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        } else {
                            val dismissState = rememberSwipeToDismissBoxState(
                                confirmValueChange = { value ->
                                    if (value == SwipeToDismissBoxValue.EndToStart) {
                                        viewModel.deleteRecording(recording)
                                        true
                                    } else false
                                }
                            )
                            SwipeToDismissBox(
                                state = dismissState,
                                backgroundContent = {
                                    val color by animateColorAsState(
                                        targetValue = when (dismissState.targetValue) {
                                            SwipeToDismissBoxValue.EndToStart -> MaterialTheme.colorScheme.error
                                            else -> Color.Transparent
                                        },
                                        label = "bg"
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(color)
                                            .padding(horizontal = 20.dp),
                                        contentAlignment = Alignment.CenterEnd
                                    ) {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = stringResource(R.string.recordings_delete),
                                            tint = Color.White
                                        )
                                    }
                                },
                                enableDismissFromStartToEnd = false
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(MaterialTheme.colorScheme.background)
                                ) {
                                    RecordingRowItem(
                                        recording = recording,
                                        onTap = { onRecordingClick(recording) },
                                        onLongPress = { showContextMenu = true },
                                        onFavoriteToggle = { viewModel.toggleFavorite(recording) }
                                    )
                                    HorizontalDivider(
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .padding(horizontal = 20.dp),
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                    DropdownMenu(
                                        expanded = showContextMenu,
                                        onDismissRequest = { showContextMenu = false },
                                        offset = DpOffset(16.dp, 0.dp)
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.context_rename)) },
                                            onClick = {
                                                showContextMenu = false
                                                renameText = recording.title
                                                recordingToRename = recording
                                            },
                                            leadingIcon = {
                                                Icon(Icons.Default.Edit, contentDescription = null)
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.context_share)) },
                                            onClick = {
                                                showContextMenu = false
                                                try {
                                                    val file = File(recording.fileUri)
                                                    // Audio removed after transcription (Settings auto-delete): nothing to share.
                                                    if (!file.exists()) { com.kreativekoala.echonote.util.UiFeedback.show(context, R.string.feedback_audio_missing); return@DropdownMenuItem }
                                                    val uri = FileProvider.getUriForFile(
                                                        context,
                                                        "${context.packageName}.fileprovider",
                                                        file
                                                    )
                                                    val intent = Intent(Intent.ACTION_SEND).apply {
                                                        type = "audio/*"
                                                        putExtra(Intent.EXTRA_STREAM, uri)
                                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                    }
                                                    Funnel.shared("recording")
                                                    com.kreativekoala.echonote.util.UiFeedback.startActivity(context, Intent.createChooser(intent, context.getString(R.string.playback_share_recording)))
                                                } catch (e: Exception) { com.kreativekoala.echonote.util.UiFeedback.failure(context, R.string.feedback_share_failed, com.kreativekoala.echonote.diagnostics.ReportFlow.SHARE_EXPORT, com.kreativekoala.echonote.diagnostics.ReportReason.EXCEPTION, e) }
                                            },
                                            leadingIcon = {
                                                Icon(Icons.Default.Share, contentDescription = null)
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.context_move_to_folder)) },
                                            onClick = {
                                                showContextMenu = false
                                                recordingToMove = recording
                                                showMoveSheet = true
                                            },
                                            leadingIcon = {
                                                Icon(Icons.Default.Folder, contentDescription = null)
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.context_select)) },
                                            onClick = {
                                                showContextMenu = false
                                                viewModel.toggleSelection(recording.id)
                                            },
                                            leadingIcon = {
                                                Icon(Icons.Default.CheckBox, contentDescription = null)
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.context_delete)) },
                                            onClick = {
                                                showContextMenu = false
                                                viewModel.deleteRecording(recording)
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Default.Delete,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.error
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
