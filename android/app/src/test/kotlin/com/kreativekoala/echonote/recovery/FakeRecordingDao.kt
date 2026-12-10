package com.kreativekoala.echonote.recovery

import com.kreativekoala.echonote.data.local.RecordingDao
import com.kreativekoala.echonote.data.local.TranscriptIndexRow
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.RecordingState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** In-memory stand-in for the Room DAO. The list rules mirror the SQL; RecordingDaoQueriesTest checks the real SQL text. */
class FakeRecordingDao : RecordingDao {
    val rows = LinkedHashMap<String, Recording>()
    /** Set to make every write fail, like a full disk or a closed database. */
    var failWrites = false

    private fun visible() = rows.values.filter { it.deletedAt == null && it.state != RecordingState.IN_PROGRESS }
        .sortedByDescending { it.dateCreated }

    override fun transcriptIndexRows(): Flow<List<TranscriptIndexRow>> = flowOf(emptyList())
    override fun getAllRecordings(): Flow<List<Recording>> = flowOf(visible())
    override fun getFavoriteRecordings(): Flow<List<Recording>> = flowOf(visible().filter { it.isFavorite })
    override fun getRecordingsByFolder(folderId: String): Flow<List<Recording>> = flowOf(visible().filter { it.folderId == folderId })
    override fun searchRecordings(query: String): Flow<List<Recording>> = flowOf(visible().filter { it.title.contains(query) })
    override fun getDeletedRecordings(): Flow<List<Recording>> = flowOf(rows.values.filter { it.deletedAt != null })
    override suspend fun getDeletedRecordingsOnce(): List<Recording> = rows.values.filter { it.deletedAt != null }
    override suspend fun purgeOldDeleted(cutoffMs: Long) { rows.values.removeAll { it.deletedAt != null && it.deletedAt < cutoffMs } }
    override suspend fun getRecordingById(id: String): Recording? = rows[id]
    override suspend fun insert(recording: Recording) { check(!failWrites) { "disk full" }; rows[recording.id] = recording }
    override suspend fun update(recording: Recording) { check(!failWrites) { "disk full" }; if (recording.id in rows) rows[recording.id] = recording }
    override suspend fun delete(recording: Recording) { rows.remove(recording.id) }
    override suspend fun deleteByIds(ids: List<String>) { ids.forEach { rows.remove(it) } }
    override suspend fun getAllRecordingsOnce(): List<Recording> = visible()
    override suspend fun countActive(): Int = visible().size
    override fun getRecordingCountForFolder(folderId: String): Flow<Int> = flowOf(rows.values.count { it.folderId == folderId })
    override fun getTotalDurationForFolder(folderId: String): Flow<Long> = flowOf(rows.values.filter { it.folderId == folderId }.sumOf { it.duration })
    override suspend fun getInProgress(): List<Recording> = rows.values.filter { it.state == RecordingState.IN_PROGRESS }
    override suspend fun getAllFileUris(): List<String> = rows.values.map { it.fileUri }
    override suspend fun touchInProgress(id: String, duration: Long, fileSize: Long, now: Long) {
        check(!failWrites) { "disk full" }
        val r = rows[id] ?: return
        if (r.state == RecordingState.IN_PROGRESS) rows[id] = r.copy(duration = duration, fileSize = fileSize, dateModified = now)
    }
}
