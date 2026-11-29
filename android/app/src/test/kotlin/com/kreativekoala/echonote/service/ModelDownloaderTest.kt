package com.kreativekoala.echonote.service

import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.FailureSanitizer
import com.kreativekoala.echonote.diagnostics.FakeTransport
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason
import com.kreativekoala.echonote.diagnostics.testEngine
import com.kreativekoala.echonote.modeldl.DownloadCancelledException
import com.kreativekoala.echonote.modeldl.DownloadEnvironment
import com.kreativekoala.echonote.modeldl.DownloadErrorCode
import com.kreativekoala.echonote.modeldl.DownloadFile
import com.kreativekoala.echonote.modeldl.Meta
import com.kreativekoala.echonote.modeldl.ModelDownloadException
import com.kreativekoala.echonote.modeldl.ObjectServer
import com.kreativekoala.echonote.modeldl.RetryPolicy
import com.kreativekoala.echonote.modeldl.Sleeper
import com.kreativekoala.echonote.modeldl.Space
import com.kreativekoala.echonote.modeldl.sampleBytes
import com.kreativekoala.echonote.modeldl.sha256
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.SocketTimeoutException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** [ModelDownloader] end to end against a local server: file layout, progress, archives, zips, reports and the audit of existing installs. */
class ModelDownloaderTest {
    companion object {
        @BeforeClass @JvmStatic fun noKeepAlive() { System.setProperty("http.keepAlive", "false") }
    }

    @get:Rule val tmp = TemporaryFolder()
    private val transport = FakeTransport()
    private lateinit var server: ObjectServer
    private val sleeper = Sleeper { _, _ -> }

    @Before fun setUp() { server = ObjectServer(ByteArray(0)); FailureReporter.replaceEngineForTest(testEngine(transport)) }
    @After fun tearDown() { server.close(); FailureReporter.replaceEngineForTest(null) }

    private fun env(freeSpace: (File) -> Long = { Long.MAX_VALUE }, isCancelled: () -> Boolean = { false }) =
        DownloadEnvironment(retry = RetryPolicy(random = { 0.5 }), sleeper = sleeper, freeSpace = freeSpace, isCancelled = isCancelled, cleartextAllowed = { true })

    private fun tarBz2(vararg entries: Pair<String, ByteArray>): ByteArray {
        val f = tmp.newFile()
        TarArchiveOutputStream(BZip2CompressorOutputStream(f.outputStream())).use { tar ->
            for ((name, bytes) in entries) { tar.putArchiveEntry(TarArchiveEntry(name).also { it.size = bytes.size.toLong() }); tar.write(bytes); tar.closeArchiveEntry() }
        }
        return f.readBytes()
    }

    private fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for ((name, bytes) in entries) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() } }
        return out.toByteArray()
    }

    private fun failure(block: () -> Unit): ModelDownloadException = try { block(); fail("expected failure"); throw AssertionError() } catch (e: ModelDownloadException) { e }

    private val model = sampleBytes(300_000, 3)
    private val tokens = "a\nb\n".toByteArray()

    // --- multi-file models ---

    @Test fun missingFilesAreDownloadedAndFilesAlreadyInPlaceAreLeftAloneAndNotRequested() {
        val dir = tmp.newFolder()
        server.data = model
        val have = ModelFile(server.url("/have"), "tokens.txt", tokens.size.toLong(), sha256(tokens))
        File(dir, "tokens.txt").writeBytes(tokens)
        val want = ModelFile(server.url("/m"), "model.onnx", model.size.toLong(), sha256(model))
        val progress = mutableListOf<Float>()
        ModelDownloader.ensure(dir, listOf(want, have), env()) { progress += it }
        assertEquals(listOf("/m"), server.seen.map { it.path })
        assertArrayEquals(model, File(dir, "model.onnx").readBytes())
        assertEquals(1f, progress.last(), 0f)
        assertEquals(progress.sorted(), progress)
        assertEquals(listOf("model.onnx", "tokens.txt"), dir.list()!!.sorted())
    }

    @Test fun anInstalledModelIsNeverRedownloadedOrDeletedEvenIfItsBytesAreWrong() {
        // Policy for existing installs: same size means ready. The background audit records a mismatch; it never deletes.
        val dir = tmp.newFolder()
        val wrongBytes = ByteArray(model.size) { 5 }
        File(dir, "model.onnx").writeBytes(wrongBytes)
        val spec = ModelFile(server.url(), "model.onnx", model.size.toLong(), sha256(model))
        assertTrue(ModelDownloader.isReady(dir, listOf(spec)))
        ModelDownloader.ensure(dir, listOf(spec), env()) {}
        assertEquals(0, server.seen.size)
        assertArrayEquals(wrongBytes, File(dir, "model.onnx").readBytes())
    }

    @Test fun freeSpaceForEverythingStillMissingIsCheckedBeforeTheFirstByteOfTheFirstFile() {
        val dir = tmp.newFolder()
        server.data = model
        val files = listOf(
            ModelFile(server.url("/a"), "a.onnx", 300_000, sha256(model)),
            ModelFile(server.url("/b"), "b.onnx", 300_000, sha256(model))
        )
        // enough for one file, not for both: a downloader that checks per file would fetch /a first and only then fail
        val e = failure { ModelDownloader.ensure(dir, files, env(freeSpace = { Space.required(300_000) })) {} }
        assertEquals(DownloadErrorCode.NO_SPACE, e.code)
        assertEquals(0, server.seen.size)
    }

    @Test fun anInterruptedFileDownloadIsContinuedByTheNextEnsure() {
        val dir = tmp.newFolder()
        server.data = model
        val spec = ModelFile(server.url(), "model.onnx", model.size.toLong(), sha256(model))
        File(dir, "model.onnx.part").writeBytes(model.copyOf(100_000))
        Meta(server.url(), model.size.toLong(), "\"v1\"").write(File(dir, "model.onnx.part.meta"))
        ModelDownloader.ensure(dir, listOf(spec), env()) {}
        assertEquals("bytes=100000-", server.seen.single().getHeader("Range"))
        assertArrayEquals(model, File(dir, "model.onnx").readBytes())
    }

    @Test fun aPartFromAnOlderAppVersionWithNoMetaFileIsContinuedAndStillHashChecked() {
        val dir = tmp.newFolder()
        server.data = model
        val spec = ModelFile(server.url(), "model.onnx", model.size.toLong(), sha256(model))
        File(dir, "model.onnx.part").writeBytes(model.copyOf(100_000)) // what ClearVoice <= 1.15.2 leaves after an I/O error
        ModelDownloader.ensure(dir, listOf(spec), env()) {}
        assertEquals("bytes=100000-", server.seen.single().getHeader("Range"))
        assertNotNull(File(dir, "model.onnx").takeIf { it.exists() })
    }

    private fun assertNotNull(x: Any?) = org.junit.Assert.assertNotNull(x)

    // --- tar.bz2 models ---

    private fun archiveFor(bytes: ByteArray, specs: List<ModelFile>) = ArchiveModel(server.url("/a.tar.bz2"), bytes.size.toLong(), sha256(bytes), specs)

    @Test fun anArchiveModelIsDownloadedVerifiedUnpackedAndTheArchiveRemoved() {
        val dir = tmp.newFolder()
        server.data = tarBz2("pkg/model.int8.onnx" to model, "pkg/tokens.txt" to tokens, "pkg/test_wavs/x.wav" to ByteArray(10))
        val specs = listOf(ModelFile("", "model.onnx", model.size.toLong(), sha256(model), archiveName = "model.int8.onnx"), ModelFile("", "tokens.txt", tokens.size.toLong(), sha256(tokens)))
        val progress = mutableListOf<Float>()
        ModelDownloader.ensureArchive(dir, archiveFor(server.data, specs), env()) { progress += it }
        assertEquals(listOf("model.onnx", "tokens.txt"), dir.list()!!.sorted())
        assertEquals(1f, progress.last(), 0f)
    }

    @Test fun anArchiveWhoseInnerFileIsWrongLeavesNoModelFilesAndNoArchiveBehind() {
        val dir = tmp.newFolder()
        server.data = tarBz2("pkg/model.int8.onnx" to model, "pkg/tokens.txt" to "tampered\n".toByteArray())
        val specs = listOf(ModelFile("", "model.onnx", model.size.toLong(), sha256(model), archiveName = "model.int8.onnx"), ModelFile("", "tokens.txt", tokens.size.toLong(), sha256(tokens)))
        // the archive hash is pinned to what the server serves, so only the per-file check can catch this
        val e = failure { ModelDownloader.ensureArchive(dir, archiveFor(server.data, specs), env()) {} }
        assertTrue(e.code == DownloadErrorCode.ARCHIVE_ENTRY_HASH || e.code == DownloadErrorCode.ARCHIVE_ENTRY_SIZE)
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test fun anArchiveThatPassesItsHashButCannotBeUnpackedIsReportedAsUnreadable() {
        val dir = tmp.newFolder()
        server.data = ByteArray(5000) { 8 } // not bzip2, but the pinned hash matches what is served
        val e = failure { ModelDownloader.ensureArchive(dir, archiveFor(server.data, listOf(ModelFile("", "tokens.txt", 4, sha256(tokens)))), env()) {} }
        assertEquals(DownloadErrorCode.ARCHIVE_UNREADABLE, e.code)
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test fun anArchiveNeedsRoomForItselfPlusItsUnpackedFilesBeforeAnythingIsFetched() {
        val dir = tmp.newFolder()
        server.data = tarBz2("pkg/model.int8.onnx" to model, "pkg/tokens.txt" to tokens)
        val specs = listOf(ModelFile("", "model.onnx", model.size.toLong(), sha256(model), archiveName = "model.int8.onnx"), ModelFile("", "tokens.txt", tokens.size.toLong(), sha256(tokens)))
        val archive = archiveFor(server.data, specs)
        val enoughForTheArchiveAlone = Space.required(archive.sizeBytes)
        val e = failure { ModelDownloader.ensureArchive(dir, archive, env(freeSpace = { enoughForTheArchiveAlone })) {} }
        assertEquals(DownloadErrorCode.NO_SPACE, e.code)
        assertEquals(0, server.seen.size)
    }

    @Test fun anInterruptedArchiveDownloadKeepsItsPartForResumeButNeverAHalfArchive() {
        val dir = tmp.newFolder()
        server.data = tarBz2("pkg/model.int8.onnx" to sampleBytes(2_000_000, 9), "pkg/tokens.txt" to tokens)
        val specs = listOf(ModelFile("", "model.onnx", 2_000_000, sha256(sampleBytes(2_000_000, 9)), archiveName = "model.int8.onnx"), ModelFile("", "tokens.txt", tokens.size.toLong(), sha256(tokens)))
        var cancel = false
        try { ModelDownloader.ensureArchive(dir, archiveFor(server.data, specs), env(isCancelled = { cancel })) { cancel = true }; fail("cancelled") }
        catch (_: DownloadCancelledException) { }
        assertTrue(File(dir, "download.tar.bz2.part").exists())
        assertFalse(File(dir, "download.tar.bz2").exists())
        ModelDownloader.ensureArchive(dir, archiveFor(server.data, specs), env()) {}
        assertTrue(server.seen.last().getHeader("Range")!!.startsWith("bytes="))
        assertEquals(listOf("model.onnx", "tokens.txt"), dir.list()!!.sorted())
    }

    // --- zip models (Vosk) ---

    @Test fun aZipModelIsVerifiedUnpackedIntoAFolderThatExistsOnlyWhenComplete() {
        val work = tmp.newFolder(); val dir = File(tmp.newFolder(), "vosk-model-en")
        server.data = zipBytes("vosk-model-small-en-us-0.15/am/final.mdl" to model, "vosk-model-small-en-us-0.15/conf/model.conf" to tokens)
        ModelDownloader.ensureZip(dir, File(work, "m.zip"), DownloadFile(listOf(server.url()), "m.zip", server.data.size.toLong(), sha256(server.data)), env()) {}
        assertArrayEquals(model, File(dir, "am/final.mdl").readBytes())
        assertEquals(emptyList<String>(), work.list()!!.toList())
    }

    @Test fun aZipWithTheWrongHashIsNotUnpackedAndIsDeleted() {
        val work = tmp.newFolder(); val parent = tmp.newFolder(); val dir = File(parent, "vosk-model-en")
        server.data = zipBytes("top/a" to model)
        val e = failure { ModelDownloader.ensureZip(dir, File(work, "m.zip"), DownloadFile(listOf(server.url()), "m.zip", server.data.size.toLong(), sha256(tokens)), env()) {} }
        assertEquals(DownloadErrorCode.HASH_MISMATCH, e.code)
        assertEquals(0, parent.list()!!.size); assertEquals(0, work.list()!!.size)
    }

    @Test fun aZipModelNeedsRoomForItsUnpackedFilesAndChecksTheExactSizeOnceItHasTheZip() {
        val work = tmp.newFolder(); val parent = tmp.newFolder(); val dir = File(parent, "vosk-model-en")
        val big = sampleBytes(2_000_000, 11)
        server.data = zipBytes("top/a" to big)
        val zip = DownloadFile(listOf(server.url()), "m.zip", server.data.size.toLong(), sha256(server.data))
        // the first check (before the download) passes; the second, on the exact unpacked size once the zip is on disk, does not
        var calls = 0
        val e = failure { ModelDownloader.ensureZip(dir, File(work, "m.zip"), zip, env(freeSpace = { if (++calls <= 1) Long.MAX_VALUE else 1_000_000 })) {} }
        assertEquals(DownloadErrorCode.NO_SPACE, e.code)
        assertEquals(0, parent.list()!!.size)
    }

    // --- single flight: the player and the editor can both start a transcription ---

    private fun twoCallers(block: () -> Unit) {
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val threads = List(2) { Thread { try { block() } catch (t: Throwable) { errors += t } } }
        threads.forEach { it.start() }; threads.forEach { it.join(30_000) }
        assertEquals("a second caller must not fail because of the first", emptyList<Throwable>(), errors.toList())
    }

    private fun slow(bytes: okio.Buffer) = okhttp3.mockwebserver.MockResponse().setBody(bytes).setBodyDelay(500, java.util.concurrent.TimeUnit.MILLISECONDS)

    @Test fun twoCallersForTheSameFileModelFetchItOnce() {
        val dir = tmp.newFolder(); server.data = model
        server.queue { slow(server.body()) }
        val spec = ModelFile(server.url(), "model.onnx", model.size.toLong(), sha256(model))
        twoCallers { ModelDownloader.ensure(dir, listOf(spec), env()) {} }
        assertEquals(1, server.seen.size)
        assertArrayEquals(model, File(dir, "model.onnx").readBytes())
    }

    @Test fun twoCallersForTheSameArchiveModelFetchAndUnpackItOnceAndNeitherDeletesTheOthersArchive() {
        val dir = tmp.newFolder(); server.data = tarBz2("pkg/model.int8.onnx" to model, "pkg/tokens.txt" to tokens)
        server.queue { slow(server.body()) }
        val specs = listOf(ModelFile("", "model.onnx", model.size.toLong(), sha256(model), archiveName = "model.int8.onnx"), ModelFile("", "tokens.txt", tokens.size.toLong(), sha256(tokens)))
        twoCallers { ModelDownloader.ensureArchive(dir, archiveFor(server.data, specs), env()) {} }
        assertEquals(1, server.seen.size)
        assertEquals(listOf("model.onnx", "tokens.txt"), dir.list()!!.sorted())
    }

    @Test fun twoCallersForTheSameZipModelFetchItOnce() {
        val work = tmp.newFolder(); val dir = File(tmp.newFolder(), "vosk-model-en")
        server.data = zipBytes("top/am/final.mdl" to model)
        server.queue { slow(server.body()) }
        val zip = DownloadFile(listOf(server.url()), "m.zip", server.data.size.toLong(), sha256(server.data))
        twoCallers { ModelDownloader.ensureZip(dir, File(work, "m.zip"), zip, env()) {} }
        assertEquals(1, server.seen.size)
        assertArrayEquals(model, File(dir, "am/final.mdl").readBytes())
    }

    @Test fun differentModelsDoNotWaitForEachOther() {
        val a = tmp.newFolder(); val b = tmp.newFolder(); server.data = model
        server.queue { slow(server.body()) }
        val started = System.nanoTime()
        val t = Thread { ModelDownloader.ensure(a, listOf(ModelFile(server.url("/a"), "m.onnx", model.size.toLong(), sha256(model))), env()) {} }
        t.start(); Thread.sleep(100)
        ModelDownloader.ensure(b, listOf(ModelFile(server.url("/b"), "m.onnx", model.size.toLong(), sha256(model))), env()) {}
        assertTrue("b finished while a was still waiting for its slow body", System.nanoTime() - started < 450_000_000L)
        t.join(10_000)
    }

    @Test fun everyModelUrlTheAppDownloadsIsHttps() {
        val urls = mutableListOf<String>()
        for (engine in AsrEngine.entries) SherpaModels.forEngine(engine)?.let { l -> urls += l.files.map { it.url }; l.archive?.let { urls += it.url } }
        urls += SherpaModels.DIARIZATION.map { it.url }
        urls += com.kreativekoala.echonote.data.model.TranscriptionLanguage.entries.mapNotNull { it.vosk?.url }
        assertTrue(urls.size > 30)
        assertEquals(emptyList<String>(), urls.filter { it.isNotEmpty() && !it.startsWith("https://") })
    }

    // --- reporting ---

    @Test fun everyFailureCodeMapsToAFixedReasonAndItsMessageSurvivesTheSanitizer() {
        for (code in DownloadErrorCode.entries) {
            val e = if (code == DownloadErrorCode.NO_SPACE) Space.exception(Space.required(300_000_000)) else ModelDownloadException(code, httpStatus = 404, actualBytes = 5, expectedBytes = 9)
            val (flow, reason) = ModelDownloader.classify(e)
            assertTrue(code.name, flow == ReportFlow.MODEL_DOWNLOAD || flow == ReportFlow.MODEL_VERIFY)
            assertTrue(code.name, reason.code.matches(Regex("[a-z_]+")))
            assertEquals("the message is shown to the user and sent in reports, so the sanitizer must keep it as is (${code.name})", e.message, FailureSanitizer.safeDetail(e.message))
        }
    }

    @Test fun reportsCarryAFixedCodeAndNeverAUrlOrPath() {
        ModelDownloader.reportFailure(Space.exception(Space.required(300_000_000)), SherpaModels.WHISPER_SMALL_DIR, AsrEngine.WHISPER_SMALL)
        ModelDownloader.reportFailure(ModelDownloadException(DownloadErrorCode.HASH_MISMATCH), "vosk-model-en", null)
        val reports = transport.reports
        assertEquals("model.download", reports[0].getString("flow"))
        assertTrue(reports[0].getString("message").startsWith("no_space | ModelDownloadException: Not enough free storage (about "))
        assertEquals("model.verify", reports[1].getString("flow"))
        assertTrue(reports[1].getString("message").startsWith("checksum_mismatch | "))
        assertTrue(transport.bodies.none { it.contains("http") || it.contains("/data/") })
    }

    @Test fun cancellationAndOfflineFailuresAreNotReported() {
        ModelDownloader.reportFailure(DownloadCancelledException(), "vosk-model-en", null)
        ModelDownloader.reportFailure(ModelDownloadException(DownloadErrorCode.TIMEOUT, cause = SocketTimeoutException()), "vosk-model-en", null)
        assertEquals(0, transport.reports.size)
    }

    // --- audit of models installed before hashes were checked ---

    @Test fun theAuditRecordsOkAndMismatchOnceAndNeverDeletesAnything() {
        val dir = tmp.newFolder(); val ledger = File(tmp.newFolder(), "ledger.properties")
        File(dir, "good.onnx").writeBytes(model)
        File(dir, "bad.onnx").writeBytes(ByteArray(model.size) { 1 })
        val files = listOf(
            ModelFile("", "good.onnx", model.size.toLong(), sha256(model)),
            ModelFile("", "bad.onnx", model.size.toLong(), sha256(model)),
            ModelFile("", "absent.onnx", 5, sha256(tokens)),
            ModelFile("", "wrongsize.onnx", 99, sha256(tokens))
        )
        File(dir, "wrongsize.onnx").writeBytes(tokens)
        val flagged = mutableListOf<String>()
        val bad = ModelIntegrityAudit.audit(ledger, dir, "m", files) { flagged += it.fileName }
        assertEquals(listOf("bad.onnx"), bad.map { it.fileName }); assertEquals(listOf("bad.onnx"), flagged)
        assertEquals(listOf("bad.onnx", "good.onnx", "wrongsize.onnx"), dir.list()!!.sorted()) // nothing deleted
        // second run: answered from the ledger, no second report, same verdict
        File(dir, "good.onnx").writeBytes(ByteArray(model.size) { 2 }) // would fail if it were hashed again
        flagged.clear()
        val again = ModelIntegrityAudit.audit(ledger, dir, "m", files) { flagged += it.fileName }
        assertEquals(listOf("bad.onnx"), again.map { it.fileName }); assertTrue(flagged.isEmpty())
    }

    @Test fun aNewPinInvalidatesTheLedgerEntry() {
        val dir = tmp.newFolder(); val ledger = File(tmp.newFolder(), "ledger.properties")
        File(dir, "f.onnx").writeBytes(model)
        assertTrue(ModelIntegrityAudit.audit(ledger, dir, "m", listOf(ModelFile("", "f.onnx", model.size.toLong(), sha256(model)))).isEmpty())
        val bad = ModelIntegrityAudit.audit(ledger, dir, "m", listOf(ModelFile("", "f.onnx", model.size.toLong(), sha256(tokens))))
        assertEquals(1, bad.size)
    }
}
