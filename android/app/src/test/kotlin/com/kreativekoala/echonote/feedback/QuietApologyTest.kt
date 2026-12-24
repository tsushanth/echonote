package com.kreativekoala.echonote.feedback

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The empty-transcripts apology: owed only to installs that hit an empty transcription before this version, shown once. */
class QuietApologyTest {
    private class MapStore : QuietApology.Store {
        val m = HashMap<String, Boolean>()
        override fun get(key: String) = m[key] ?: false
        override fun put(key: String, value: Boolean) { m[key] = value }
    }

    private val emptyLine = "1766500000000,transcription.run,${"transcription.run|empty_result".hashCode()}"

    @Before fun setUp() { mockkObject(RatingCounters); every { RatingCounters.count(any(), any()) } returns Unit }
    @After fun tearDown() = unmockkAll()

    @Test
    fun showsOnceWhenTheFlagIsSet() {
        val s = MapStore()
        QuietApology.decideOnce(s) { true }
        assertTrue(QuietApology.shouldShow(s))
        QuietApology.markShown(s)
        assertFalse(QuietApology.shouldShow(s))
        QuietApology.decideOnce(s) { true } // a later launch decides nothing again
        assertFalse(QuietApology.shouldShow(s))
    }

    @Test
    fun neverShowsWhenTheFlagIsNotSet() {
        val s = MapStore()
        QuietApology.decideOnce(s) { false }
        assertFalse(QuietApology.shouldShow(s))
        QuietApology.decideOnce(s) { true } // decided once: evidence that appears later (after the fix) does not count
        assertFalse(QuietApology.shouldShow(s))
    }

    @Test
    fun eligibilityNeedsAnInstallFromBeforeThisVersionAndAnEmptyTranscription() {
        assertTrue(QuietApology.eligible(true, "tx_run", null))
        assertTrue(QuietApology.eligible(true, null, "1,model.download,5\n$emptyLine"))
        assertFalse("new installs never", QuietApology.eligible(false, "tx_run", emptyLine))
        assertFalse(QuietApology.eligible(true, "rec_start", null))
        assertFalse(QuietApology.eligible(true, null, "1,transcription.run,12345"))
        assertFalse(QuietApology.eligible(true, null, null))
    }

    @Test
    fun aFailingCheckMeansNoNotice() {
        val s = MapStore()
        QuietApology.decideOnce(s) { error("package manager") }
        assertFalse(QuietApology.shouldShow(s))
    }
}
