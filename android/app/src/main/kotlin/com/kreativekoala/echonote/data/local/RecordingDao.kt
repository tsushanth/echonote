package com.kreativekoala.echonote.data.local

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.kreativekoala.echonote.data.model.Recording
import kotlinx.coroutines.flow.Flow

/** Just what the transcript search index needs, so indexing never loads waveforms or other blobs. */
data class TranscriptIndexRow(
    val id: String,
    val title: String,
    val dateCreated: Long,
    val transcript: String?,
    val transcriptSegmentsJson: String?
)

@Dao
interface RecordingDao {

    @Query(
        "SELECT id, title, dateCreated, transcript, transcriptSegmentsJson FROM recordings " +
            "WHERE deletedAt IS NULL AND transcript IS NOT NULL AND transcript != '' ORDER BY dateCreated DESC"
    )
    fun transcriptIndexRows(): Flow<List<TranscriptIndexRow>>

    @Query("SELECT * FROM recordings WHERE deletedAt IS NULL AND state != 'IN_PROGRESS' ORDER BY dateCreated DESC")
    fun getAllRecordings(): Flow<List<Recording>>

    @Query("SELECT * FROM recordings WHERE deletedAt IS NULL AND state != 'IN_PROGRESS' AND isFavorite = 1 ORDER BY dateCreated DESC")
    fun getFavoriteRecordings(): Flow<List<Recording>>

    @Query("SELECT * FROM recordings WHERE deletedAt IS NULL AND state != 'IN_PROGRESS' AND folderId = :folderId ORDER BY dateCreated DESC")
    fun getRecordingsByFolder(folderId: String): Flow<List<Recording>>

    @Query("SELECT * FROM recordings WHERE deletedAt IS NULL AND state != 'IN_PROGRESS' AND (title LIKE '%' || :query || '%') ORDER BY dateCreated DESC")
    fun searchRecordings(query: String): Flow<List<Recording>>

    @Query("SELECT * FROM recordings WHERE deletedAt IS NOT NULL ORDER BY deletedAt DESC")
    fun getDeletedRecordings(): Flow<List<Recording>>

    @Query("SELECT * FROM recordings WHERE deletedAt IS NOT NULL ORDER BY deletedAt DESC")
    suspend fun getDeletedRecordingsOnce(): List<Recording>

    @Query("DELETE FROM recordings WHERE deletedAt IS NOT NULL AND deletedAt < :cutoffMs")
    suspend fun purgeOldDeleted(cutoffMs: Long)

    @Query("SELECT * FROM recordings WHERE id = :id")
    suspend fun getRecordingById(id: String): Recording?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(recording: Recording)

    @Update
    suspend fun update(recording: Recording)

    @Delete
    suspend fun delete(recording: Recording)

    @Query("DELETE FROM recordings WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("SELECT * FROM recordings WHERE deletedAt IS NULL AND state != 'IN_PROGRESS' ORDER BY dateCreated DESC")
    suspend fun getAllRecordingsOnce(): List<Recording>

    /** The number of recordings the list shows, without loading any rows (used by the home-screen widget). */
    @Query("SELECT COUNT(*) FROM recordings WHERE deletedAt IS NULL AND state != 'IN_PROGRESS'")
    suspend fun countActive(): Int

    @Query("SELECT COUNT(*) FROM recordings WHERE folderId = :folderId")
    fun getRecordingCountForFolder(folderId: String): Flow<Int>

    @Query("SELECT COALESCE(SUM(duration), 0) FROM recordings WHERE folderId = :folderId")
    fun getTotalDurationForFolder(folderId: String): Flow<Long>

    // ---- crash safety: rows written at record start, resolved at the next launch ----

    /** Rows whose recording never finished. In a fresh process every one of them is a recording the app lost track of. */
    @Query("SELECT * FROM recordings WHERE state = 'IN_PROGRESS'")
    suspend fun getInProgress(): List<Recording>

    /** Every stored file path, trashed rows and in-progress rows included, so the orphan scan never adds a second row for a file. */
    @Query("SELECT fileUri FROM recordings")
    suspend fun getAllFileUris(): List<String>

    /** Progress heartbeat while recording. Only touches a row that is still in progress, so it can never undo a finished one. */
    @Query("UPDATE recordings SET duration = :duration, fileSize = :fileSize, dateModified = :now WHERE id = :id AND state = 'IN_PROGRESS'")
    suspend fun touchInProgress(id: String, duration: Long, fileSize: Long, now: Long)
}
