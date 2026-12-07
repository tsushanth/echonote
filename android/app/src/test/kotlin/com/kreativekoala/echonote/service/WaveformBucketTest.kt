package com.kreativekoala.echonote.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveformBucketTest {
    private val buckets = 200

    /** Decoded value counts per bucket for [seconds] of PCM with [channels] interleaved channels. */
    private fun distribute(seconds: Int, sampleRate: Int, channels: Int): LongArray {
        val total = estimateWaveformTotal(seconds * 1_000_000L, sampleRate, channels)
        val counts = LongArray(buckets)
        val decodedValues = seconds.toLong() * sampleRate * channels
        for (i in 0 until decodedValues) counts[waveformBucketIndex(i, total, buckets)]++
        return counts
    }

    private fun assertEven(counts: LongArray) {
        val expected = counts.sum() / buckets
        counts.forEachIndexed { i, c -> assertEquals("bucket $i", expected, c) }
    }

    @Test
    fun monoSpreadsEvenlyAcrossAllBuckets() {
        assertEven(distribute(seconds = 10, sampleRate = 16_000, channels = 1))
    }

    @Test
    fun stereoSpreadsEvenlyAcrossAllBuckets() {
        val counts = distribute(seconds = 10, sampleRate = 16_000, channels = 2)
        assertEven(counts)
        // The last bucket must not collect the second half of the audio
        assertTrue(counts.last() < counts.sum() / 4)
    }

    @Test
    fun stereoEstimateIsDoubleMono() {
        assertEquals(
            2 * estimateWaveformTotal(5_000_000L, 44_100, 1),
            estimateWaveformTotal(5_000_000L, 44_100, 2)
        )
    }

    @Test
    fun unknownDurationKeepsIndexInRange() {
        val total = estimateWaveformTotal(0L, 44_100, 2)
        assertEquals(Long.MAX_VALUE, total)
        assertEquals(0, waveformBucketIndex(123_456L, total, buckets))
    }
}
