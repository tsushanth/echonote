package com.kreativekoala.echonote.modeldl

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Downloads one file to `<dir>/<fileName>` so that a dropped connection, a killed process or a flaky network costs
 * only the bytes not yet received.
 *
 * - Bytes go to `<fileName>.part`, next to a small `.part.meta` file with the URL, the size and the server's validator
 *   (strong ETag, else Last-Modified). A later run continues from the end of the `.part` with `Range: bytes=N-` and
 *   `If-Range: <validator>`. Real hosts (Hugging Face, GitHub) ignore If-Range, so a 206 whose own validator differs from the
 *   stored one is also treated as "another version": the part is dropped and the download restarts from byte 0. The pinned
 *   hash at the end remains the last line of defence (and the only one when a host sends no validator).
 * - 206 is appended after its Content-Range is checked; 200 (Range ignored, or object changed) restarts from byte 0;
 *   416 restarts (the object is shorter than what we hold); a complete `.part` skips the network and goes to verification.
 * - Transient failures (I/O errors, timeouts, 408, 429, 5xx, a body that ends early) retry with backoff and jitter;
 *   attempts that made progress do not count toward the limit. Permanent ones (other 4xx, wrong size, wrong hash) move
 *   on to the next mirror, then fail.
 * - The finished file is size- and SHA-256-checked, fsynced and moved into place atomically. A bad file is deleted and
 *   reported, never kept. If a resumed download fails its hash it is retried once from byte 0 before it counts as bad.
 * - Cancellation keeps the `.part` for the next run. Disk-full also keeps it. Parts untouched for a week are swept by
 *   [sweepStaleParts].
 */
class ResumableDownloader(private val env: DownloadEnvironment = DownloadEnvironment()) {

    /** Failure of one attempt that is worth retrying. */
    private class Transient(val progressed: Long, cause: Throwable?, val serverHintMs: Long = 0, val retryNow: Boolean = false) :
        Exception(cause?.javaClass?.simpleName, cause, false, false)

    /**
     * Downloads [file] into [destDir], reporting total bytes held so far (resumed bytes included) to [onBytes].
     * [extraBytesNeeded] is space the caller will need after the download, such as an archive's extracted files.
     */
    fun download(file: DownloadFile, destDir: File, extraBytesNeeded: Long = 0, onBytes: (Long) -> Unit = {}): DownloadResult {
        env.checkCancelled()
        file.urls.forEach(env::requireSecure) // before anything is created or any host is contacted
        destDir.mkdirs()
        var lastError: ModelDownloadException? = null
        for ((index, url) in file.urls.withIndex()) {
            try {
                return downloadFrom(file, url, index, destDir, extraBytesNeeded, onBytes)
            } catch (e: ModelDownloadException) {
                if (e.code == DownloadErrorCode.NO_SPACE || e.code == DownloadErrorCode.STORAGE_ERROR) throw e
                lastError = e
                // A part is only continued on another host when its bytes will be hash-checked at the end.
                if (file.sha256 == null) deletePart(destDir, file)
            }
        }
        throw lastError!!
    }

    private fun downloadFrom(file: DownloadFile, url: String, urlIndex: Int, dir: File, extra: Long, onBytes: (Long) -> Unit): DownloadResult {
        val policy = env.retry
        var noProgress = 0
        var attempts = 0
        var cleanRestartUsed = false
        var firstExisting = -1L
        var lastCause: Throwable? = null
        var offlineWaitedMs = 0L // one budget per URL, so a wrong "offline" answer can delay a download by at most offlineWaitMs
        while (true) {
            env.checkCancelled()
            if (attempts >= policy.maxAttempts) throw exhausted(lastCause)
            attempts++
            val existing = prepareExisting(file, url, dir)
            if (firstExisting < 0) firstExisting = existing
            checkSpace(dir, file.sizeBytes - existing + extra)
            try {
                // How many of the file's bytes came from an earlier request (0 when this one started from byte 0).
                val keptBytes = if (existing < file.sizeBytes) fetch(file, url, dir, existing, onBytes) else { onBytes(existing); existing }
                val part = partOf(dir, file)
                val actualHash = sha256Of(part)
                if (file.sha256 != null && actualHash != file.sha256) {
                    val resumed = keptBytes > 0
                    deletePart(dir, file)
                    if (resumed && !cleanRestartUsed) { cleanRestartUsed = true; continue }
                    throw ModelDownloadException(DownloadErrorCode.HASH_MISMATCH, actualBytes = file.sizeBytes, expectedBytes = file.sizeBytes)
                }
                val target = File(dir, file.fileName)
                moveIntoPlace(part, target)
                metaOf(dir, file).delete()
                if (file.sha256 == null) Sha256Record.write(target, actualHash)
                return DownloadResult(target, actualHash, file.sha256 != null, firstExisting, urlIndex, attempts)
            } catch (t: Transient) {
                lastCause = t.cause ?: lastCause
                if (t.progressed > 0) noProgress = 0 else noProgress++
                if (t.retryNow) continue
                if (noProgress >= policy.maxAttemptsWithoutProgress) throw exhausted(lastCause)
                offlineWaitedMs += waitForNetwork(policy.offlineWaitMs - offlineWaitedMs)
                env.sleeper.sleep(policy.delayMs(maxOf(0, noProgress - 1), t.serverHintMs), env.isCancelled)
            }
        }
    }

    /** Validates what an earlier run left behind and returns how many of its bytes may be kept (0 deletes it all). */
    private fun prepareExisting(file: DownloadFile, url: String, dir: File): Long {
        val part = partOf(dir, file)
        if (!part.exists()) { metaOf(dir, file).delete(); return 0 }
        val length = part.length()
        if (length > file.sizeBytes) { deletePart(dir, file); return 0 }
        if (length == file.sizeBytes) return length
        val meta = Meta.read(metaOf(dir, file))
        // Without a pinned hash the only protection against splicing two objects is knowing it is the same URL and size.
        val provablySame = meta != null && meta.size == file.sizeBytes && meta.url == url
        if (file.sha256 == null && !provablySame) { deletePart(dir, file); return 0 }
        if (meta != null && meta.size != file.sizeBytes) { deletePart(dir, file); return 0 }
        return length
    }

    /**
     * One request. Returns normally when the `.part` now holds exactly [DownloadFile.sizeBytes] bytes, and says how many of
     * them were already there before the request (0 when the server sent the whole file).
     */
    private fun fetch(file: DownloadFile, url: String, dir: File, existing: Long, onBytes: (Long) -> Unit): Long {
        val part = partOf(dir, file)
        val meta = metaOf(dir, file)
        val (conn, status) = connect(url, existing, Meta.read(meta)?.validator.orEmpty())
        try {

            var append = false
            when {
                status == HttpURLConnection.HTTP_PARTIAL -> {
                    val range = ContentRange.parse(conn.getHeaderField("Content-Range"))
                    val ok = existing > 0 && range != null && range.start == existing && range.end >= range.start &&
                        (range.total == null || range.total == file.sizeBytes)
                    if (!ok) {
                        deletePart(dir, file)
                        // Without a Range request there is no valid 206; with one, a bad Content-Range is retried from scratch.
                        if (existing == 0L) throw ModelDownloadException(DownloadErrorCode.BAD_RESPONSE)
                        throw Transient(0, null, retryNow = true)
                    }
                    // Hugging Face and GitHub ignore If-Range and answer 206 even when the object changed, so the server's
                    // answer is not trusted: when both sides have a validator of the same kind and they differ, the part
                    // belongs to another version of the file. Drop it and start over rather than splice two versions.
                    val stored = Meta.read(meta)?.validator.orEmpty()
                    val current = validatorOf(conn)
                    if (validatorsDiffer(stored, current)) {
                        deletePart(dir, file)
                        throw Transient(0, null, retryNow = true)
                    }
                    append = true
                }
                status == HttpURLConnection.HTTP_OK -> {
                    val length = conn.contentLengthLong
                    if (length >= 0 && length != file.sizeBytes) {
                        deletePart(dir, file)
                        throw ModelDownloadException(DownloadErrorCode.SIZE_MISMATCH, actualBytes = length, expectedBytes = file.sizeBytes)
                    }
                    // The server ignored Range (or its If-Range check failed because the object changed): start over.
                    Meta(url, file.sizeBytes, validatorOf(conn)).write(meta)
                }
                status == 416 -> {
                    // We asked for bytes the object does not have: what we hold is not a prefix of it. Restart from 0.
                    deletePart(dir, file)
                    if (existing == 0L) throw ModelDownloadException(DownloadErrorCode.HTTP_STATUS, httpStatus = status)
                    throw Transient(0, null, retryNow = true)
                }
                status == 408 || status == 429 || status in 500..599 ->
                    throw Transient(0, null, serverHintMs = retryAfterMs(conn))
                else -> throw ModelDownloadException(DownloadErrorCode.HTTP_STATUS, httpStatus = status)
            }
            if (append) {
                // Keep the validator from the first response; some servers omit it on 206.
                if (Meta.read(meta) == null) Meta(url, file.sizeBytes, validatorOf(conn)).write(meta)
            }

            val input = try { conn.inputStream } catch (e: IOException) { throw Transient(0, e) }
            var progressed = 0L
            val base = if (append) existing else 0L
            val out = try { FileOutputStream(part, append) } catch (e: IOException) { throw storageError(e, file.sizeBytes - base) }
            try {
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    env.checkCancelled()
                    val n = try { input.read(buffer) } catch (e: IOException) { throw Transient(progressed, e) }
                    if (n < 0) break
                    env.checkCancelled() // a cancel that arrived while read() was blocked must not write one more chunk
                    try { out.write(buffer, 0, n) } catch (e: IOException) { throw storageError(e, file.sizeBytes - base - progressed) }
                    progressed += n
                    onBytes(base + progressed)
                }
                out.flush()
                try { out.fd.sync() } catch (_: IOException) { /* best effort */ }
            } finally {
                try { out.close() } catch (_: IOException) { /* nothing more to do */ }
            }
            val length = part.length()
            if (length > file.sizeBytes) {
                deletePart(dir, file)
                throw ModelDownloadException(DownloadErrorCode.SIZE_MISMATCH, actualBytes = length, expectedBytes = file.sizeBytes)
            }
            // A body that ends early (no Content-Length to catch it, or a proxy that closed cleanly) is a dropped connection.
            if (length < file.sizeBytes) throw Transient(progressed, IOException("body ended early"))
            return base
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Opens [url] and follows redirects by hand (Hugging Face and GitHub both redirect to a CDN), so that every hop must be
     * https and every hop carries the same Range and If-Range. Returns the final connection with its status already read.
     */
    private fun connect(url: String, existing: Long, validator: String): Pair<HttpURLConnection, Int> {
        var target = url
        for (hop in 0..MAX_REDIRECTS) {
            env.requireSecure(target)
            val conn: HttpURLConnection = try { env.open(target) } catch (e: IOException) { throw Transient(0, e) }
            conn.requestMethod = "GET"
            conn.connectTimeout = env.connectTimeoutMs
            conn.readTimeout = env.readTimeoutMs
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Accept-Encoding", "identity") // a compressed body would hide the real length and break Range
            if (existing > 0) {
                conn.setRequestProperty("Range", "bytes=$existing-")
                if (validator.isNotEmpty()) conn.setRequestProperty("If-Range", validator)
            }
            val status = try { conn.responseCode } catch (e: IOException) { conn.disconnect(); throw Transient(0, e) }
            if (status !in REDIRECTS) return conn to status
            val location = conn.getHeaderField("Location")
            conn.disconnect()
            if (location.isNullOrBlank()) throw ModelDownloadException(DownloadErrorCode.BAD_RESPONSE)
            target = try { java.net.URL(java.net.URL(target), location).toString() } catch (e: java.net.MalformedURLException) { throw ModelDownloadException(DownloadErrorCode.BAD_RESPONSE, cause = e) }
        }
        throw ModelDownloadException(DownloadErrorCode.BAD_RESPONSE) // redirect loop
    }

    /**
     * While [DownloadEnvironment.isOnline] says there is no network, waits (one second at a time, at most [budgetMs]) instead of
     * spending retry attempts. Fails open: when the budget is used up, or the check itself throws, the download carries on
     * and the next attempt succeeds or fails on its own merits. Returns how long it waited.
     */
    private fun waitForNetwork(budgetMs: Long): Long {
        var waited = 0L
        while (waited < budgetMs && !online()) {
            env.checkCancelled()
            env.sleeper.sleep(1_000, env.isCancelled)
            waited += 1_000
        }
        return waited
    }

    private fun online(): Boolean = try { env.isOnline() } catch (_: Exception) { true }

    private fun exhausted(cause: Throwable?): ModelDownloadException {
        val code = when (cause) {
            is UnknownHostException -> DownloadErrorCode.OFFLINE
            is SocketTimeoutException -> DownloadErrorCode.TIMEOUT
            else -> DownloadErrorCode.RETRIES_EXHAUSTED
        }
        return ModelDownloadException(code, cause = cause)
    }

    /** Throws [ModelDownloadException] NO_SPACE when [dir] cannot take [neededBytes] plus the safety margin. */
    fun checkSpace(dir: File, neededBytes: Long) {
        if (neededBytes <= 0) return
        val free = env.freeSpace(dir.takeIf { it.exists() } ?: dir.parentFile ?: dir)
        if (free <= 0) return // unknown (some file systems report 0): do not block on a guess
        val required = Space.required(neededBytes)
        if (free < required) throw Space.exception(required)
    }

    private fun storageError(e: IOException, stillNeeded: Long): ModelDownloadException {
        val m = e.message.orEmpty()
        return if (m.contains("ENOSPC") || m.contains("No space left", ignoreCase = true)) Space.exception(Space.required(stillNeeded), e)
        else ModelDownloadException(DownloadErrorCode.STORAGE_ERROR, cause = e)
    }

    companion object {
        private const val MAX_REDIRECTS = 5
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        const val PART_SUFFIX = ".part"
        const val META_SUFFIX = ".meta"

        fun partOf(dir: File, file: DownloadFile) = File(dir, file.fileName + PART_SUFFIX)
        fun metaOf(dir: File, file: DownloadFile) = File(dir, file.fileName + PART_SUFFIX + META_SUFFIX)

        fun deletePart(dir: File, file: DownloadFile) {
            partOf(dir, file).delete()
            metaOf(dir, file).delete()
        }

        /** Deletes `.part` and `.part.meta` files in [dir] not touched for [maxAgeMs]. Returns how many were removed. */
        fun sweepStaleParts(dir: File, nowMs: Long, maxAgeMs: Long = 7L * 24 * 3600 * 1000): Int {
            var removed = 0
            dir.listFiles()?.forEach {
                val stale = it.name.endsWith(PART_SUFFIX) || it.name.endsWith(PART_SUFFIX + META_SUFFIX)
                if (it.isFile && stale && nowMs - it.lastModified() > maxAgeMs && it.delete()) removed++
            }
            return removed
        }

        fun sha256Of(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                var read = input.read(buf)
                while (read >= 0) { digest.update(buf, 0, read); read = input.read(buf) }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** Atomic when the file system allows it; a plain rename otherwise. The target is replaced. */
        fun moveIntoPlace(from: File, to: File) {
            try {
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                to.delete()
                if (!from.renameTo(to)) throw ModelDownloadException(DownloadErrorCode.STORAGE_ERROR)
            } catch (e: IOException) {
                throw ModelDownloadException(DownloadErrorCode.STORAGE_ERROR, cause = e)
            }
        }

        /** True only when both are present and of the same kind (a quoted ETag, or a Last-Modified date) and unequal. */
        internal fun validatorsDiffer(stored: String, current: String): Boolean {
            if (stored.isEmpty() || current.isEmpty()) return false
            if (stored.startsWith("\"") != current.startsWith("\"")) return false
            return stored != current
        }

        private fun validatorOf(conn: HttpURLConnection): String {
            val etag = conn.getHeaderField("ETag")
            if (etag != null && !etag.startsWith("W/")) return etag
            return conn.getHeaderField("Last-Modified").orEmpty()
        }

        private fun retryAfterMs(conn: HttpURLConnection): Long =
            (conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull() ?: 0L).coerceIn(0, 60) * 1000
    }
}

/** How much free space a download needs: the bytes still to fetch and to unpack, plus a margin. */
object Space {
    const val MARGIN_FACTOR = 1.10
    const val HEADROOM_BYTES = 32L * 1024 * 1024

    fun required(neededBytes: Long): Long = (neededBytes * MARGIN_FACTOR).toLong() + HEADROOM_BYTES

    fun exception(requiredBytes: Long, cause: Throwable? = null) = ModelDownloadException(
        DownloadErrorCode.NO_SPACE, cause = cause,
        message = "${DownloadErrorCode.NO_SPACE.message} (about ${(requiredBytes + 999_999) / 1_000_000} MB needed)" // i18n-ok
    )
}

/** `Content-Range: bytes 100-199/1000` (total may be `*`). */
internal class ContentRange(val start: Long, val end: Long, val total: Long?) {
    companion object {
        private val PATTERN = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
        fun parse(header: String?): ContentRange? {
            val m = PATTERN.matchEntire(header?.trim().orEmpty()) ?: return null
            return ContentRange(m.groupValues[1].toLong(), m.groupValues[2].toLong(), m.groupValues[3].toLongOrNull())
        }
    }
}

/** What a `.part` is a prefix of. Plain `key=value` lines; local to the device. */
internal class Meta(val url: String, val size: Long, val validator: String) {
    fun write(file: File) {
        try { file.writeText("url=$url\nsize=$size\nvalidator=$validator\n") } catch (_: IOException) { /* resume just becomes stricter */ }
    }

    companion object {
        fun read(file: File): Meta? {
            return try {
                val lines = file.readLines().associate { it.substringBefore('=') to it.substringAfter('=', "") }
                val url = lines["url"] ?: return null
                val size = lines["size"]?.toLongOrNull() ?: return null
                Meta(url, size, lines["validator"].orEmpty())
            } catch (_: IOException) {
                null
            }
        }
    }
}

/**
 * For a file with no pinned hash: the hash seen on the first download, kept beside it in `<name>.sha256` and marked
 * unverified (it proves the file is unchanged since then, not that it is the author's file).
 */
object Sha256Record {
    private const val PREFIX = "unverified "

    fun write(target: File, sha256: String) {
        try { File(target.path + ".sha256").writeText("$PREFIX$sha256\n") } catch (_: IOException) { /* optional */ }
    }

    fun read(target: File): String? = try {
        File(target.path + ".sha256").takeIf { it.exists() }?.readText()?.trim()?.removePrefix(PREFIX)
    } catch (_: IOException) { null }
}
