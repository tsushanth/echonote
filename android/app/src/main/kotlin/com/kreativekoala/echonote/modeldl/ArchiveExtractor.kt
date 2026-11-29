package com.kreativekoala.echonote.modeldl

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** A file wanted out of an archive: taken from the entry named [archiveName] (default [fileName]) and saved as [fileName]. */
class ExtractSpec(val fileName: String, val sizeBytes: Long, val sha256: String, val archiveName: String? = null)

/**
 * Unpacks downloaded archives so that a failure at any point leaves nothing half-installed: everything is written to a
 * staging location, checked, and only then moved into place; the staging location is always removed.
 * (Needs commons-compress for tar.bz2; zip uses the JDK.)
 */
object ArchiveExtractor {

    /**
     * Takes the entries of a .tar.bz2 named in [wanted] (directory parts of entry names are ignored, everything else in
     * the archive is skipped), checks each one's size and SHA-256, and saves them to [destDir]. Nothing is saved unless all pass.
     */
    fun extractTarBz2(archive: File, wanted: List<ExtractSpec>, destDir: File) {
        val byName = wanted.associateBy { it.archiveName ?: it.fileName }
        val staging = File(destDir, ".staging")
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            val found = LinkedHashMap<String, File>()
            try {
                TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(archive.inputStream()))).use { tar ->
                    while (true) {
                        val entry = tar.nextEntry ?: break
                        if (!entry.isFile) continue
                        val name = entry.name.substringAfterLast('/')
                        val spec = byName[name] ?: continue
                        if (entry.size != spec.sizeBytes) {
                            throw ModelDownloadException(DownloadErrorCode.ARCHIVE_ENTRY_SIZE, actualBytes = entry.size, expectedBytes = spec.sizeBytes)
                        }
                        val out = File(staging, spec.fileName)
                        val digest = MessageDigest.getInstance("SHA-256")
                        out.outputStream().use { sink ->
                            val buf = ByteArray(64 * 1024)
                            var read = tar.read(buf)
                            while (read >= 0) {
                                try { sink.write(buf, 0, read) } catch (e: IOException) { throw writeFailed(e) }
                                digest.update(buf, 0, read)
                                read = tar.read(buf)
                            }
                        }
                        val hash = digest.digest().joinToString("") { "%02x".format(it) }
                        if (out.length() != spec.sizeBytes || hash != spec.sha256) {
                            throw ModelDownloadException(DownloadErrorCode.ARCHIVE_ENTRY_HASH, actualBytes = out.length(), expectedBytes = spec.sizeBytes)
                        }
                        found[name] = out
                    }
                }
            } catch (e: ModelDownloadException) {
                throw e
            } catch (e: IOException) {
                throw ModelDownloadException(DownloadErrorCode.ARCHIVE_UNREADABLE, cause = e)
            } catch (e: RuntimeException) { // commons-compress signals some corrupt streams this way
                throw ModelDownloadException(DownloadErrorCode.ARCHIVE_UNREADABLE, cause = e)
            }
            if ((byName.keys - found.keys).isNotEmpty()) throw ModelDownloadException(DownloadErrorCode.ARCHIVE_ENTRY_MISSING)
            for ((name, file) in found) ResumableDownloader.moveIntoPlace(file, File(destDir, byName.getValue(name).fileName))
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * Unpacks a zip into a new directory [destDir], dropping each entry's first path component (the zip's top folder).
     * Entries that would land outside it are refused; the unpacked size is checked against [maxExtractedBytes] and, through
     * [checkSpace], against free storage before anything is written. [destDir] appears only when the whole zip is unpacked
     * (an existing [destDir] is replaced at that point).
     */
    fun extractZip(zip: File, destDir: File, maxExtractedBytes: Long, checkSpace: (Long) -> Unit = {}) {
        val parent = destDir.absoluteFile.parentFile ?: throw ModelDownloadException(DownloadErrorCode.STORAGE_ERROR)
        val staging = File(parent, destDir.name + ".extracting")
        staging.deleteRecursively()
        try {
            ZipFile(zip).use { zf ->
                val entries = zf.entries().toList()
                val total = entries.filter { !it.isDirectory }.sumOf { maxOf(it.size, 0L) }
                if (total > maxExtractedBytes) throw ModelDownloadException(DownloadErrorCode.ARCHIVE_ENTRY_SIZE, actualBytes = total, expectedBytes = maxExtractedBytes)
                checkSpace(total)
                staging.mkdirs()
                val root = staging.canonicalPath + File.separator
                var written = 0L
                for (entry in entries) {
                    val stripped = if (entry.name.contains("/")) entry.name.substringAfter("/") else entry.name
                    if (stripped.isEmpty()) continue
                    val out = File(staging, stripped)
                    if (!out.canonicalPath.startsWith(root)) throw ModelDownloadException(DownloadErrorCode.ARCHIVE_UNREADABLE) // zip-slip
                    if (entry.isDirectory) { out.mkdirs(); continue }
                    out.parentFile?.mkdirs()
                    zf.getInputStream(entry).use { input ->
                        out.outputStream().use { sink ->
                            val buf = ByteArray(64 * 1024)
                            var read = input.read(buf)
                            while (read >= 0) {
                                written += read
                                if (written > maxExtractedBytes) throw ModelDownloadException(DownloadErrorCode.ARCHIVE_ENTRY_SIZE, actualBytes = written, expectedBytes = maxExtractedBytes)
                                try { sink.write(buf, 0, read) } catch (e: IOException) { throw writeFailed(e) }
                                read = input.read(buf)
                            }
                        }
                    }
                }
                if (staging.list().isNullOrEmpty()) throw ModelDownloadException(DownloadErrorCode.ARCHIVE_ENTRY_MISSING)
            }
            destDir.deleteRecursively()
            if (!staging.renameTo(destDir)) throw ModelDownloadException(DownloadErrorCode.STORAGE_ERROR)
        } catch (e: ModelDownloadException) {
            throw e
        } catch (e: ZipException) {
            throw ModelDownloadException(DownloadErrorCode.ARCHIVE_UNREADABLE, cause = e)
        } catch (e: IOException) {
            throw ModelDownloadException(DownloadErrorCode.ARCHIVE_UNREADABLE, cause = e)
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun writeFailed(e: IOException): ModelDownloadException {
        val m = e.message.orEmpty()
        return if (m.contains("ENOSPC") || m.contains("No space left", ignoreCase = true)) Space.exception(Space.required(0), e)
        else ModelDownloadException(DownloadErrorCode.STORAGE_ERROR, cause = e)
    }
}
