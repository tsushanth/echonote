package com.kreativekoala.echonote.recovery

import com.kreativekoala.echonote.data.local.RecordingDao
import com.kreativekoala.echonote.data.model.AudioFormat
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.RecordingQuality
import com.kreativekoala.echonote.data.model.RecordingState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Keeps the database one step ahead of the recorder, so a recording is never only a file.
 *
 * - [begin] writes the row (IN_PROGRESS, hidden from lists) as soon as the recorder is running.
 * - While recording, a heartbeat records the current duration and file size every few seconds, so even a file that cannot be
 *   read afterwards still shows how long it ran.
 * - [complete] turns the row into a normal recording the moment the recorder stops, before the name dialog appears. The dialog
 *   only renames it; Discard is the one action that deletes it.
 *
 * Work runs on the application scope, in order, so leaving the screen or a fast stop can neither cancel nor reorder it.
 * Database errors are swallowed: they must never stop a recording, and the launch-time scan still finds the file.
 */
class RecordingJournal(
    private val dao: RecordingDao,
    private val scope: CoroutineScope,
    private val recovery: RecordingRecovery,
    private val heartbeatMs: Long = HEARTBEAT_MS,
    private val now: () -> Long = System::currentTimeMillis,
    /** Called after a recording becomes visible, is renamed or is discarded (refreshes the home-screen widget). */
    private val onListChanged: () -> Unit = {}
) {
    private val work = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private var heartbeat: Job? = null

    @Volatile private var activeId: String? = null
    @Volatile private var activePath: String? = null
    /** The recording that has stopped and is waiting for its name. */
    @Volatile private var namingId: String? = null

    init {
        scope.launch { for (job in work) { try { job() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) {} } }
    }

    /** True for the file being recorded now; the launch-time scan must leave it alone. */
    fun isLive(file: File): Boolean = activePath?.let { it == file.absolutePath } ?: false

    /** Id of the row for the recording in progress, or null when nothing is being recorded. */
    val currentId: String? get() = activeId

    fun begin(
        filePath: String,
        title: String,
        format: AudioFormat,
        quality: RecordingQuality,
        isStereo: Boolean,
        elapsedMs: () -> Long
    ) {
        val stamp = now()
        val row = Recording(
            title = title, dateCreated = stamp, dateModified = stamp, fileUri = filePath,
            audioFormat = format, quality = quality, isStereo = isStereo, state = RecordingState.IN_PROGRESS
        )
        activeId = row.id
        activePath = filePath
        namingId = null
        work.trySend { dao.insert(row) }
        heartbeat?.cancel()
        heartbeat = scope.launch {
            while (isActive) {
                delay(heartbeatMs)
                val size = File(filePath).length()
                val elapsed = elapsedMs()
                work.trySend { dao.touchInProgress(row.id, elapsed, size, now()) }
            }
        }
    }

    /** The recorder stopped cleanly: the row becomes a finished recording right away. */
    fun complete(durationMs: Long, fileSize: Long) {
        val id = activeId ?: return
        endSession()
        namingId = id
        work.trySend {
            val row = dao.getRecordingById(id) ?: return@trySend
            dao.update(row.copy(state = RecordingState.COMPLETE, duration = durationMs, fileSize = fileSize, dateModified = now()))
            onListChanged()
        }
    }

    /** The recorder failed to stop: resolve the row now (readable audio is recovered, anything else is kept and labelled). */
    fun interrupted() {
        val id = activeId ?: return
        endSession()
        work.trySend { recovery.resolveNow(id); onListChanged() }
    }

    /** The user named the recording in the dialog. Falls back to inserting the row if it never reached the database. */
    /**
     * Names the stopped recording. The returned value completes with the id of the row that holds it once the write is done
     * (still with that id if the write failed), so the caller can open it.
     */
    fun name(fallback: Recording, title: String, locationName: String?): Deferred<String> {
        val id = namingId
        namingId = null
        val done = CompletableDeferred<String>()
        val queued = work.trySend {
            try {
                val row = id?.let { dao.getRecordingById(it) }
                if (row != null) dao.update(row.copy(title = title, locationName = locationName ?: row.locationName, dateModified = now()))
                else dao.insert(fallback.copy(title = title, locationName = locationName))
                onListChanged()
            } finally {
                done.complete(id ?: fallback.id)
            }
        }
        if (!queued.isSuccess) done.complete(id ?: fallback.id)
        return done
    }

    /** The user chose Discard (or cancelled the recording): remove the row; the caller removes the file. */
    fun discard() {
        val id = namingId ?: activeId ?: return
        namingId = null
        endSession()
        work.trySend { dao.deleteByIds(listOf(id)); onListChanged() }
    }

    private fun endSession() {
        heartbeat?.cancel()
        heartbeat = null
        activeId = null
        activePath = null
    }

    companion object {
        const val HEARTBEAT_MS = 5_000L
    }
}
