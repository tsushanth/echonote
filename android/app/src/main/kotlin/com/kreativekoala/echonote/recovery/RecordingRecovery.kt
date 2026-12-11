package com.kreativekoala.echonote.recovery

import com.kreativekoala.echonote.data.local.RecordingDao
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.RecordingState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

/**
 * Finds recordings the app lost track of and puts them back in the list. Runs on every process start and never deletes audio.
 *
 * Two sources:
 *  1. Rows still marked IN_PROGRESS. A fresh process has no recorder running, so each is a recording that was interrupted
 *     (crash, force stop, low-memory kill, reboot). The file is probed: readable audio becomes RECOVERED, anything else
 *     becomes INTERRUPTED (kept and labelled). A row with no audio worth keeping (file missing or a few bytes) is removed; the
 *     file, if any, is left on disk.
 *  2. Audio files in the recordings folder that no row points to (recordings lost before rows were written at record start,
 *     or a kill in the instant between creating the file and writing the row). Each gets a new row.
 *
 * Safe to run twice: a second run finds nothing left to do.
 */
class RecordingRecovery(
    private val dao: RecordingDao,
    private val probe: AudioProbe,
    private val titleFor: (timestampMs: Long) -> String,
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() }
) {
    data class Report(val recovered: Int = 0, val interrupted: Int = 0, val dropped: Int = 0, val adopted: Int = 0) {
        val changedAnything: Boolean get() = recovered + interrupted + dropped + adopted > 0
    }

    private val mutex = Mutex()

    /**
     * @param isLive true for the file the recorder is writing right now, so a recording that has just started is not touched.
     */
    suspend fun run(recordingsDir: File, isLive: (File) -> Boolean = { false }): Report = mutex.withLock {
        var report = Report()
        for (row in dao.getInProgress()) {
            if (isLive(File(row.fileUri))) continue
            report = report.plus(resolve(row))
        }
        report.plus(adoptOrphans(recordingsDir, isLive))
    }

    /** Resolves one IN_PROGRESS row now (the recorder reported a failed stop), instead of waiting for the next launch. */
    suspend fun resolveNow(id: String): Report = mutex.withLock {
        val row = dao.getRecordingById(id)?.takeIf { it.state == RecordingState.IN_PROGRESS } ?: return@withLock Report()
        resolve(row)
    }

    private suspend fun resolve(row: Recording): Report {
        val file = File(row.fileUri)
        val size = if (file.isFile) file.length() else 0L
        if (size < MIN_AUDIO_BYTES) {
            // Nothing a person could play: no file, or a recording stopped within a moment of starting. The file (if any) stays.
            dao.deleteByIds(listOf(row.id))
            return Report(dropped = 1)
        }
        val probed = probe.durationMs(file)
        return if (probed != null) {
            dao.update(row.copy(state = RecordingState.RECOVERED, duration = probed, fileSize = size, dateModified = now()))
            Report(recovered = 1)
        } else {
            // Keep the heartbeat's duration: it is the best figure left when the file has no index to read it from.
            dao.update(row.copy(state = RecordingState.INTERRUPTED, fileSize = size, dateModified = now()))
            Report(interrupted = 1)
        }
    }

    private suspend fun adoptOrphans(dir: File, isLive: (File) -> Boolean): Report {
        val files = dir.listFiles() ?: return Report()
        // Compare by file name: unique (timestamped) and immune to a path written with a different prefix.
        val known = dao.getAllFileUris().mapTo(HashSet()) { File(it).name }
        val nowMs = now()
        var report = Report()
        for (file in files.sortedBy { it.name }) {
            if (!file.isFile || file.name in known || !isAudioName(file.name) || isEditTemp(file) || isLive(file)) continue
            val size = file.length()
            // An import or an edit in progress keeps changing the file; leave anything touched in the last minutes for next time.
            if (size < MIN_AUDIO_BYTES || nowMs - file.lastModified() < ORPHAN_GRACE_MS) continue
            val stamp = file.lastModified()
            val probed = probe.durationMs(file)
            dao.insert(
                Recording(
                    id = newId(),
                    title = titleFor(stamp),
                    dateCreated = stamp,
                    dateModified = nowMs,
                    duration = probed ?: 0L,
                    fileUri = file.absolutePath,
                    fileSize = size,
                    state = if (probed != null) RecordingState.RECOVERED else RecordingState.INTERRUPTED
                )
            )
            report = report.plus(Report(adopted = 1))
        }
        return report
    }

    private fun Report.plus(o: Report) = Report(recovered + o.recovered, interrupted + o.interrupted, dropped + o.dropped, adopted + o.adopted)

    companion object {
        /** Under this there is no speech worth a row (about a second of the lowest quality). */
        const val MIN_AUDIO_BYTES = 4096L
        const val ORPHAN_GRACE_MS = 2 * 60_000L

        private val AUDIO_EXTENSIONS = setOf("m4a", "mp4", "mp3", "wav", "ogg", "aac")
        /** Files the editor writes beside a recording while it trims or enhances; the editor renames or removes them itself. */
        private val EDIT_SUFFIXES = listOf("_trimmed", "_enhanced", "_vocals")

        fun isAudioName(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS

        fun isEditTemp(file: File): Boolean = EDIT_SUFFIXES.any { file.nameWithoutExtension.endsWith(it) }
    }
}
