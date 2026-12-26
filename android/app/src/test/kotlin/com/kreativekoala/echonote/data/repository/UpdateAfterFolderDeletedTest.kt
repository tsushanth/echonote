package com.kreativekoala.echonote.data.repository

import android.database.sqlite.SQLiteConstraintException
import com.kreativekoala.echonote.data.local.RecordingDao
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.ui.widget.WidgetRefresher
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Crash of 2026-12-05 (1.15.4): a recording written back after its folder was deleted. */
class UpdateAfterFolderDeletedTest {
    private val stored = mutableListOf<Recording>()
    private val dao = mockk<RecordingDao>(relaxed = true)
    private val repository = RecordingRepository(dao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
    private val stale = Recording(title = "Lecture", fileUri = "/a.m4a", folderId = "deleted", transcript = "words")

    @Before
    fun setUp() {
        mockkObject(WidgetRefresher)
        every { WidgetRefresher.refresh(any()) } returns Unit
        // The foreign key: no folder exists any more.
        coEvery { dao.update(any()) } answers {
            val row = firstArg<Recording>()
            if (row.folderId != null) throw mockk<SQLiteConstraintException>(relaxed = true)
            stored += row
        }
        coEvery { dao.insert(any()) } answers {
            val row = firstArg<Recording>()
            if (row.folderId != null) throw mockk<SQLiteConstraintException>(relaxed = true)
            stored += row
        }
    }

    @Test
    fun aNewCopyOfARecordingWhoseFolderWasDeletedIsSavedWithoutTheFolder() = runTest {
        // The editor's vocals layer copies the recording, folder included, after a long separation.
        val vocals = stale.copy(id = "vocals", hasVocalLayer = true)
        repository.insertRecording(vocals)
        assertEquals(listOf(vocals.copy(folderId = null)), stored)
    }

    @Test
    fun anotherConstraintOnInsertIsNotHidden() = runTest {
        coEvery { dao.insert(any()) } throws mockk<SQLiteConstraintException>(relaxed = true)
        val error = runCatching { repository.insertRecording(stale.copy(folderId = null)) }.exceptionOrNull()
        assertTrue(error is SQLiteConstraintException)
    }

    @After
    fun tearDown() = unmockkAll()

    @Test
    fun theChangeIsSavedWithoutTheFolder() = runTest {
        repository.updateRecording(stale)
        assertEquals(listOf(stale.copy(folderId = null)), stored)
    }

    @Test
    fun movingToAndRestoringFromTheBinWorkToo() = runTest {
        repository.deleteRecording(stale)
        repository.restoreRecording(stale.copy(deletedAt = 1L))
        assertTrue(stored[0].deletedAt != null)
        assertEquals(null, stored[1].deletedAt)
    }

    @Test
    fun anotherConstraintIsNotHidden() = runTest {
        coEvery { dao.update(any()) } throws mockk<SQLiteConstraintException>(relaxed = true)
        val error = runCatching { repository.updateRecording(stale.copy(folderId = null)) }.exceptionOrNull()
        assertTrue(error is SQLiteConstraintException)
    }
}
