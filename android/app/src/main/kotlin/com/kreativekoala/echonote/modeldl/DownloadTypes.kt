package com.kreativekoala.echonote.modeldl

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException

/*
 * modeldl: a small, self-contained model download engine (resume, retries, free-space check, SHA-256, archives).
 *
 * It depends on nothing outside the JDK and has no Android types, no logging and no app classes, so it can move into
 * a shared library (the planned ModelKit) unchanged. The app glue (progress, failure reports, file layout) lives in
 * com.kreativekoala.echonote.service.ModelDownloader.
 */

/**
 * One file to fetch. [urls] are tried in order (mirrors); every URL must serve the same bytes. [sizeBytes] is exact and
 * required. [sha256] is lower-case hex; null means no pinned hash exists, in which case the size is checked and the hash
 * seen on the first download is recorded locally and marked unverified (see [Sha256Record]).
 */
class DownloadFile(val urls: List<String>, val fileName: String, val sizeBytes: Long, val sha256: String?) {
    init {
        require(urls.isNotEmpty()) { "no URL" }
        require(sizeBytes > 0) { "size must be known" }
    }
}

/**
 * Fixed failure codes. [message] is the only text that goes into an exception, so it can be shown and reported as is.
 * These are technical, English-only diagnostics (they are also the text of failure reports, matched by the sanitizer's
 * allow-list), shown to the user only as the bracketed detail of the translated "could not download" message.
 */
enum class DownloadErrorCode(val message: String) {
    /** Not enough free storage; the exception carries the numbers and the message ends with the MB needed. */
    NO_SPACE("Not enough free storage"), // i18n-ok
    OFFLINE("No internet connection"), // i18n-ok
    TIMEOUT("The connection timed out"), // i18n-ok
    HTTP_STATUS("Download failed"), // i18n-ok
    BAD_RESPONSE("The model server sent an unexpected response"), // i18n-ok
    INSECURE_URL("The model address is not secure"), // i18n-ok
    SIZE_MISMATCH("Downloaded model failed its size check"), // i18n-ok
    HASH_MISMATCH("Downloaded model failed its integrity check"), // i18n-ok
    ARCHIVE_UNREADABLE("The model archive could not be unpacked"), // i18n-ok
    ARCHIVE_ENTRY_SIZE("Archive entry has an unexpected size"), // i18n-ok
    ARCHIVE_ENTRY_HASH("Extracted file failed its integrity check"), // i18n-ok
    ARCHIVE_ENTRY_MISSING("Archive is missing a model file"), // i18n-ok
    RETRIES_EXHAUSTED("The download kept failing"), // i18n-ok
    STORAGE_ERROR("Could not save a model file") // i18n-ok
}

/**
 * A download failed for good. [code] is fixed; [httpStatus] is set for [DownloadErrorCode.HTTP_STATUS]; [actualBytes]
 * and [expectedBytes] for the size and hash codes (so a caller can tell short from long from corrupt). Messages never
 * contain a URL, a path or a file name.
 */
class ModelDownloadException(
    val code: DownloadErrorCode,
    val httpStatus: Int? = null,
    val actualBytes: Long = -1,
    val expectedBytes: Long = -1,
    cause: Throwable? = null,
    message: String = when (code) {
        DownloadErrorCode.HTTP_STATUS -> "Download failed (HTTP $httpStatus)" // i18n-ok
        else -> code.message
    }
) : IllegalStateException(message, cause)

/** The caller cancelled. A [CancellationException], so coroutine and failure-reporter code treat it as control flow. */
class DownloadCancelledException : CancellationException("Download cancelled")

/** Retry schedule: exponential backoff with jitter, capped, and a cap on attempts. */
class RetryPolicy(
    /** Consecutive failed attempts that made no progress before giving up on one URL. */
    val maxAttemptsWithoutProgress: Int = 5,
    /** Hard cap on attempts per URL, progress or not. */
    val maxAttempts: Int = 40,
    val baseDelayMs: Long = 1_000,
    val maxDelayMs: Long = 30_000,
    /** 0 until 1; injected so tests are deterministic. */
    val random: () -> Double = { Math.random() },
    /** How long to wait for the network to come back when [DownloadEnvironment.isOnline] says it is gone; not counted as an attempt. */
    val offlineWaitMs: Long = 120_000
) {
    /** Delay before retry number [failureIndex] (0 is the first retry): half fixed, half random ("equal jitter"), capped. */
    fun delayMs(failureIndex: Int, serverHintMs: Long = 0): Long {
        val exp = baseDelayMs * (1L shl failureIndex.coerceIn(0, 20))
        val capped = minOf(maxDelayMs, exp)
        val jittered = capped / 2 + (random() * (capped / 2)).toLong()
        return maxOf(jittered, minOf(serverHintMs, maxDelayMs))
    }
}

/** Sleeps, waking early (and returning) when [isCancelled] turns true. Injected so tests do not wait. */
fun interface Sleeper {
    fun sleep(ms: Long, isCancelled: () -> Boolean)
}

object RealSleeper : Sleeper {
    override fun sleep(ms: Long, isCancelled: () -> Boolean) {
        var left = ms
        while (left > 0 && !isCancelled()) {
            val slice = minOf(left, 100L)
            Thread.sleep(slice)
            left -= slice
        }
    }
}

/**
 * Everything the downloader needs from the outside world, with real defaults. (The default free-space probe is plain
 * `File.usableSpace` so this file stays free of Android types; an app may pass one based on StorageManager instead.)
 */
@Suppress("UsableSpace")
class DownloadEnvironment(
    val retry: RetryPolicy = RetryPolicy(),
    val sleeper: Sleeper = RealSleeper,
    /** Free bytes where [File] lives; 0 means "unknown" and skips the check. */
    val freeSpace: (File) -> Long = { it.usableSpace },
    val isCancelled: () -> Boolean = { false },
    /** False while the device has no network; the downloader then waits (see [RetryPolicy.offlineWaitMs]) instead of burning attempts. */
    val isOnline: () -> Boolean = { true },
    val open: (String) -> HttpURLConnection = { URL(it).openConnection() as HttpURLConnection },
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 30_000,
    val nowMs: () -> Long = { System.currentTimeMillis() },
    /** Test hook: which non-https URLs may be opened. Production never allows any, so a cleartext URL or redirect is refused. */
    internal var cleartextAllowed: (URL) -> Boolean = { false }
) {
    fun checkCancelled() { if (isCancelled()) throw DownloadCancelledException() }

    /** Model files are native-parsed data: only https, and a redirect to http is as bad as a plain http URL. */
    fun requireSecure(url: String) {
        val parsed = try { URL(url) } catch (e: java.net.MalformedURLException) { throw ModelDownloadException(DownloadErrorCode.INSECURE_URL, cause = e) }
        if (!parsed.protocol.equals("https", ignoreCase = true) && !cleartextAllowed(parsed)) throw ModelDownloadException(DownloadErrorCode.INSECURE_URL)
    }
}

/** What a finished download tells the caller. */
class DownloadResult(
    val file: File,
    val sha256: String,
    /** True when [sha256] was compared to a pinned hash; false when it is only the hash seen on this download. */
    val verified: Boolean,
    /** Bytes already on disk from an earlier attempt when this run started (0 for a fresh download). */
    val resumedFromBytes: Long,
    /** Index into [DownloadFile.urls] of the URL that served it. */
    val urlIndex: Int,
    val attempts: Int
)

/**
 * One download of a given model at a time, process-wide. Two callers (the player and the editor both start transcriptions)
 * would otherwise append to the same `.part` and delete each other's staging folders and archives. The second caller waits
 * for the first, then finds the model installed. [key] is the model's folder.
 */
object SingleFlight {
    private val locks = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()

    fun <T> run(key: String, isCancelled: () -> Boolean = { false }, block: () -> T): T {
        val lock = locks.computeIfAbsent(key) { java.util.concurrent.locks.ReentrantLock() }
        while (!lock.tryLock(200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            if (isCancelled()) throw DownloadCancelledException()
        }
        try { return block() } finally { lock.unlock() }
    }
}
