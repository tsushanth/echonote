package com.kreativekoala.echonote.service

import android.content.Context
import android.net.ConnectivityManager
import com.kreativekoala.echonote.data.model.TranscriptionLanguage
import com.kreativekoala.echonote.measurement.FunnelLabels
import com.kreativekoala.echonote.measurement.ModelDownloadInfo
import com.kreativekoala.echonote.modeldl.DownloadErrorCode
import com.kreativekoala.echonote.modeldl.DownloadFile
import com.kreativekoala.echonote.modeldl.ModelDownloadException
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Downloads the Fast (Vosk) model of a language in the background BEFORE it is needed (2026-12-29).
 *
 * Why: until 1.15.30 the model was fetched only when the first transcription ran, i.e. after the first recording. A new user's
 * first recording therefore had no Vosk model for live words; on phones without the language installed for on-device
 * recognition (seen on vivo V2440 and Huawei NLA-LX1, reason `language_not_installed`) live words never showed at all, and on a
 * LAVA LZX419 the on-device recognizer started but never produced a word. Now the download starts at launch (see
 * [shouldPrefetchAtLaunch]) and again when a recording starts, and [LiveTranscriber] switches to the Vosk model the moment it
 * lands, in the same recording.
 *
 * The bytes are the same zip, in the same place, that Fast transcription downloads ([TranscriptionService] uses the same zip
 * path and folder and [ModelDownloader.ensureZip] runs one download per folder), so the two never download twice and an
 * interrupted download resumes from its `.part` file. Failures after the retries below are reported exactly like a failed
 * transcription download (failure report, `model_download_failed` event).
 */
class FastModelPrefetchCore(
    private val isOnDisk: (TranscriptionLanguage) -> Boolean,
    /** One full attempt (the downloader's own resume and retries included). Throws on failure. */
    private val attempt: (TranscriptionLanguage) -> Unit,
    /** Wraps the whole sequence of attempts once (analytics start/complete/fail). */
    private val track: (TranscriptionLanguage, () -> Unit) -> Unit = { _, block -> block() },
    /** The last attempt failed: report it. */
    private val onFinalFailure: (TranscriptionLanguage, Throwable) -> Unit = { _, _ -> },
    private val runInBackground: (Runnable) -> Unit,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    /** Waits before the 2nd, 3rd, ... attempt when the failure is worth retrying ([isRetryable]). */
    private val retryDelaysMs: List<Long> = listOf(30_000L, 120_000L),
) {
    enum class State { IDLE, RUNNING, READY, FAILED }

    private val lock = Any()
    private val states = HashMap<TranscriptionLanguage, State>()
    private val listeners = CopyOnWriteArrayList<(TranscriptionLanguage, Boolean) -> Unit>()

    /** Called with (language, true) when its model is on disk, (language, false) when the download finally failed. */
    fun addListener(l: (TranscriptionLanguage, Boolean) -> Unit) { listeners += l }

    fun state(language: TranscriptionLanguage): State = synchronized(lock) {
        if (safeOnDisk(language)) State.READY else states[language] ?: State.IDLE
    }

    /**
     * Starts the download unless the model is on disk or a download is already running. A language that failed before is tried
     * again (a later recording start is the retry after a network that was down). Returns the state after the call.
     */
    fun request(language: TranscriptionLanguage): State {
        if (!language.hasVosk) return State.IDLE
        synchronized(lock) {
            if (safeOnDisk(language)) { states[language] = State.READY; return State.READY }
            if (states[language] == State.RUNNING) return State.RUNNING
            states[language] = State.RUNNING
        }
        try {
            runInBackground(Runnable { runDownload(language) })
        } catch (t: Throwable) {
            synchronized(lock) { states[language] = State.FAILED }
            return State.FAILED
        }
        return State.RUNNING
    }

    private fun runDownload(language: TranscriptionLanguage) {
        var ok = false
        try {
            track(language) {
                var tries = 0
                while (true) {
                    try {
                        attempt(language)
                        break
                    } catch (e: Throwable) {
                        if (e is java.util.concurrent.CancellationException) throw e
                        if (tries >= retryDelaysMs.size || !isRetryable(e)) {
                            onFinalFailure(language, e)
                            throw e
                        }
                        sleep(retryDelaysMs[tries])
                        tries++
                        if (safeOnDisk(language)) break // a transcription installed it meanwhile
                    }
                }
            }
            ok = safeOnDisk(language)
        } catch (_: Throwable) {
            ok = false
        }
        synchronized(lock) { states[language] = if (ok) State.READY else State.FAILED }
        for (l in listeners) try { l(language, ok) } catch (_: Throwable) {}
    }

    private fun safeOnDisk(language: TranscriptionLanguage): Boolean = try { isOnDisk(language) } catch (_: Throwable) { false }

    companion object {
        /** Network trouble is worth another try; a full phone, a bad file or a refused address is not. */
        fun isRetryable(e: Throwable): Boolean = when (e) {
            is ModelDownloadException -> when (e.code) {
                DownloadErrorCode.OFFLINE, DownloadErrorCode.TIMEOUT, DownloadErrorCode.RETRIES_EXHAUSTED, DownloadErrorCode.BAD_RESPONSE -> true
                DownloadErrorCode.HTTP_STATUS -> (e.httpStatus ?: 0).let { it == 408 || it == 429 || it >= 500 }
                else -> false
            }
            is IOException -> true
            else -> false
        }

        /**
         * At launch: download when the first transcription would download it anyway (Fast is the engine that runs for this
         * language), on any network; when only live words need it, on an unmetered network only.
         */
        fun shouldPrefetchAtLaunch(hasVosk: Boolean, onDisk: Boolean, fastRunsTranscription: Boolean, liveEnabled: Boolean, unmetered: Boolean): Boolean =
            hasVosk && !onDisk && (fastRunsTranscription || (liveEnabled && unmetered))
    }
}

@Singleton
class FastModelPrefetcher @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "fast-model-prefetch").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 1 } }

    val core = FastModelPrefetchCore(
        isOnDisk = { isOnDisk(it) },
        attempt = { attemptDownload(it) },
        track = { language, block ->
            val pack = language.vosk
            if (pack == null) block() else Funnel.trackModelDownload({ info(language, pack.sizeBytes) }, block)
        },
        onFinalFailure = { language, e -> ModelDownloader.reportFailure(e, language.modelDirName, null) },
        runInBackground = { executor.execute(it) },
    )

    fun isOnDisk(language: TranscriptionLanguage): Boolean =
        language.hasVosk && File(context.filesDir, language.modelDirName).let { it.exists() && it.list()?.isNotEmpty() == true }

    fun request(language: TranscriptionLanguage): FastModelPrefetchCore.State = core.request(language)

    fun unmetered(): Boolean = try {
        (context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.let { !it.isActiveNetworkMetered } ?: false
    } catch (_: Throwable) { false }

    private fun attemptDownload(language: TranscriptionLanguage) {
        val pack = language.vosk ?: return
        ModelDownloader.ensureZip(
            File(context.filesDir, language.modelDirName),
            voskZipFile(context, language),
            DownloadFile(listOf(pack.url), pack.zipName, pack.sizeBytes, pack.sha256),
            com.kreativekoala.echonote.modeldl.DownloadEnvironment(isOnline = { ConnectivityProbe.isOnline(context) })
        ) { }
    }

    private fun info(language: TranscriptionLanguage, bytes: Long) = ModelDownloadInfo(
        language = FunnelLabels.transcriptionLanguage(language),
        engine = AsrEngine.VOSK.name.lowercase(),
        size = FunnelLabels.sizeBucket(bytes),
        free = FunnelLabels.freeSpaceBucket(context.filesDir.usableSpace)
    )

    companion object {
        /** The one zip path for a language's Vosk download, shared with [TranscriptionService] so a `.part` is resumed by either. */
        fun voskZipFile(context: Context, language: TranscriptionLanguage) = File(context.cacheDir, "vosk-model-${language.name.lowercase()}.zip")
    }
}
