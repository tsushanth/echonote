package com.kreativekoala.echonote.service

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Level checks for the accurate engines' 28 s windows, measured the way [speechSpans] does: RMS of 20 ms frames and the
 * 95th percentile of those (the level of the loud speech in the window).
 *
 * Some phones record very low (Motorola's VOICE_RECOGNITION source), so an absolute "mean level" gate threw away every window
 * of a real recording. Now a window is skipped only when even its loud parts sit below [SILENCE_DBFS], and everything that is
 * kept is brought up to about [TARGET_DBFS] (never turned down, gain capped) before it reaches the recogniser.
 */
object QuietAudio {
    private const val FRAME = 320 // 20 ms at 16 kHz, as in speechSpans
    private const val FULL_SCALE = 32768.0

    /**
     * Below this the loud parts of a window are room noise, and Whisper would invent text on it. -60 dBFS keeps speech recorded at a
     * mean level of 25 (of 32768, about -57.6 dBFS by this measure) and is a little more permissive than the old mean-level-40 gate
     * (about -53.5 dBFS); -50 would have skipped more soft speech than before. Quiet room noise sits near -80.
     */
    const val SILENCE_DBFS = -60.0

    /** Speech level the recogniser gets after normalising. */
    const val TARGET_DBFS = -20.0

    /** Gain cap for a normal pass and for "Try again with boost". */
    const val MAX_GAIN = 30f
    const val BOOST_MAX_GAIN = 100f

    /** Below this the whole recording counts as "very quiet" when no words came back. */
    const val QUIET_RECORDING_DBFS = -35.0

    /** 95th-percentile 20 ms frame RMS of [samples] (first [count]), in sample units (of 32768). 0 for empty input. */
    fun p95FrameRms(samples: ShortArray, count: Int): Double {
        val n = count / FRAME
        if (n == 0) {
            if (count <= 0) return 0.0
            var sum = 0.0
            for (i in 0 until count) { val v = samples[i].toDouble(); sum += v * v }
            return sqrt(sum / count)
        }
        val rms = DoubleArray(n) { f ->
            var sum = 0.0
            for (i in f * FRAME until (f + 1) * FRAME) { val v = samples[i].toDouble(); sum += v * v }
            sqrt(sum / FRAME)
        }
        rms.sort()
        return rms[((n - 1) * 0.95).toInt()]
    }

    fun dbfs(rms: Double): Double = if (rms <= 0.0) -120.0 else 20 * log10(rms / FULL_SCALE)

    /** Skip this window as silence? Only when the gate is on and even its loud parts are below [SILENCE_DBFS]. */
    fun isSilent(p95Rms: Double, gate: Boolean): Boolean = gate && dbfs(p95Rms) < SILENCE_DBFS

    /** Gain that brings [p95Rms] to [TARGET_DBFS]: at least 1 (never quieter), at most [maxGain]. */
    fun gain(p95Rms: Double, maxGain: Float = MAX_GAIN): Float {
        if (p95Rms <= 0.0) return 1f
        val target = FULL_SCALE * 10.0.pow(TARGET_DBFS / 20)
        return (target / p95Rms).toFloat().coerceIn(1f, maxGain)
    }

    /** The first [count] samples as floats in -1..1, multiplied by [gain] and clipped. */
    fun toFloats(samples: ShortArray, count: Int, gain: Float): FloatArray =
        FloatArray(count) { (samples[it] / 32768f * gain).coerceIn(-1f, 1f) }

    /** The first [count] samples multiplied by [gain] and clipped, in place. */
    fun amplify(samples: ShortArray, count: Int, gain: Float) {
        if (gain == 1f) return
        for (i in 0 until count) samples[i] = (samples[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
    }
}

/**
 * Loudness of a whole recording as it streams past, measured like the accurate engines' windows: the [QuietAudio.p95FrameRms]
 * of each 1 s window, and the loudest of those. Used by the Fast (Vosk) path, which has no windows of its own, to tell a silent
 * or very quiet recording apart from one with speech the engine could not read.
 */
class LevelMeter(private val window: Int = 16_000) {
    private val buf = ShortArray(window)
    private var pos = 0

    /** Samples seen so far. */
    var samples = 0L
        private set

    /** Loudest window so far, as a 95th-percentile frame RMS in sample units. */
    var loudestP95 = 0.0
        private set

    val loudestDbfs: Double get() = QuietAudio.dbfs(loudestP95)

    fun accept(samples: ShortArray, count: Int) {
        this.samples += count
        var i = 0
        while (i < count) {
            val n = minOf(count - i, window - pos)
            System.arraycopy(samples, i, buf, pos, n)
            pos += n
            i += n
            if (pos == window) flush()
        }
    }

    /** Measures the last partial window. */
    fun finish() { if (pos > 0) flush() }

    private fun flush() {
        loudestP95 = maxOf(loudestP95, QuietAudio.p95FrameRms(buf, pos))
        pos = 0
    }
}
