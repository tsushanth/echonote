package com.kreativekoala.echonote.share

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kreativekoala.echonote.service.Funnel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface ShareState {
    /** Nothing received yet. */
    data object Idle : ShareState
    data class Working(val done: Int, val total: Int) : ShareState
    /** Some or all files failed. [imported] ids are already in the list; Try again retries only the rest. */
    data class Failed(val failure: ShareFailure, val imported: List<String>, val failedCount: Int, val total: Int) : ShareState
    /** Everything is in the list. The activity moves on to the app. */
    data class Done(val ids: List<String>) : ShareState
}

@HiltViewModel
class ShareReceiverViewModel @Inject constructor(
    private val importer: SharedAudioImporter
) : ViewModel() {

    private val _state = MutableStateFlow<ShareState>(ShareState.Idle)
    val state: StateFlow<ShareState> = _state

    private var uris: List<Uri> = emptyList()
    private val imported = LinkedHashMap<Uri, String>()
    private var started = false
    private var retried = false
    private var job: Job? = null

    /** Starts once per share: a rotation re-delivers the same intent and must not import it again. */
    fun start(shared: List<Uri>, source: ShareSource) {
        if (started) return
        started = true
        uris = shared.distinct().take(ShareLimits.MAX_FILES)
        Funnel.shareTargetOpened(source.code, uris.size)
        run()
    }

    fun retry() {
        if (_state.value !is ShareState.Failed) return
        retried = true
        Funnel.shareRetried()
        run()
    }

    private fun run() {
        job?.cancel()
        if (uris.isEmpty()) {
            Funnel.shareDecode(ok = false, reason = ShareFailure.NO_AUDIO.code)
            _state.value = ShareState.Failed(ShareFailure.NO_AUDIO, emptyList(), failedCount = 1, total = 1)
            return
        }
        val todo = uris.filter { it !in imported }
        job = viewModelScope.launch {
            var firstFailure: ShareFailure? = null
            var failedNow = 0
            for (uri in todo) {
                _state.value = ShareState.Working(done = imported.size, total = uris.size)
                when (val out = importer.import(uri, index = imported.size)) {
                    is SharedAudioImporter.Outcome.Ok -> imported[uri] = out.recordingId
                    is SharedAudioImporter.Outcome.Fail -> { failedNow++; if (firstFailure == null) firstFailure = out.failure }
                }
            }
            val failure = firstFailure
            if (failure == null) {
                Funnel.shareCompleted(importedCount = imported.size, failedCount = 0, retried = retried)
                _state.value = ShareState.Done(imported.values.toList())
            } else {
                _state.value = ShareState.Failed(failure, imported.values.toList(), failedNow, uris.size)
            }
        }
    }

    /** The person chose to carry on with what did import, leaving the failed files behind. */
    fun continueWithImported(): List<String> {
        val ids = imported.values.toList()
        if (ids.isNotEmpty()) Funnel.shareCompleted(importedCount = ids.size, failedCount = uris.size - ids.size, retried = retried)
        return ids
    }
}
