package com.kreativekoala.echonote.share

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.repository.RecordingRepository
import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason
import com.kreativekoala.echonote.service.Funnel
import com.kreativekoala.echonote.service.audio.AudioPcmDecoder
import com.kreativekoala.echonote.util.Constants
import com.kreativekoala.echonote.util.DateFormatting
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import com.kreativekoala.echonote.feedback.ActionTrail
import com.kreativekoala.enjoy.SessionTrail
import javax.inject.Singleton

/**
 * Turns a shared `content://` URI into a normal recording: reads it through the ContentResolver (the sender grants access
 * to that one URI; no storage permission is involved), copies it to the app cache, checks that it decodes, then moves it into
 * the recordings folder and adds the row. A failure leaves nothing behind.
 */
@Singleton
class SharedAudioImporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: RecordingRepository
) {
    sealed interface Outcome {
        data class Ok(val recordingId: String) : Outcome
        data class Fail(val failure: ShareFailure) : Outcome
    }

    /**
     * [index] only keeps names and list order stable when several files arrive in one share. Each file also ends "import" in
     * SessionTrail (feedback/ActionTrail.kt): ok, failed with the [ShareFailure] code, or cancelled. Memory only.
     */
    suspend fun import(uri: Uri, index: Int): Outcome {
        val trail = SessionTrail.start(ActionTrail.IMPORT)
        val outcome = try {
            importOnce(uri, index)
        } catch (e: kotlinx.coroutines.CancellationException) {
            trail.cancelled()
            throw e
        }
        when (outcome) {
            is Outcome.Ok -> trail.ok()
            is Outcome.Fail -> trail.failed(outcome.failure.code)
        }
        return outcome
    }

    private suspend fun importOnce(uri: Uri, index: Int): Outcome = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val cacheDir = File(context.cacheDir, "share_in").also { it.mkdirs() }
        val temp = File(cacheDir, "in_${System.nanoTime()}.tmp")
        try {
            val mime = try { resolver.getType(uri) } catch (_: Exception) { null }
            val displayName = displayName(uri)

            try {
                val input = resolver.openInputStream(uri) ?: return@withContext fail(ShareFailure.COPY_FAILED)
                input.use { src ->
                    FileOutputStream(temp).use { out ->
                        SharedAudio.copyCapped(src, out, ShareLimits.MAX_BYTES, onChunk = { ensureActive() })
                    }
                }
            } catch (e: SharedAudio.TooLarge) {
                return@withContext fail(ShareFailure.TOO_LONG)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext fail(if (SharedAudio.isNoSpace(e)) ShareFailure.NO_SPACE else ShareFailure.COPY_FAILED)
            }
            ensureActive()
            if (temp.length() <= 0L) return@withContext fail(ShareFailure.COPY_FAILED)

            val checked = AudioDecodeCheck.check(temp)
            if (checked is AudioDecodeCheck.Result.Fail) return@withContext fail(checked.failure, checked.info, mime)
            checked as AudioDecodeCheck.Result.Ok

            val stamp = System.currentTimeMillis()
            val recDir = File(context.filesDir, Constants.RECORDINGS_DIRECTORY).also { it.mkdirs() }
            val dest = File(recDir, SharedAudio.fileName(stamp, index, SharedAudio.extensionForContainer(checked.info.container) ?: SharedAudio.extensionFor(mime, displayName)))
            val size = temp.length()
            if (!temp.renameTo(dest)) {
                try {
                    temp.copyTo(dest, overwrite = true)
                    temp.delete()
                } catch (e: Exception) {
                    dest.delete()
                    return@withContext fail(if (SharedAudio.isNoSpace(e)) ShareFailure.NO_SPACE else ShareFailure.COPY_FAILED)
                }
            }

            val recording = Recording(
                title = SharedAudio.titleFor(displayName, DateFormatting.formatDateTime(stamp)),
                // Later files in one share sort above earlier ones the way a normal list does, newest first.
                dateCreated = stamp + index,
                dateModified = stamp + index,
                duration = checked.durationMs,
                fileUri = dest.absolutePath,
                fileSize = size
            )
            try {
                repository.insertRecording(recording)
            } catch (e: Exception) {
                dest.delete()
                return@withContext fail(ShareFailure.COPY_FAILED)
            }
            checked.info.let { Funnel.shareDecode(ok = true, reason = null, container = it.container, codec = it.codec, decoder = it.decoder) }
            Outcome.Ok(recording.id)
        } finally {
            temp.delete()
        }
    }

    private fun fail(failure: ShareFailure): Outcome {
        Funnel.shareDecode(ok = false, reason = failure.code)
        return Outcome.Fail(failure)
    }

    /**
     * A file that copied but did not decode: the closed labels go to analytics and to the failure reporter (what the file is,
     * the MIME type class the sender gave, the codec, which step failed), so the formats that still fail can be added.
     */
    private fun fail(failure: ShareFailure, info: AudioPcmDecoder.Info, mime: String?): Outcome {
        Funnel.shareDecode(ok = false, reason = failure.code, container = info.container, codec = info.codec, stage = info.stage)
        if (failure == ShareFailure.UNREADABLE || failure == ShareFailure.NO_AUDIO) {
            FailureReporter.failure(
                ReportFlow.SHARE_IMPORT, info.error,
                if (failure == ShareFailure.NO_AUDIO) ReportReason.NO_AUDIO else ReportReason.DECODE_FAILED,
                mapOf(
                    "container" to info.container, "codec" to info.codec, "decode_stage" to info.stage.ifEmpty { "none" },
                    "mime" to SharedAudio.mimeClass(mime)
                )
            )
        }
        return Outcome.Fail(failure)
    }

    private fun displayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) { null }
}
