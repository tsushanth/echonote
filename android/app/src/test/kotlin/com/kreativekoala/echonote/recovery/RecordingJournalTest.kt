package com.kreativekoala.echonote.recovery

import com.kreativekoala.echonote.data.model.AudioFormat
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.RecordingQuality
import com.kreativekoala.echonote.data.model.RecordingState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingJournalTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dao = FakeRecordingDao()
    private val readable = HashMap<String, Long>()
    private val recovery = RecordingRecovery(dao, { readable[it.name] }, titleFor = { "t$it" }, now = { 1L shl 40 })
    private var elapsed = 0L
    private var clock = 1_000L

    private fun TestScope.journal() = RecordingJournal(dao, backgroundScope, recovery, heartbeatMs = 1_000L, now = { clock })
    private fun file(bytes: Int = 20_000) = File(tmp.newFolder("Recordings"), "Recording_x.m4a").also { it.writeBytes(ByteArray(bytes)) }
    private fun RecordingJournal.start(f: File) =
        begin(f.absolutePath, "Dec 1", AudioFormat.COMPRESSED, RecordingQuality.HIGH, false) { elapsed }

    @Test fun beginWritesAnInProgressRowThatNoListShows() = runTest {
        val j = journal(); val f = file()
        j.start(f); runCurrent()

        val row = dao.rows.values.single()
        assertEquals(RecordingState.IN_PROGRESS, row.state)
        assertEquals(f.absolutePath, row.fileUri)
        assertEquals("Dec 1", row.title)
        assertTrue(dao.getAllRecordings().first().isEmpty())
        assertTrue(j.isLive(f))
    }

    @Test fun heartbeatKeepsDurationAndSizeCurrent() = runTest {
        val j = journal(); val f = file(20_000)
        j.start(f); runCurrent()
        elapsed = 3_000; f.writeBytes(ByteArray(33_000)); clock = 5_000
        advanceTimeBy(1_100); runCurrent()
        val row = dao.rows.values.single()
        assertEquals(3_000L, row.duration)
        assertEquals(33_000L, row.fileSize)
        assertEquals(5_000L, row.dateModified)
    }

    @Test fun completeMakesItAListedRecordingBeforeTheNameDialogAndStopsTheHeartbeat() = runTest {
        val j = journal(); val f = file()
        j.start(f); runCurrent()
        j.complete(durationMs = 61_000, fileSize = 777_000); runCurrent()

        val listed = dao.getAllRecordings().first().single()
        assertEquals(RecordingState.COMPLETE, listed.state)
        assertEquals(61_000L, listed.duration)
        assertEquals(777_000L, listed.fileSize)
        assertTrue(!j.isLive(f))
        elapsed = 99_000
        advanceTimeBy(10_000); runCurrent()
        assertEquals("no heartbeat after stop", 61_000L, dao.rows.values.single().duration)
    }

    @Test fun savingTheNameRenamesTheSameRow_noSecondRow() = runTest {
        val j = journal(); val f = file()
        j.start(f); runCurrent(); j.complete(5_000, 9_000); runCurrent()
        val fallback = Recording(title = "fallback", fileUri = f.absolutePath)
        j.name(fallback, "Team call", "Austin"); runCurrent()

        val row = dao.rows.values.single()
        assertEquals("Team call", row.title)
        assertEquals("Austin", row.locationName)
        assertEquals(RecordingState.COMPLETE, row.state)
        assertEquals(5_000L, row.duration)
    }

    @Test fun namingHandsBackTheSavedRowsIdOnlyAfterTheWrite() = runTest {
        val j = journal(); val f = file()
        j.start(f); runCurrent(); j.complete(5_000, 9_000); runCurrent()
        val saved = j.name(Recording(title = "fallback", fileUri = f.absolutePath), "Team call", null)
        runCurrent()
        assertTrue(saved.isCompleted)
        val id = saved.await()
        assertEquals("Team call", dao.rows[id]!!.title) // the player can open it by this id right away
    }

    @Test fun namingWithNoStoppedRecordingHandsBackTheInsertedFallback() = runTest {
        val j = journal(); val f = file()
        val fallback = Recording(title = "x", fileUri = f.absolutePath)
        val id = j.name(fallback, "Saved anyway", null).also { runCurrent() }.await()
        assertEquals(fallback.id, id)
        assertEquals("Saved anyway", dao.rows[id]!!.title)
    }

    @Test fun discardRemovesTheRow() = runTest {
        val j = journal(); val f = file()
        j.start(f); runCurrent(); j.complete(5_000, 9_000); runCurrent()
        j.discard(); runCurrent()
        assertTrue(dao.rows.isEmpty())
    }

    @Test fun cancelDuringRecordingRemovesTheRowToo() = runTest {
        val j = journal(); val f = file()
        j.start(f); runCurrent()
        j.discard(); runCurrent()
        assertTrue(dao.rows.isEmpty())
        advanceTimeBy(5_000); runCurrent()
        assertTrue("heartbeat stopped", dao.rows.isEmpty())
    }

    @Test fun aKilledProcessIsRecoveredByTheNextLaunch() = runTest {
        // Process 1: record for a while, then die. Nothing past the heartbeat is written.
        val f = file(); readable[f.name] = 47_500L
        val j = journal()
        j.start(f); elapsed = 4_000; advanceTimeBy(1_100); runCurrent()
        assertTrue(dao.getAllRecordings().first().isEmpty())

        // Process 2: a new recovery instance over the same database and files.
        val next = RecordingRecovery(dao, { readable[it.name] }, titleFor = { "t" }, now = { 1L shl 40 })
        next.run(f.parentFile!!)

        val row = dao.getAllRecordings().first().single()
        assertEquals(RecordingState.RECOVERED, row.state)
        assertEquals(47_500L, row.duration)
        assertEquals("Dec 1", row.title)
    }

    @Test fun failedStopIsResolvedImmediatelyNotAtNextLaunch() = runTest {
        val j = journal(); val f = file(); readable[f.name] = 9_000L
        j.start(f); runCurrent()
        j.interrupted(); runCurrent()
        assertEquals(RecordingState.RECOVERED, dao.rows.values.single().state)
    }

    @Test fun aDatabaseFailureNeverBreaksRecording_andNamingStillSavesTheRecording() = runTest {
        val j = journal(); val f = file()
        dao.failWrites = true
        j.start(f); runCurrent()                       // insert fails silently
        j.complete(5_000, 9_000); runCurrent()          // nothing to update
        assertTrue(dao.rows.isEmpty())
        dao.failWrites = false
        j.name(Recording(title = "x", fileUri = f.absolutePath, duration = 5_000, fileSize = 9_000), "Saved anyway", null); runCurrent()
        assertEquals("Saved anyway", dao.rows.values.single().title)
    }

    @Test fun workRunsInOrderEvenWhenStopFollowsStartImmediately() = runTest {
        val j = journal(); val f = file()
        j.start(f); j.complete(1_500, 4_000); j.name(Recording(title = "x", fileUri = ""), "Quick", null)
        runCurrent()
        val row = dao.rows.values.single()
        assertEquals("Quick", row.title)
        assertEquals(RecordingState.COMPLETE, row.state)
        assertEquals(1_500L, row.duration)
    }

    @Test fun currentIdIsTheLiveRowOnlyWhileRecording() = runTest {
        val j = journal(); val f = file()
        assertNull(j.currentId)
        j.start(f); runCurrent()
        assertEquals(dao.rows.keys.single(), j.currentId)
        j.complete(5_000, 9_000); runCurrent()
        assertNull("no bookmarks after stop", j.currentId)
    }

    @Test fun nothingHappensWithoutASession() = runTest {
        val j = journal()
        j.complete(1, 1); j.interrupted(); j.discard(); runCurrent()
        assertTrue(dao.rows.isEmpty())
        assertNull(dao.rows["x"]); assertNotNull(j)
    }
}
