package com.kreativekoala.echonote.measurement

import com.kreativekoala.echonote.data.model.TranscriptionLanguage
import com.kreativekoala.echonote.modeldl.DownloadErrorCode
import com.kreativekoala.echonote.modeldl.ModelDownloadException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class FunnelLabelsTest {
    private val closed = Regex("^[a-z0-9_]{1,40}$")

    @Test fun uiLanguagesMatchTheShippedLocaleList() {
        val xml = File("src/main/res/xml/locales_config.xml").readText()
        val shipped = Regex("""android:name="([A-Za-z-]+)"""").findAll(xml).map { it.groupValues[1].substringBefore('-').lowercase() }.toSet()
        assertEquals(shipped, FunnelLabels.UI_LANGUAGES)
    }

    @Test fun uiLanguageIsClosedAndHandlesJavasOldCodes() {
        assertEquals("id", FunnelLabels.uiLanguage("in")) // Android still reports Indonesian as "in" (a JVM 17 Locale would already say "id")
        assertEquals("fil", FunnelLabels.uiLanguage("tl"))
        assertEquals("other", FunnelLabels.uiLanguage("xx"))
        assertEquals("other", FunnelLabels.uiLanguage("IN-attack"))
        assertEquals("id", FunnelLabels.uiLanguage(Locale.forLanguageTag("id-ID")))
        assertEquals("fil", FunnelLabels.uiLanguage(Locale("tl", "PH")))
        assertEquals("zh", FunnelLabels.uiLanguage(Locale.forLanguageTag("zh-Hant-TW")))
        assertEquals("pt", FunnelLabels.uiLanguage(Locale.forLanguageTag("pt-BR")))
        assertEquals("en", FunnelLabels.uiLanguage(Locale.US))
        assertEquals("sw", FunnelLabels.uiLanguage(Locale.forLanguageTag("sw-KE")))
        assertEquals("he", FunnelLabels.uiLanguage("iw"))
        assertEquals("other", FunnelLabels.uiLanguage(Locale.forLanguageTag("yo-NG")))
        assertEquals("other", FunnelLabels.uiLanguage(Locale("")))
        for (l in Locale.getAvailableLocales()) assertTrue(FunnelLabels.uiLanguage(l), FunnelLabels.uiLanguage(l) in FunnelLabels.UI_LANGUAGES + "other")
    }

    @Test fun everyTranscriptionLanguageIsASingleClosedToken() {
        val labels = TranscriptionLanguage.values().map { FunnelLabels.transcriptionLanguage(it) }
        assertEquals("indonesian", FunnelLabels.transcriptionLanguage(TranscriptionLanguage.INDONESIAN))
        assertTrue(labels.all { closed.matches(it) })
        assertEquals(labels.size, labels.toSet().size)
    }

    @Test fun sizeAndFreeSpaceBuckets() {
        val mb = 1024L * 1024
        assertEquals("lt_50mb", FunnelLabels.sizeBucket(40 * mb))
        assertEquals("50_150mb", FunnelLabels.sizeBucket(50 * mb))
        assertEquals("150_300mb", FunnelLabels.sizeBucket(259 * mb))
        assertEquals("gt_300mb", FunnelLabels.sizeBucket(375 * mb))
        assertEquals("unknown", FunnelLabels.freeSpaceBucket(0))
        assertEquals("lt_500mb", FunnelLabels.freeSpaceBucket(499 * mb))
        assertEquals("500mb_1gb", FunnelLabels.freeSpaceBucket(500 * mb))
        assertEquals("1_2gb", FunnelLabels.freeSpaceBucket(1024 * mb))
        assertEquals("2_5gb", FunnelLabels.freeSpaceBucket(2048 * mb))
        assertEquals("gt_5gb", FunnelLabels.freeSpaceBucket(5120 * mb))
    }

    @Test fun everyDownloadErrorCodeMapsToAFixedLowerCaseReason() {
        for (code in DownloadErrorCode.values()) {
            val reason = FunnelLabels.downloadFailure(ModelDownloadException(code))
            assertEquals(code.name.lowercase(), reason)
            assertTrue(reason, closed.matches(reason))
        }
        assertEquals("exception", FunnelLabels.downloadFailure(IllegalStateException("/data/user/0/x secret.m4a")))
    }
}
