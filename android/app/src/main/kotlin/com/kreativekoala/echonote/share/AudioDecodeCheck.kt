package com.kreativekoala.echonote.share

import android.media.MediaMetadataRetriever
import android.os.SystemClock
import com.kreativekoala.echonote.service.audio.AudioPcmDecoder
import com.kreativekoala.echonote.service.audio.AudioSniff
import java.io.File

/**
 * Opens a copied file the way transcription will ([AudioPcmDecoder]: the platform extractor and decoders, then the WAV,
 * Ogg Opus and AMR fallbacks) and decodes the first moment of it. This is what "decode ok" means for the share events: an
 * audio track exists, something on this phone decodes it, and it produced samples. It does not run speech recognition.
 *
 * [Result.info] carries closed labels (container, codec, decoder, failure stage) for analytics; never names or paths.
 */
object AudioDecodeCheck {

    sealed interface Result {
        val info: AudioPcmDecoder.Info
        data class Ok(val durationMs: Long, val codec: String, override val info: AudioPcmDecoder.Info) : Result
        data class Fail(val failure: ShareFailure, override val info: AudioPcmDecoder.Info) : Result
    }

    /** Time allowed for the first samples, fallbacks included. */
    private const val DEADLINE_MS = 6_000L

    fun check(file: File): Result {
        var durationMs = try { AudioPcmDecoder.durationMs(file.absolutePath) } catch (_: Exception) { 0L }
        if (durationMs <= 0L) durationMs = retrieverDurationMs(file)

        // Enforce the length limit before spending time decoding.
        ShareLimits.verdict(durationMs, file.length())?.let { failure ->
            val info = AudioPcmDecoder.Info().apply { container = AudioSniff.container(file); stage = "limit" }
            return Result.Fail(failure, info)
        }

        val deadline = SystemClock.elapsedRealtime() + DEADLINE_MS
        var gotSamples = false
        val result = try {
            AudioPcmDecoder.decode(
                file.absolutePath,
                shouldStop = { gotSamples || SystemClock.elapsedRealtime() > deadline }
            ) { mono, _ -> if (mono.isNotEmpty()) gotSamples = true }
        } catch (e: Exception) {
            val info = AudioPcmDecoder.Info().apply { container = AudioSniff.container(file); stage = "decode"; error = e }
            return Result.Fail(ShareFailure.UNREADABLE, info)
        }
        val info = result.info
        if (result.ok) {
            if (durationMs <= 0L) durationMs = info.durationMs
            return Result.Ok(durationMs, info.codec, info)
        }
        return Result.Fail(if (info.stage == "no_track") ShareFailure.NO_AUDIO else ShareFailure.UNREADABLE, info)
    }

    private fun retrieverDurationMs(file: File): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) { 0L } finally { try { r.release() } catch (_: Exception) {} }
    }
}
