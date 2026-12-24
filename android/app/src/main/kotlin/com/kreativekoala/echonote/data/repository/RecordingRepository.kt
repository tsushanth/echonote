package com.kreativekoala.echonote.data.repository

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import com.kreativekoala.echonote.data.local.BookmarkDao
import com.kreativekoala.echonote.data.local.RecordingDao
import com.kreativekoala.echonote.data.model.Bookmark
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.service.PlaybackPositionStore
import com.kreativekoala.echonote.service.summary.SummaryStore
import com.kreativekoala.echonote.ui.widget.WidgetRefresher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RecordingRepository @Inject constructor(
    private val recordingDao: RecordingDao,
    private val bookmarkDao: BookmarkDao,
    private val summaryStore: SummaryStore,
    private val positionStore: PlaybackPositionStore,
    @ApplicationContext private val context: Context
) {
    private fun refreshWidget() = WidgetRefresher.refresh(context)

    fun getAllRecordings(): Flow<List<Recording>> = recordingDao.getAllRecordings()

    fun getFavoriteRecordings(): Flow<List<Recording>> = recordingDao.getFavoriteRecordings()

    fun getRecordingsByFolder(folderId: String): Flow<List<Recording>> =
        recordingDao.getRecordingsByFolder(folderId)

    fun searchRecordings(query: String): Flow<List<Recording>> =
        recordingDao.searchRecordings(query)

    suspend fun getRecordingById(id: String): Recording? = recordingDao.getRecordingById(id)

    /** A new recording copied from another (the editor's vocals layer) carries its folder, which may be gone by now. */
    suspend fun insertRecording(recording: Recording) {
        try {
            recordingDao.insert(recording)
        } catch (e: SQLiteConstraintException) {
            if (recording.folderId == null) throw e
            recordingDao.insert(recording.copy(folderId = null))
        }
        refreshWidget()
    }

    /**
     * Screens hold a copy of the recording and write it back later (after a transcription, a rename, a star). If its folder
     * was deleted in between, the copy still names that folder and the database refuses the row, which crashed the app and
     * lost the change. The change is then saved without the folder, as deleting a folder does for its recordings.
     */
    suspend fun updateRecording(recording: Recording) {
        try {
            recordingDao.update(recording)
        } catch (e: SQLiteConstraintException) {
            if (recording.folderId == null) throw e
            recordingDao.update(recording.copy(folderId = null))
        }
    }

    suspend fun deleteRecording(recording: Recording) {
        updateRecording(recording.copy(deletedAt = System.currentTimeMillis()))
        refreshWidget()
    }

    suspend fun deleteRecordingsByIds(ids: List<String>) {
        val now = System.currentTimeMillis()
        val recordings = ids.mapNotNull { recordingDao.getRecordingById(it) }
        recordings.forEach { rec ->
            updateRecording(rec.copy(deletedAt = now))
        }
        refreshWidget()
    }

    fun getDeletedRecordings(): Flow<List<Recording>> = recordingDao.getDeletedRecordings()

    suspend fun restoreRecording(recording: Recording) {
        updateRecording(recording.copy(deletedAt = null))
        refreshWidget()
    }

    suspend fun permanentlyDelete(recording: Recording) {
        try { File(recording.fileUri).delete() } catch (_: Exception) {}
        summaryStore.delete(recording.id)
        positionStore.clear(recording.id)
        recordingDao.delete(recording)
        refreshWidget()
    }

    suspend fun emptyTrash() {
        val deletedSnapshot = recordingDao.getDeletedRecordingsOnce()
        deletedSnapshot.forEach { rec ->
            try { File(rec.fileUri).delete() } catch (_: Exception) {}
            summaryStore.delete(rec.id)
            positionStore.clear(rec.id)
        }
        recordingDao.purgeOldDeleted(Long.MAX_VALUE)
    }

    fun getBookmarksForRecording(recordingId: String): Flow<List<Bookmark>> =
        bookmarkDao.getBookmarksForRecording(recordingId)

    suspend fun addBookmark(bookmark: Bookmark) = bookmarkDao.insert(bookmark)

    suspend fun deleteBookmark(bookmark: Bookmark) = bookmarkDao.delete(bookmark)

    suspend fun getAllRecordingsOnce(): List<Recording> = recordingDao.getAllRecordingsOnce()

    fun getRecordingCountForFolder(folderId: String): Flow<Int> =
        recordingDao.getRecordingCountForFolder(folderId)

    fun getTotalDurationForFolder(folderId: String): Flow<Long> =
        recordingDao.getTotalDurationForFolder(folderId)
}
