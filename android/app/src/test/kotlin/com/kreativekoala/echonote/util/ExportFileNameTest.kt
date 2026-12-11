package com.kreativekoala.echonote.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportFileNameTest {
    @Test
    fun illegalCharactersAreReplaced() {
        assertEquals("Team sync 3_4.srt", exportFileName("Team sync 3/4", "srt"))
        assertEquals("a_b_c_d_e_f_g_h_i.txt", exportFileName("a\\b:c*d?e\"f<g>h|i", "txt"))
        assertEquals("line_break.vtt", exportFileName("line\nbreak", "vtt"))
    }

    @Test
    fun blankOrSymbolOnlyTitleFallsBack() {
        assertEquals("transcript.txt", exportFileName("", "txt"))
        assertEquals("transcript.txt", exportFileName("   ", "txt"))
        assertEquals("transcript.srt", exportFileName("///:::", "srt"))
        assertEquals("transcript.vtt", exportFileName("...", "vtt"))
    }

    @Test
    fun surroundingSpacesAndDotsAreTrimmed() {
        assertEquals("Meeting.txt", exportFileName("  .Meeting.  ", "txt"))
    }

    @Test
    fun longTitlesAreCapped() {
        val name = exportFileName("x".repeat(200), "txt")
        assertEquals("x".repeat(EXPORT_NAME_MAX_LENGTH) + ".txt", name)
    }

    @Test
    fun cappingDoesNotSplitSurrogatePairs() {
        val title = "a".repeat(EXPORT_NAME_MAX_LENGTH - 1) + "😀" + "tail"
        val base = exportFileName(title, "txt").removeSuffix(".txt")
        assertFalse(base.last().isHighSurrogate())
        assertEquals("a".repeat(EXPORT_NAME_MAX_LENGTH - 1), base)
    }

    @Test
    fun rtlTitlesAreKept() {
        assertEquals("اجتماع الفريق.srt", exportFileName("اجتماع الفريق", "srt"))
        assertEquals("ישיבה 3_4.vtt", exportFileName("ישיבה 3/4", "vtt"))
        assertTrue(exportFileName("ملاحظات/صوتية", "txt").startsWith("ملاحظات_"))
    }
}
