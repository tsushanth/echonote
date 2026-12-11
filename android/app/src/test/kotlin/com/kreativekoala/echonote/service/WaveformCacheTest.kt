package com.kreativekoala.echonote.service

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WaveformCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    private val samples = FloatArray(200) { (it % 17) / 16f }

    @Test fun roundTrips200Floats() {
        val audio = tmp.newFile("a.m4a").apply { writeBytes(ByteArray(1000)) }
        val cache = WaveformCache(tmp.newFolder("waveforms"))
        cache.put("rec-1", audio, samples)
        assertArrayEquals(samples, cache.get("rec-1", audio), 0f)
        assertNull(cache.get("rec-2", audio))
    }

    @Test fun secondOpenSkipsCompute() {
        val audio = tmp.newFile("b.m4a").apply { writeBytes(ByteArray(1000)) }
        val cache = WaveformCache(tmp.newFolder("waveforms"))
        var calls = 0
        repeat(2) { assertArrayEquals(samples, cache.getOrCompute("rec", audio) { calls++; samples }, 0f) }
        assertEquals(1, calls)
    }

    @Test fun changedFileInvalidates() {
        val audio = tmp.newFile("c.m4a").apply { writeBytes(ByteArray(1000)) }
        val cache = WaveformCache(tmp.newFolder("waveforms"))
        cache.put("rec", audio, samples)

        audio.writeBytes(ByteArray(600)) // trimmed: length changes
        assertNull(cache.get("rec", audio))

        cache.put("rec", audio, samples)
        audio.setLastModified(audio.lastModified() + 5_000) // enhanced in place: same length, new mtime
        assertNull(cache.get("rec", audio))
    }

    @Test fun allZeroFailedDecodeIsNotCached() {
        val audio = tmp.newFile("d.m4a").apply { writeBytes(ByteArray(10)) }
        val cache = WaveformCache(tmp.newFolder("waveforms"))
        cache.put("rec", audio, FloatArray(200))
        assertNull(cache.get("rec", audio))
    }
}
