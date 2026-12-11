package com.kreativekoala.echonote.service

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * Disk cache of computed waveforms, one small binary file per recording. An entry is valid only while the
 * audio file keeps the length and lastModified it had when the waveform was computed, so a trimmed or
 * enhanced file is decoded again. Lives under cacheDir; if the OS clears it the waveform is simply recomputed.
 */
class WaveformCache(private val dir: File) {

    fun get(recordingId: String, audio: File): FloatArray? = try {
        DataInputStream(entry(recordingId).inputStream().buffered()).use { input ->
            if (input.readInt() != MAGIC) return null
            if (input.readLong() != audio.length() || input.readLong() != audio.lastModified()) return null
            val count = input.readInt()
            if (count !in 1..MAX_SAMPLES) return null
            FloatArray(count) { input.readFloat() }
        }
    } catch (_: Exception) {
        null
    }

    fun put(recordingId: String, audio: File, samples: FloatArray) {
        // All zeros is what a failed decode returns; don't pin that, so the next open retries.
        if (samples.size !in 1..MAX_SAMPLES || samples.all { it == 0f } || !audio.exists()) return
        try {
            dir.mkdirs()
            val tmp = File(dir, "${fileName(recordingId)}.tmp")
            DataOutputStream(tmp.outputStream().buffered()).use { out ->
                out.writeInt(MAGIC)
                out.writeLong(audio.length())
                out.writeLong(audio.lastModified())
                out.writeInt(samples.size)
                samples.forEach { out.writeFloat(it) }
            }
            if (!tmp.renameTo(entry(recordingId))) tmp.delete()
        } catch (_: Exception) {
            // A cache write failure only costs a recompute next time.
        }
    }

    /** Returns the cached waveform for [audio] when still valid, else runs [compute] and stores its result. */
    fun getOrCompute(recordingId: String, audio: File, compute: () -> FloatArray): FloatArray =
        get(recordingId, audio) ?: compute().also { put(recordingId, audio, it) }

    private fun entry(recordingId: String) = File(dir, fileName(recordingId))

    private fun fileName(recordingId: String) = recordingId.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".wf"

    private companion object {
        const val MAGIC = 0x57465631 // "WFV1"
        const val MAX_SAMPLES = 10_000
    }
}
