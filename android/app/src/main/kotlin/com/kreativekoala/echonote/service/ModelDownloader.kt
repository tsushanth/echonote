package com.kreativekoala.echonote.service

import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason
import com.kreativekoala.echonote.modeldl.ArchiveExtractor
import com.kreativekoala.echonote.modeldl.DownloadEnvironment
import com.kreativekoala.echonote.modeldl.DownloadErrorCode
import com.kreativekoala.echonote.modeldl.DownloadFile
import com.kreativekoala.echonote.modeldl.ExtractSpec
import com.kreativekoala.echonote.modeldl.ModelDownloadException
import com.kreativekoala.echonote.modeldl.ResumableDownloader
import com.kreativekoala.echonote.modeldl.SingleFlight
import java.io.File

/**
 * One downloadable model file, pinned by size and SHA-256 because native code parses it. [fileName] is the name it is
 * saved under; when it is taken out of an archive under a different name, [archiveName] is the name inside the archive.
 */
data class ModelFile(val url: String, val fileName: String, val sizeBytes: Long, val sha256: String, val archiveName: String? = null)

/** A model published as a .tar.bz2: the archive is pinned, and so are the files taken out of it. */
data class ArchiveModel(val url: String, val sizeBytes: Long, val sha256: String, val files: List<ModelFile>)

/** Where an engine's files live on disk and how they are fetched: [archive] when it ships as a .tar.bz2, otherwise [files]. */
data class EngineFiles(val dirName: String, val files: List<ModelFile>, val archive: ArchiveModel? = null)

object SherpaModels {
    private const val HF = "https://huggingface.co/csukuangfj"

    /** The files for [engine], or null for Vosk (which has its own per-language download). */
    fun forEngine(engine: AsrEngine): EngineFiles? = when (engine) {
        AsrEngine.VOSK -> null
        AsrEngine.WHISPER_SMALL -> EngineFiles(WHISPER_SMALL_DIR, WHISPER_SMALL)
        AsrEngine.SENSE_VOICE -> EngineFiles(SENSE_VOICE_DIR, SENSE_VOICE)
        AsrEngine.NEMO_FAST_CONFORMER -> EngineFiles(NEMO_DIR, NEMO_FAST_CONFORMER.files, NEMO_FAST_CONFORMER)
        AsrEngine.NEMO_MULTILINGUAL -> EngineFiles(SherpaModelPins.NEMO_MULTILINGUAL_DIR, SherpaModelPins.NEMO_MULTILINGUAL.files, SherpaModelPins.NEMO_MULTILINGUAL)
        AsrEngine.STARLING -> EngineFiles(SherpaModelPins.STARLING_DIR, SherpaModelPins.STARLING.files, SherpaModelPins.STARLING)
        AsrEngine.ZIPFORMER_RU -> EngineFiles(SherpaModelPins.ZIPFORMER_RU_DIR, SherpaModelPins.ZIPFORMER_RU.files, SherpaModelPins.ZIPFORMER_RU)
        AsrEngine.ZIPFORMER_VI -> EngineFiles(SherpaModelPins.ZIPFORMER_VI_DIR, SherpaModelPins.ZIPFORMER_VI.files, SherpaModelPins.ZIPFORMER_VI)
        AsrEngine.STREAMING_BN -> EngineFiles(SherpaModelPins.STREAMING_BN_DIR, SherpaModelPins.STREAMING_BN.files, SherpaModelPins.STREAMING_BN)
        AsrEngine.DOLPHIN_BASE -> EngineFiles(SherpaModelPins.DOLPHIN_BASE_DIR, SherpaModelPins.DOLPHIN_BASE.files, SherpaModelPins.DOLPHIN_BASE)
        AsrEngine.OMNILINGUAL_300M -> EngineFiles(SherpaModelPins.OMNILINGUAL_300M_DIR, SherpaModelPins.OMNILINGUAL_300M.files, SherpaModelPins.OMNILINGUAL_300M)
    }

    /** Whisper small, int8: roughly 375 MB. Replaces the base model of earlier builds. */
    const val WHISPER_SMALL_DIR = "whisper-small-int8"
    val WHISPER_SMALL = listOf(
        ModelFile(
            "$HF/sherpa-onnx-whisper-small/resolve/main/small-encoder.int8.onnx",
            "encoder.onnx", 112_442_483, "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9"
        ),
        ModelFile(
            "$HF/sherpa-onnx-whisper-small/resolve/main/small-decoder.int8.onnx",
            "decoder.onnx", 262_226_114, "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee"
        ),
        ModelFile(
            "$HF/sherpa-onnx-whisper-small/resolve/main/small-tokens.txt",
            "tokens.txt", 816_730, "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"
        )
    )

    /** Directory of the Whisper base model shipped by earlier builds; deleted when found. */
    const val LEGACY_WHISPER_BASE_DIR = "whisper-base-int8"

    /**
     * NVIDIA NeMo FastConformer CTC, English/German/Spanish/French, int8. Its Hugging Face repository is empty;
     * the only copy is this archive on the sherpa-onnx releases page. The two files inside are what is used.
     */
    const val NEMO_DIR = "nemo-fastconformer-int8"
    private const val NEMO_PREFIX = "sherpa-onnx-nemo-fast-conformer-ctc-en-de-es-fr-14288-int8"
    val NEMO_FAST_CONFORMER = ArchiveModel(
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$NEMO_PREFIX.tar.bz2",
        sizeBytes = 102_875_642,
        sha256 = "ea7434ecff117272a70b8a60b70cfc2f04b9b07553aa0ecb91065b69c7b91ec5",
        files = listOf(
            ModelFile("", "model.int8.onnx", 132_445_228, "85451f03e004d607f86f4d6291ca55a8ca984d7e32dedc828cebe7fe61447511"),
            ModelFile("", "tokens.txt", 24_057, "29effa220ddd8fcae96d2d6c78c2e24de4cd9dfaa4ceb86d54dc3d22259c1f93")
        )
    )

    const val SENSE_VOICE_DIR = "sensevoice-int8"
    val SENSE_VOICE = listOf(
        ModelFile(
            "$HF/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09/resolve/main/model.int8.onnx",
            "model.onnx", 237_115_547, "12ca1a2ae7ecf3e0019ef2822307ee0b5cadc9196569e379b4c4026f8205276d"
        ),
        ModelFile(
            "$HF/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09/resolve/main/tokens.txt",
            "tokens.txt", 315_894, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"
        )
    )

    const val DIARIZATION_DIR = "speaker-diarization"
    val DIARIZATION = listOf(
        ModelFile(
            "$HF/sherpa-onnx-pyannote-segmentation-3-0/resolve/main/model.onnx",
            "segmentation.onnx", 5_992_913, "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079"
        ),
        // NeMo TitaNet-small: on real-speaker test conversations it found the right number of
        // speakers 16/16 times at threshold 0.8-0.9, where the CAM++ model we first tried got
        // 1/16 at its best. See tools/asr-bench. Licence still to be confirmed before release.
        ModelFile(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/nemo_en_titanet_small.onnx",
            "embedding.onnx", 40_257_283, "ad4a1802485d8b34c722d2a9d04249662f2ece5d28a7a039063ca22f515a789e"
        )
    )
}

/**
 * App glue around [ResumableDownloader] (which does the HTTP, resume, retry, hash and unpack work and knows nothing about
 * this app): file layout, progress, and failure reports.
 */
object ModelDownloader {
    /** Why a file that failed its size and SHA-256 check is wrong. */
    fun integrityReason(actualBytes: Long, expectedBytes: Long): ReportReason = when {
        actualBytes < expectedBytes -> ReportReason.SIZE_SHORT
        actualBytes > expectedBytes -> ReportReason.SIZE_LONG
        else -> ReportReason.CHECKSUM_MISMATCH
    }

    /** The fixed report reason for a download failure, and whether it is a verification failure rather than a download one. */
    internal fun classify(e: ModelDownloadException): Pair<ReportFlow, ReportReason> = when (e.code) {
        DownloadErrorCode.HTTP_STATUS -> ReportFlow.MODEL_DOWNLOAD to ReportReason.HTTP_STATUS
        DownloadErrorCode.SIZE_MISMATCH -> ReportFlow.MODEL_VERIFY to
            (if (e.actualBytes >= 0) integrityReason(e.actualBytes, e.expectedBytes) else ReportReason.CHECKSUM_MISMATCH)
        DownloadErrorCode.HASH_MISMATCH -> ReportFlow.MODEL_VERIFY to ReportReason.CHECKSUM_MISMATCH
        DownloadErrorCode.ARCHIVE_ENTRY_SIZE -> ReportFlow.MODEL_VERIFY to ReportReason.ENTRY_SIZE
        DownloadErrorCode.ARCHIVE_ENTRY_HASH -> ReportFlow.MODEL_VERIFY to
            (if (e.actualBytes >= 0) integrityReason(e.actualBytes, e.expectedBytes) else ReportReason.CHECKSUM_MISMATCH)
        DownloadErrorCode.ARCHIVE_ENTRY_MISSING -> ReportFlow.MODEL_VERIFY to ReportReason.MISSING_ENTRY
        DownloadErrorCode.ARCHIVE_UNREADABLE -> ReportFlow.MODEL_VERIFY to ReportReason.ARCHIVE_UNREADABLE
        DownloadErrorCode.NO_SPACE -> ReportFlow.MODEL_DOWNLOAD to ReportReason.NO_SPACE
        DownloadErrorCode.OFFLINE -> ReportFlow.MODEL_DOWNLOAD to ReportReason.OFFLINE
        DownloadErrorCode.TIMEOUT -> ReportFlow.MODEL_DOWNLOAD to ReportReason.DOWNLOAD_TIMEOUT
        DownloadErrorCode.BAD_RESPONSE, DownloadErrorCode.INSECURE_URL -> ReportFlow.MODEL_DOWNLOAD to ReportReason.BAD_RESPONSE
        DownloadErrorCode.RETRIES_EXHAUSTED -> ReportFlow.MODEL_DOWNLOAD to ReportReason.RETRIES_EXHAUSTED
        DownloadErrorCode.STORAGE_ERROR -> ReportFlow.MODEL_DOWNLOAD to ReportReason.STORAGE_ERROR
    }

    /** Reports a failed [ensure], [ensureArchive] or [ensureZip]: a bad file is "model.verify", everything else "model.download". */
    fun reportFailure(error: Throwable, modelDirName: String, engine: AsrEngine?) {
        val context = mutableMapOf("model" to modelDirName)
        if (engine != null) context["engine"] = engine.name
        if (error is ModelDownloadException) {
            error.httpStatus?.let { context["status"] = it.toString() }
            val (flow, reason) = classify(error)
            FailureReporter.failure(flow, error, reason, context)
        } else {
            FailureReporter.failure(ReportFlow.MODEL_DOWNLOAD, error, ReportReason.EXCEPTION, context)
        }
    }

    /** True when [file] has exactly [sizeBytes] bytes and the SHA-256 [sha256]. */
    fun matches(file: File, sizeBytes: Long, sha256: String): Boolean =
        file.exists() && file.length() == sizeBytes && ResumableDownloader.sha256Of(file) == sha256

    /**
     * Ready means every file is there at its pinned size. Hashes are not re-read on every use (a 375 MB model would
     * cost seconds each time); [ModelIntegrityAudit] checks existing installs once, in the background, and only records.
     */
    fun isReady(dir: File, files: List<ModelFile>): Boolean =
        files.all { File(dir, it.fileName).let { f -> f.exists() && f.length() == it.sizeBytes } }

    private fun toDownload(file: ModelFile) = DownloadFile(listOf(file.url), file.fileName, file.sizeBytes, file.sha256)

    private fun partBytes(dir: File, file: DownloadFile): Long = ResumableDownloader.partOf(dir, file).takeIf { it.exists() }?.length() ?: 0L

    /**
     * Downloads any missing file into [dir], resuming an interrupted download and retrying dropped connections, checking
     * size and SHA-256 before a file is moved into place, so a truncated or tampered download is never loaded. Free space
     * for everything still missing is checked before the first byte. [onProgress] gets 0..1 across all files. Throws
     * [ModelDownloadException] on failure and [com.kreativekoala.echonote.modeldl.DownloadCancelledException] when cancelled.
     */
    fun ensure(dir: File, files: List<ModelFile>, env: DownloadEnvironment = DownloadEnvironment(), onProgress: (Float) -> Unit) =
        SingleFlight.run(dir.canonicalPath, env.isCancelled) { ensureLocked(dir, files, env, onProgress) }

    private fun ensureLocked(dir: File, files: List<ModelFile>, env: DownloadEnvironment, onProgress: (Float) -> Unit) {
        dir.mkdirs()
        val downloader = ResumableDownloader(env)
        ResumableDownloader.sweepStaleParts(dir, env.nowMs())
        val total = files.sumOf { it.sizeBytes }.toFloat()
        val missing = files.filter { !(File(dir, it.fileName).let { f -> f.exists() && f.length() == it.sizeBytes }) }
        downloader.checkSpace(dir, missing.sumOf { it.sizeBytes - partBytes(dir, toDownload(it)) })
        var done = 0L
        for (file in files) {
            if (file in missing) {
                val base = done
                downloader.download(toDownload(file), dir) { onProgress((base + it) / total) }
            }
            done += file.sizeBytes
            onProgress(done / total)
        }
    }

    /**
     * Downloads a .tar.bz2 (verified against its pinned size and SHA-256), takes out only the files in
     * [archive], verifies each, and deletes the archive. Progress is 0..0.9 for the download, the rest extraction.
     * Free space is checked for the archive plus its extracted files up front.
     */
    fun ensureArchive(dir: File, archive: ArchiveModel, env: DownloadEnvironment = DownloadEnvironment(), onProgress: (Float) -> Unit) =
        SingleFlight.run(dir.canonicalPath, env.isCancelled) { ensureArchiveLocked(dir, archive, env, onProgress) }

    private fun ensureArchiveLocked(dir: File, archive: ArchiveModel, env: DownloadEnvironment, onProgress: (Float) -> Unit) {
        if (isReady(dir, archive.files)) return // installed by a caller we waited for
        dir.mkdirs()
        val tmpName = "download.tar.bz2"
        val spec = DownloadFile(listOf(archive.url), tmpName, archive.sizeBytes, archive.sha256)
        try {
            ResumableDownloader.sweepStaleParts(dir, env.nowMs())
            val extracted = archive.files.sumOf { it.sizeBytes }
            ResumableDownloader(env).download(spec, dir, extraBytesNeeded = extracted) { onProgress(0.9f * it / archive.sizeBytes) }
            extractModelFiles(File(dir, tmpName), archive.files, dir)
            onProgress(1f)
        } finally {
            File(dir, tmpName).delete() // a failed or finished archive is never kept; a half-downloaded .part is, for resume
        }
    }

    /**
     * Extracts from a .tar.bz2 only the entries whose file name matches one of [files] (anything else, and
     * any directory part of an entry name, is ignored), writing each to [destDir] after checking its size and
     * SHA-256. Nothing is saved unless all of them pass. Throws [ModelDownloadException] otherwise.
     */
    fun extractModelFiles(archiveFile: File, files: List<ModelFile>, destDir: File) =
        ArchiveExtractor.extractTarBz2(archiveFile, files.map { ExtractSpec(it.fileName, it.sizeBytes, it.sha256, it.archiveName) }, destDir)

    /**
     * Downloads a model zip to [zipFile], then unpacks it into [dir] (the zip's top folder dropped) through a staging
     * directory, so [dir] exists only when the whole zip was unpacked. [zip] is the pinned size and hash. The zip is
     * always deleted afterwards unless the download itself was interrupted (then its `.part` waits for the next try).
     * Free space is checked for the download first and, once the zip's contents are known, for the unpacked files.
     */
    fun ensureZip(dir: File, zipFile: File, zip: DownloadFile, env: DownloadEnvironment = DownloadEnvironment(), onProgress: (Float) -> Unit) {
        val hadModel = dir.list()?.isNotEmpty() == true
        SingleFlight.run(dir.canonicalPath, env.isCancelled) {
            // The caller only asks when there is no usable folder; if one appeared while we waited, another caller installed it.
            if (!hadModel && dir.list()?.isNotEmpty() == true) return@run
            ensureZipLocked(dir, zipFile, zip, env, onProgress)
        }
    }

    private fun ensureZipLocked(dir: File, zipFile: File, zip: DownloadFile, env: DownloadEnvironment, onProgress: (Float) -> Unit) {
        val downloader = ResumableDownloader(env)
        val work = zipFile.parentFile ?: throw ModelDownloadException(DownloadErrorCode.STORAGE_ERROR)
        work.mkdirs()
        val spec = DownloadFile(zip.urls, zipFile.name, zip.sizeBytes, zip.sha256)
        try {
            ResumableDownloader.sweepStaleParts(work, env.nowMs())
            // Kaldi zips unpack to roughly 1.5x their size; the exact figure is checked once the zip is on disk.
            downloader.download(spec, work, extraBytesNeeded = zip.sizeBytes / 2) { onProgress(0.8f * it / zip.sizeBytes) }
            onProgress(0.8f)
            ArchiveExtractor.extractZip(zipFile, dir, maxExtractedBytes = zip.sizeBytes * 6 + 64L * 1024 * 1024) { needed ->
                downloader.checkSpace(dir.absoluteFile.parentFile ?: dir, needed)
            }
            onProgress(1f)
        } finally {
            zipFile.delete()
        }
    }
}
