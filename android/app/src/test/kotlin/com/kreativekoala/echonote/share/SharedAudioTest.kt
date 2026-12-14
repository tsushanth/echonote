package com.kreativekoala.echonote.share

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SharedAudioTest {

    @Test fun whatsappIsRecognisedFromTheUriAuthority() {
        assertEquals(ShareSource.WHATSAPP, ShareSource.detect("com.whatsapp.provider.media", "android"))
        assertEquals(ShareSource.WHATSAPP_BUSINESS, ShareSource.detect("com.whatsapp.w4b.provider.media", null))
    }

    @Test fun callerPackageIsTheFallback() {
        assertEquals(ShareSource.TELEGRAM, ShareSource.detect("some.provider", "org.telegram.messenger"))
        assertEquals(ShareSource.WHATSAPP, ShareSource.detect(null, "com.whatsapp"))
    }

    @Test fun unknownAndOtherAreKeptApart() {
        assertEquals(ShareSource.OTHER, ShareSource.detect("com.example.files", "com.example"))
        assertEquals(ShareSource.OTHER, ShareSource.detect("com.example.files", null))
        assertEquals(ShareSource.UNKNOWN, ShareSource.detect(null, null))
        assertEquals(ShareSource.UNKNOWN, ShareSource.detect(null, "android"))
    }

    @Test fun oggOpusIsStoredAsOgg() {
        assertEquals("ogg", SharedAudio.extensionFor("audio/ogg", "PTT-20261201-WA0001.opus"))
        assertEquals("ogg", SharedAudio.extensionFor("audio/opus", null))
        assertEquals("ogg", SharedAudio.extensionFor("application/octet-stream", "note.opus"))
        assertEquals("ogg", SharedAudio.extensionFor("audio/ogg; codecs=opus", null))
    }

    @Test fun otherFormatsKeepTheirContainer() {
        assertEquals("mp3", SharedAudio.extensionFor("audio/mpeg", null))
        assertEquals("m4a", SharedAudio.extensionFor("audio/mp4", null))
        assertEquals("m4a", SharedAudio.extensionFor("audio/x-m4a", "a.m4a"))
        assertEquals("wav", SharedAudio.extensionFor("audio/x-wav", null))
        assertEquals("aac", SharedAudio.extensionFor("audio/aac", null))
        assertEquals("m4a", SharedAudio.extensionFor(null, null))
    }

    @Test fun titleIsTheDisplayNameWithoutExtension() {
        assertEquals("interview", SharedAudio.titleFor("interview.mp3", "fallback"))
        assertEquals("my.talk", SharedAudio.titleFor("  my.talk.m4a ", "fallback"))
        assertEquals("notes", SharedAudio.titleFor("notes", "fallback"))
        assertEquals(".hidden", SharedAudio.titleFor(".hidden", "fallback"))
    }

    @Test fun missingOrBlankNameFallsBackToTheDateTitle() {
        assertEquals("fallback", SharedAudio.titleFor(null, "fallback"))
        assertEquals("fallback", SharedAudio.titleFor("", "fallback"))
        assertEquals("fallback", SharedAudio.titleFor("   ", "fallback"))
    }

    @Test fun veryLongNamesAreCapped() {
        val title = SharedAudio.titleFor("a".repeat(500) + ".mp3", "fallback")
        assertEquals(SharedAudio.MAX_TITLE_LENGTH, title.length)
        assertEquals("a".repeat(SharedAudio.MAX_TITLE_LENGTH), title)
    }

    @Test fun sharedInMarkerSurvivesTheEditorSuffixes() {
        val name = SharedAudio.fileName(1_700_000_000_000, 0, "ogg")
        assertEquals("Shared_1700000000000_0.ogg", name)
        assertTrue(SharedAudio.isSharedIn(name))
        assertTrue(SharedAudio.isSharedIn("Shared_1_0_trimmed.m4a"))
        assertFalse(SharedAudio.isSharedIn("Import_1700000000000.m4a"))
        assertFalse(SharedAudio.isSharedIn("Recording_1.m4a"))
    }

    @Test fun limitsRejectLongOrHugeFilesOnly() {
        assertNull(ShareLimits.verdict(30_000, 120_000))
        assertNull(ShareLimits.verdict(0, 120_000)) // container did not say how long
        assertNull(ShareLimits.verdict(ShareLimits.MAX_DURATION_MS, 1_000))
        assertEquals(ShareFailure.TOO_LONG, ShareLimits.verdict(ShareLimits.MAX_DURATION_MS + 1, 1_000))
        assertEquals(ShareFailure.TOO_LONG, ShareLimits.verdict(1_000, ShareLimits.MAX_BYTES + 1))
    }

    @Test fun copyStopsAtTheCap() {
        val data = ByteArray(300_000) { it.toByte() }
        val out = ByteArrayOutputStream()
        assertEquals(300_000L, SharedAudio.copyCapped(ByteArrayInputStream(data), out, 300_000))
        assertTrue(out.toByteArray().contentEquals(data))
        try {
            SharedAudio.copyCapped(ByteArrayInputStream(data), ByteArrayOutputStream(), 299_999)
            fail("expected TooLarge")
        } catch (_: SharedAudio.TooLarge) {}
    }

    @Test fun diskFullIsRecognisedThroughCauses() {
        assertTrue(SharedAudio.isNoSpace(IOException("write failed: ENOSPC (No space left on device)")))
        assertTrue(SharedAudio.isNoSpace(RuntimeException("x", IOException("No space left on device"))))
        assertFalse(SharedAudio.isNoSpace(IOException("Permission denied")))
    }

    @Test fun everyFailureHasAFixedCode() {
        assertEquals(setOf("copy_failed", "no_space", "too_long", "no_audio", "unreadable"), ShareFailure.values().map { it.code }.toSet())
    }
}
