package com.kreativekoala.echonote

import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** The accurate-model download error never shows "(HTTP 404)" or exception text (C3, owner-approved 2026-12-30). */
class AccurateDownloadTextTest {
    @Test fun noRawTextInTheAccurateDownloadError() {
        val svc = File("src/main/kotlin/com/kreativekoala/echonote/service/TranscriptionService.kt").readText()
        assertFalse(svc.contains("R.string.err_accurate_download, "))
        File("src/main/res").listFiles()!!.filter { it.name.startsWith("values") }.forEach { dir ->
            dir.listFiles()!!.filter { it.extension == "xml" }.forEach { f ->
                val m = Regex("""name="err_accurate_download">([^<]*)<""").find(f.readText())
                if (m != null) assertFalse("${f.path} still takes the raw text", m.groupValues[1].contains("%"))
            }
        }
    }
}
