package com.kreativekoala.echonote.recovery

import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.RecordingState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecordingRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dao = FakeRecordingDao()
    private val now = 10_000_000_000L
    /** Files the fake probe treats as readable audio, with their length. A file not in the map is "no index, cannot be opened". */
    private val readable = HashMap<String, Long>()
    private val probe = AudioProbe { f -> readable[f.name] }
    private var ids = 0
    private fun recovery() = RecordingRecovery(dao, probe, titleFor = { "Recovered $it" }, now = { now }, newId = { "id-${++ids}" })

    private fun dir() = File(tmp.root, "Recordings").also { it.mkdirs() }
    private fun audio(name: String, bytes: Int = 50_000, ageMs: Long = 10 * 60_000L): File =
        File(dir(), name).also { it.writeBytes(ByteArray(bytes) { i -> (i % 251).toByte() }); it.setLastModified(now - ageMs) }

    private fun inProgress(file: File, id: String = "row-1", duration: Long = 42_000L) = Recording(
        id = id, title = "Dec 1, 2026, 9:00 AM", dateCreated = now - 20 * 60_000L, duration = duration, fileUri = file.absolutePath,
        fileSize = 0L, state = RecordingState.IN_PROGRESS
    ).also { dao.rows[id] = it }

    // ---- the failure this fixes, as the old code left it ----

    @Test fun fileWithNoRow_wasInvisible_isListedAfterRecovery() = runBlocking {
        // 1.15.4: the file is written, the app dies before Save, no row exists. The list is empty and the audio is unreachable.
        val f = audio("Recording_2026-12-01_09-00-00.m4a")
        readable[f.name] = 61_000L
        assertTrue(dao.getAllRecordings().first().isEmpty())

        val report = recovery().run(dir())

        val listed = dao.getAllRecordings().first()
        assertEquals(1, listed.size)
        assertEquals(1, report.adopted)
        with(listed.single()) {
            assertEquals(f.absolutePath, fileUri)
            assertEquals(RecordingState.RECOVERED, state)
            assertEquals(61_000L, duration)
            assertEquals(50_000L, fileSize)
            assertEquals("Recovered ${f.lastModified()}", title)
        }
        assertTrue("the audio file is untouched", f.exists() && f.length() == 50_000L)
    }

    @Test fun killedWhileRecording_rowExistsAndFileIsReadable_becomesRecovered() = runBlocking {
        val f = audio("Recording_a.m4a"); readable[f.name] = 90_500L
        inProgress(f)
        assertTrue("hidden while in progress", dao.getAllRecordings().first().isEmpty())

        val report = recovery().run(dir())

        val row = dao.getAllRecordings().first().single()
        assertEquals(RecordingState.RECOVERED, row.state)
        assertEquals(90_500L, row.duration)
        assertEquals("keeps the title it was given at start", "Dec 1, 2026, 9:00 AM", row.title)
        assertEquals(1, report.recovered)
        assertEquals(0, report.adopted)
        assertEquals("one row, not two", 1, dao.rows.size)
    }

    @Test fun killedWhileRecording_fileHasNoIndex_isKeptAndLabelledInterrupted_notDeleted() = runBlocking {
        val f = audio("Recording_b.m4a", bytes = 300_000) // not in `readable`: a killed encoder left no moov box
        inProgress(f, duration = 125_000L)

        val report = recovery().run(dir())

        val row = dao.getAllRecordings().first().single()
        assertEquals(RecordingState.INTERRUPTED, row.state)
        assertEquals("heartbeat duration is kept", 125_000L, row.duration)
        assertEquals(300_000L, row.fileSize)
        assertEquals(1, report.interrupted)
        assertTrue("never deleted", f.exists() && f.length() == 300_000L)
    }

    @Test fun inProgressRowWithNoAudio_isRemovedAndNothingIsDeletedFromDisk() = runBlocking {
        val missing = File(dir(), "Recording_never_written.m4a")
        inProgress(missing, id = "gone")
        val tiny = audio("Recording_tiny.m4a", bytes = 700)
        inProgress(tiny, id = "tiny")

        val report = recovery().run(dir())

        assertTrue(dao.rows.isEmpty())
        assertEquals(2, report.dropped)
        assertTrue("the few bytes are left on disk", tiny.exists())
    }

    // ---- orphan scan rules ----

    @Test fun orphanScan_skipsKnownFiles_trashedFiles_tinyFiles_nonAudio_editTemps_andRecentFiles() = runBlocking {
        val known = audio("Recording_known.m4a"); dao.rows["k"] = Recording(id = "k", title = "k", fileUri = known.absolutePath)
        val trashed = audio("Recording_trashed.m4a"); dao.rows["t"] = Recording(id = "t", title = "t", fileUri = trashed.absolutePath, deletedAt = 5L)
        audio("Recording_tiny.m4a", bytes = 100)
        audio("notes.txt")
        audio("Recording_known_trimmed.m4a")
        audio("Recording_known_enhanced.m4a")
        audio("Recording_known_vocals.m4a")
        audio("Import_still_copying.m4a", ageMs = 5_000L)
        val before = dao.rows.toMap()

        val report = recovery().run(dir())

        assertEquals(before, dao.rows)
        assertFalse(report.changedAnything)
    }

    @Test fun orphanScan_matchesByFileName_soADifferentPathPrefixDoesNotDuplicate() = runBlocking {
        val f = audio("Recording_x.m4a")
        dao.rows["r"] = Recording(id = "r", title = "x", fileUri = "/data/data/com.kreativekoala.echonote/files/Recordings/${f.name}")
        recovery().run(dir())
        assertEquals(1, dao.rows.size)
    }

    @Test fun unreadableOrphan_isStillKeptAndListedAsInterrupted() = runBlocking {
        audio("Recording_c.m4a", bytes = 80_000)
        recovery().run(dir())
        assertEquals(RecordingState.INTERRUPTED, dao.getAllRecordings().first().single().state)
    }

    @Test fun theFileBeingRecordedNow_isNotTouched() = runBlocking {
        val live = audio("Recording_live.m4a", ageMs = 20 * 60_000L)
        inProgress(live, id = "live-row")
        val orphanLive = audio("Recording_live2.m4a")
        val before = dao.rows.toMap()

        recovery().run(dir(), isLive = { it.name == live.name || it.name == orphanLive.name })

        assertEquals(before, dao.rows)
    }

    @Test fun runningTwice_changesNothingTheSecondTime() = runBlocking {
        val a = audio("Recording_1.m4a"); readable[a.name] = 5_000L
        audio("Recording_2.m4a")
        inProgress(audio("Recording_3.m4a"), id = "p")
        val first = recovery().run(dir())
        val snapshot = dao.rows.toMap()
        val second = recovery().run(dir())
        assertTrue(first.changedAnything)
        assertFalse(second.changedAnything)
        assertEquals(snapshot, dao.rows)
        assertEquals(3, dao.rows.size)
    }

    @Test fun missingDirectory_isNotAnError() = runBlocking {
        val report = recovery().run(File(tmp.root, "does-not-exist"))
        assertFalse(report.changedAnything)
    }

    @Test fun trashedRecordingStaysTrashed_notResurrected() = runBlocking {
        // A recording the user trashed keeps its row (soft delete), so its file must not come back as a "recovered" one.
        val f = audio("Recording_trash.m4a")
        dao.rows["t"] = Recording(id = "t", title = "t", fileUri = f.absolutePath, deletedAt = 1L)
        recovery().run(dir())
        assertTrue(dao.getAllRecordings().first().isEmpty())
        assertEquals(1, dao.rows.size)
    }

    @Test fun resolveNow_resolvesOnlyAnInProgressRow() = runBlocking {
        val f = audio("Recording_now.m4a"); readable[f.name] = 7_000L
        inProgress(f, id = "n")
        val done = Recording(id = "done", title = "d", fileUri = f.absolutePath)
        dao.rows["done"] = done
        recovery().resolveNow("done")
        assertEquals(done, dao.rows["done"])
        recovery().resolveNow("n")
        assertEquals(RecordingState.RECOVERED, dao.rows["n"]!!.state)
    }

    @Test fun audioNameCheck() {
        assertTrue(RecordingRecovery.isAudioName("a.M4A"))
        assertFalse(RecordingRecovery.isAudioName("a.json"))
        assertFalse(RecordingRecovery.isAudioName("noextension"))
    }
}
