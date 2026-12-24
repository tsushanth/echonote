package com.kreativekoala.echonote.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** The level gate and normalising that replaced "skip any window with mean level below 40". */
class QuietAudioTest {
    /** 2 minutes of speech-like audio (syllables of a few tones with pauses), scaled so its mean absolute level is [meanAbs]. */
    private fun speechFixture(meanAbs: Double, seconds: Int = 120): ShortArray {
        val n = seconds * 16_000
        val raw = DoubleArray(n) { i ->
            val t = i / 16_000.0
            val syllable = (t * 4).toInt()
            val inPause = syllable % 7 == 6 || (t % 0.25) > 0.2
            if (inPause) 0.0 else {
                val f0 = 120.0 + 40 * ((syllable * 37) % 5)
                sin(2 * PI * f0 * t) + 0.5 * sin(2 * PI * 2 * f0 * t) + 0.25 * sin(2 * PI * 3 * f0 * t)
            }
        }
        val mean = raw.sumOf { abs(it) } / n
        return ShortArray(n) { (raw[it] / mean * meanAbs).toInt().toShort() }
    }

    private fun windows(samples: ShortArray, size: Int = 28 * 16_000) = samples.indices.step(size).map { start ->
        val count = minOf(size, samples.size - start)
        samples.copyOfRange(start, start + count) to count
    }

    @Test
    fun aQuietTwoMinuteRecordingAtMeanLevel25IsKeptAndBroughtUp() {
        val audio = speechFixture(25.0)
        // The old gate (mean level below 40) dropped every one of these windows, so nothing reached the recogniser.
        assertTrue(windows(audio).all { (w, c) -> w.take(c).sumOf { abs(it.toInt()) } / c < 40 })
        for ((w, c) in windows(audio)) {
            val p95 = QuietAudio.p95FrameRms(w, c)
            assertFalse("window must not be skipped (p95 ${QuietAudio.dbfs(p95)} dBFS)", QuietAudio.isSilent(p95, gate = true))
            val gain = QuietAudio.gain(p95)
            val boosted = QuietAudio.toFloats(w, c, gain)
            val outDb = QuietAudio.dbfs(QuietAudio.p95FrameRms(ShortArray(c) { (boosted[it] * 32767).toInt().toShort() }, c))
            // Needs about 76x to reach -20 dBFS; the normal cap (30x) lands near -28, "Try again with boost" (100x) at -20.
            assertTrue("speech should be brought up to at least -30 dBFS, got $outDb", outDb > -30 && outDb < -18)
            val boostedMore = QuietAudio.toFloats(w, c, QuietAudio.gain(p95, QuietAudio.BOOST_MAX_GAIN))
            val boostDb = QuietAudio.dbfs(QuietAudio.p95FrameRms(ShortArray(c) { (boostedMore[it] * 32767).toInt().toShort() }, c))
            assertTrue("boost should reach about -20 dBFS, got $boostDb", boostDb > -22 && boostDb < -18)
        }
    }

    @Test
    fun roomNoiseIsStillSkippedSoWhisperDoesNotInventText() {
        val rnd = java.util.Random(1)
        val noise = ShortArray(28 * 16_000) { (rnd.nextGaussian() * 3).toInt().toShort() } // about -80 dBFS
        val p95 = QuietAudio.p95FrameRms(noise, noise.size)
        assertTrue(QuietAudio.isSilent(p95, gate = true))
        assertFalse("the second pass has the gate off", QuietAudio.isSilent(p95, gate = false))
    }

    @Test
    fun gainNeverTurnsDownAndIsCapped() {
        assertEquals(1f, QuietAudio.gain(20_000.0), 0f)
        assertEquals(QuietAudio.MAX_GAIN, QuietAudio.gain(1.0), 0f)
        assertEquals(QuietAudio.BOOST_MAX_GAIN, QuietAudio.gain(1.0, QuietAudio.BOOST_MAX_GAIN), 0f)
        assertEquals(1f, QuietAudio.gain(0.0), 0f)
    }

    @Test
    fun boostedSamplesAreClipped() {
        val f = QuietAudio.toFloats(shortArrayOf(32767, -32768, 100), 3, 30f)
        assertEquals(1f, f[0], 0f); assertEquals(-1f, f[1], 0f); assertEquals(100 / 32768f * 30f, f[2], 1e-6f)
    }
}
