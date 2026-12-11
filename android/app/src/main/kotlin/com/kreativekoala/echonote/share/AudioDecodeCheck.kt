package com.kreativekoala.echonote.share

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import java.io.File

/**
 * Opens a copied file the way transcription will (MediaExtractor, then a MediaCodec decoder) and decodes the first moment
 * of it. This is what "decode ok" means for the share events: an audio track exists, a decoder for it exists on this phone,
 * and it produced samples. It does not run speech recognition.
 *
 * Ogg Opus (WhatsApp voice notes) goes through the platform Opus decoder, which Android has shipped since 5.0.
 */
object AudioDecodeCheck {

    sealed interface Result {
        data class Ok(val durationMs: Long, val mime: String) : Result
        data class Fail(val failure: ShareFailure) : Result
    }

    private const val DEADLINE_MS = 4_000L

    fun check(file: File): Result {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            try {
                extractor.setDataSource(file.absolutePath)
            } catch (_: Exception) {
                return Result.Fail(ShareFailure.UNREADABLE)
            }
            var index = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { index = i; format = f; break }
            }
            if (index < 0 || format == null) return Result.Fail(ShareFailure.NO_AUDIO)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return Result.Fail(ShareFailure.NO_AUDIO)

            var durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else 0L
            if (durationMs <= 0L) durationMs = retrieverDurationMs(file)

            // Enforce the length limit before spending time decoding.
            ShareLimits.verdict(durationMs, file.length())?.let { return Result.Fail(it) }

            val decoderName = try { MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format) } catch (_: Exception) { null }
            codec = try {
                if (decoderName != null) MediaCodec.createByCodecName(decoderName) else MediaCodec.createDecoderByType(mime)
            } catch (_: Exception) { null }
            if (codec == null) return Result.Fail(ShareFailure.UNREADABLE)

            extractor.selectTrack(index)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val deadline = SystemClock.elapsedRealtime() + DEADLINE_MS
            var inputDone = false
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buf = codec.getInputBuffer(inIndex) ?: return Result.Fail(ShareFailure.UNREADABLE)
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outIndex >= 0) {
                    val produced = info.size > 0
                    codec.releaseOutputBuffer(outIndex, false)
                    if (produced) return Result.Ok(durationMs, mime)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
                    break
                }
            }
            return Result.Fail(ShareFailure.UNREADABLE)
        } catch (_: Exception) {
            return Result.Fail(ShareFailure.UNREADABLE)
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun retrieverDurationMs(file: File): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) { 0L } finally { try { r.release() } catch (_: Exception) {} }
    }
}
