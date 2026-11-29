package com.kreativekoala.echonote.modeldl

import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Each test is written so that a plain "GET the URL, write the bytes, check at the end" downloader fails it: that is the
 * behaviour ClearVoice had before this engine.
 */
class ResumableDownloaderTest {
    companion object {
        @BeforeClass @JvmStatic fun noKeepAlive() { System.setProperty("http.keepAlive", "false") } // exact request counts
    }

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dir: File
    private lateinit var server: ObjectServer
    private val data = sampleBytes(600_000)
    private val sleeps = mutableListOf<Long>()
    private val sleeper = Sleeper { ms, _ -> sleeps += ms }

    @Before fun setUp() {
        dir = tmp.newFolder("models")
        server = ObjectServer(data)
    }

    @After fun tearDown() = server.close()

    private fun env(
        isCancelled: () -> Boolean = { false },
        freeSpace: (File) -> Long = { Long.MAX_VALUE },
        retry: RetryPolicy = RetryPolicy(random = { 0.5 }),
        isOnline: () -> Boolean = { true },
        nowMs: () -> Long = { System.currentTimeMillis() }
    ) = DownloadEnvironment(retry = retry, sleeper = sleeper, freeSpace = freeSpace, isCancelled = isCancelled, isOnline = isOnline, nowMs = nowMs, cleartextAllowed = { it.host == "localhost" || it.host == "127.0.0.1" })

    private fun file(sha: String? = sha256(data), size: Int = data.size, urls: Array<String> = arrayOf(server.url())) =
        DownloadFile(urls.toList(), "model.bin", size.toLong(), sha)

    private fun part() = File(dir, "model.bin.part")
    private fun target() = File(dir, "model.bin")
    private fun leaveKilledDownload(bytes: Int, validator: String = "\"v1\"", content: ByteArray = data) {
        part().writeBytes(content.copyOf(bytes))
        Meta(server.url(), data.size.toLong(), validator).write(File(dir, "model.bin.part.meta"))
    }

    private fun failure(block: () -> Unit): ModelDownloadException = try {
        block(); fail("expected a ModelDownloadException"); throw AssertionError()
    } catch (e: ModelDownloadException) { e }

    private fun assertNothingLeftBehind() {
        assertFalse(target().exists()); assertFalse(part().exists()); assertFalse(File(dir, "model.bin.part.meta").exists())
    }

    // --- success path ---

    @Test fun aCleanDownloadIsVerifiedMovedIntoPlaceAndLeavesNoScratchFiles() {
        val progress = mutableListOf<Long>()
        val result = ResumableDownloader(env()).download(file(), dir) { progress += it }
        assertArrayEquals(data, target().readBytes())
        assertEquals(listOf("model.bin"), dir.list()!!.toList())
        assertTrue(result.verified); assertEquals(sha256(data), result.sha256); assertEquals(0, result.resumedFromBytes)
        assertEquals(data.size.toLong(), progress.last())
        assertEquals(progress.sorted(), progress)
        assertEquals("identity", server.seen.single().getHeader("Accept-Encoding")) // a compressed body would break Range and lengths
    }

    // --- resume ---

    @Test fun aKilledDownloadContinuesFromItsLastByteWithRangeAndIfRange() {
        leaveKilledDownload(250_000)
        val progress = mutableListOf<Long>()
        val result = ResumableDownloader(env()).download(file(), dir) { progress += it }
        val request = server.seen.single()
        assertEquals("bytes=250000-", request.getHeader("Range"))
        assertEquals("\"v1\"", request.getHeader("If-Range"))
        assertArrayEquals(data, target().readBytes())
        assertEquals(250_000L, result.resumedFromBytes)
        assertTrue("progress counts the bytes already held", progress.first() > 250_000)
        assertNothingLeftBehindExceptTarget()
    }

    private fun assertNothingLeftBehindExceptTarget() = assertEquals(listOf("model.bin"), dir.list()!!.toList())

    @Test fun aServerThatIgnoresRangeAndAnswers200RestartsFromByteZero() {
        leaveKilledDownload(250_000)
        server.honorRange = false
        ResumableDownloader(env()).download(file(), dir)
        assertArrayEquals(data, target().readBytes()) // appending the 200 body to the old part would give 850 000 bytes
        assertNothingLeftBehindExceptTarget()
    }

    @Test fun anObjectThatChangedSinceThePartWasStartedIsNotSplicedOntoTheOldBytes() {
        val newData = sampleBytes(data.size, seed = 2)
        server.data = newData; server.etag = "\"v2\""
        leaveKilledDownload(250_000, validator = "\"v1\"", content = data) // old object's prefix
        ResumableDownloader(env()).download(file(sha = sha256(newData)), dir)
        assertEquals("\"v1\"", server.seen.single().getHeader("If-Range"))
        assertArrayEquals(newData, target().readBytes())
    }

    @Test fun aHostThatIgnoresIfRangeAndServesAChangedObjectIsStillNotSpliced() {
        // Hugging Face and GitHub answer 206 whatever If-Range says. No pinned hash here, so only the validator can tell.
        val newData = sampleBytes(data.size, seed = 2)
        server.data = newData; server.etag = "\"v2\""; server.ignoreIfRange = true
        leaveKilledDownload(250_000, validator = "\"v1\"", content = data)
        ResumableDownloader(env()).download(file(sha = null), dir)
        assertEquals(2, server.seen.size)
        assertNotNull(server.seen[0].getHeader("Range"))
        assertNull(server.seen[1].getHeader("Range"))
        assertArrayEquals(newData, target().readBytes())
    }

    @Test fun aHostThatIgnoresIfRangeButServesTheSameObjectStillResumes() {
        server.ignoreIfRange = true
        leaveKilledDownload(250_000)
        ResumableDownloader(env()).download(file(sha = null), dir)
        assertEquals(1, server.seen.size)
        assertArrayEquals(data, target().readBytes())
    }

    @Test fun validatorsOfDifferentKindsOrMissingOnesAreNeverCalledDifferent() {
        assertFalse(ResumableDownloader.validatorsDiffer("", "\"v2\""))
        assertFalse(ResumableDownloader.validatorsDiffer("\"v1\"", ""))
        assertFalse(ResumableDownloader.validatorsDiffer("\"v1\"", "Sat, 01 Jan 2022 00:00:00 GMT"))
        assertFalse(ResumableDownloader.validatorsDiffer("\"v1\"", "\"v1\""))
        assertTrue(ResumableDownloader.validatorsDiffer("\"v1\"", "\"v2\""))
        assertTrue(ResumableDownloader.validatorsDiffer("Sat, 01 Jan 2022 00:00:00 GMT", "Sun, 02 Jan 2022 00:00:00 GMT"))
    }

    @Test fun http416MeansWhatWeHoldIsNotAPrefixSoItRestartsInsteadOfFailingForever() {
        leaveKilledDownload(250_000)
        server.queue { MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */1000") }
        ResumableDownloader(env()).download(file(), dir)
        assertEquals(2, server.seen.size)
        assertNull(server.seen[1].getHeader("Range"))
        assertArrayEquals(data, target().readBytes())
    }

    @Test fun aCompletePartIsFinalisedWithoutAnyRequest() {
        leaveKilledDownload(data.size) // killed after the last byte, before the rename: other apps then hit HTTP 416 forever
        val result = ResumableDownloader(env()).download(file(), dir)
        assertEquals(0, server.seen.size)
        assertEquals(data.size.toLong(), result.resumedFromBytes)
        assertArrayEquals(data, target().readBytes())
        assertNothingLeftBehindExceptTarget()
    }

    @Test fun aPartLongerThanTheModelIsDiscarded() {
        part().writeBytes(ByteArray(data.size + 10))
        ResumableDownloader(env()).download(file(), dir)
        assertNull(server.seen.single().getHeader("Range"))
        assertArrayEquals(data, target().readBytes())
    }

    @Test fun aResumedPartWithWrongBytesIsRestartedCleanOnceAndTheDownloadStillSucceeds() {
        leaveKilledDownload(250_000, content = ByteArray(250_000) { 7 }) // right length, corrupt content
        val result = ResumableDownloader(env()).download(file(), dir)
        assertEquals(2, server.seen.size)
        assertNotNull(server.seen[0].getHeader("Range"))
        assertNull(server.seen[1].getHeader("Range"))
        assertArrayEquals(data, target().readBytes())
        assertEquals(250_000L, result.resumedFromBytes)
    }

    @Test fun aContentRangeThatDoesNotStartWhereWeAskedIsNotAppended() {
        leaveKilledDownload(250_000)
        server.queue { MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-599999/600000").setBody(server.body()) }
        ResumableDownloader(env()).download(file(), dir)
        assertArrayEquals(data, target().readBytes())
        assertNull(server.seen[1].getHeader("Range"))
    }

    @Test fun aContentRangeWithTheWrongTotalMeansAnotherObjectAndRestartsFromZero() {
        leaveKilledDownload(250_000)
        server.queue { MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 250000-599999/999999").setBody(server.body(250_000)) }
        ResumableDownloader(env()).download(file(), dir)
        assertEquals("the body would have been accepted by a downloader that ignores the total", 2, server.seen.size)
        assertNull(server.seen[1].getHeader("Range"))
        assertArrayEquals(data, target().readBytes())
    }

    @Test fun aBodyLongerThanTheModelIsASizeFailureNotAHashFailure() {
        server.queue { MockResponse().setResponseCode(200).setChunkedBody(Buffer().write(data + ByteArray(100)), 8192) } // no Content-Length to catch it early
        val e = failure { ResumableDownloader(env()).download(file(), dir) }
        assertEquals(DownloadErrorCode.SIZE_MISMATCH, e.code)
        assertEquals(data.size + 100L, e.actualBytes); assertEquals(data.size.toLong(), e.expectedBytes)
        assertNothingLeftBehind()
    }

    @Test fun a206WhenNoRangeWasRequestedIsABadResponse() {
        server.queue { MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-599999/600000").setBody(server.body()) }
        assertEquals(DownloadErrorCode.BAD_RESPONSE, failure { ResumableDownloader(env()).download(file(), dir) }.code)
        assertNothingLeftBehind()
    }

    // --- dropped connections ---

    @Test fun aBodyCutShortByTheConnectionIsResumedNotAccepted() {
        server.queue { server.truncated() }
        ResumableDownloader(env()).download(file(), dir)
        assertEquals(2, server.seen.size)
        assertTrue(server.seen[1].getHeader("Range")!!.startsWith("bytes="))
        assertArrayEquals(data, target().readBytes())
        assertEquals(1, sleeps.size)
    }

    @Test fun aCleanEofBeforeTheExpectedSizeWithNoContentLengthIsAlsoADroppedConnection() {
        // chunked, no Content-Length, closes politely after half the file: nothing throws, only the length gives it away
        server.queue { MockResponse().setResponseCode(200).setHeader("ETag", "\"v1\"").setChunkedBody(Buffer().write(data, 0, 300_000), 8192) }
        ResumableDownloader(env()).download(file(), dir)
        assertEquals("bytes=300000-", server.seen[1].getHeader("Range"))
        assertArrayEquals(data, target().readBytes())
    }

    @Test fun attemptsThatMakeProgressDoNotUseUpTheRetryBudget() {
        repeat(7) { server.queue { r -> server.truncated(from = r.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0, status = if (r.getHeader("Range") != null) 206 else 200, headers = rangeHeaders(r)) } }
        val policy = RetryPolicy(maxAttemptsWithoutProgress = 3, random = { 0.5 })
        ResumableDownloader(env(retry = policy)).download(file(), dir)
        assertEquals(8, server.seen.size)
        assertArrayEquals(data, target().readBytes())
    }

    private fun rangeHeaders(r: okhttp3.mockwebserver.RecordedRequest): Map<String, String> {
        val from = r.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: return mapOf("ETag" to "\"v1\"")
        return mapOf("Content-Range" to "bytes $from-${data.size - 1}/${data.size}", "ETag" to "\"v1\"")
    }

    // --- retries ---

    @Test fun aServerThatKeepsFailingIsRetriedWithGrowingJitteredDelaysThenGivenUp() {
        repeat(20) { server.queue { MockResponse().setResponseCode(503) } }
        val policy = RetryPolicy(maxAttemptsWithoutProgress = 5, baseDelayMs = 1000, maxDelayMs = 30_000, random = { 0.5 })
        val e = failure { ResumableDownloader(env(retry = policy)).download(file(), dir) }
        assertEquals(DownloadErrorCode.RETRIES_EXHAUSTED, e.code)
        assertEquals(5, server.seen.size)
        assertEquals(listOf(750L, 1500L, 3000L, 6000L), sleeps) // half fixed + half (random 0.5) of 1s,2s,4s,8s
        assertNothingLeftBehind()
    }

    @Test fun theBackoffIsCappedAndTheJitterStaysInsideItsBand() {
        val low = RetryPolicy(baseDelayMs = 1000, maxDelayMs = 30_000, random = { 0.0 })
        val high = RetryPolicy(baseDelayMs = 1000, maxDelayMs = 30_000, random = { 0.999999 })
        assertEquals(500L, low.delayMs(0)); assertTrue(high.delayMs(0) in 999L..1000L)
        assertEquals(15_000L, low.delayMs(30)); assertTrue(high.delayMs(30) <= 30_000L) // exponent is clamped, no overflow
        assertEquals(20_000L, RetryPolicy(random = { 0.0 }).delayMs(0, serverHintMs = 20_000)) // Retry-After wins when longer
        assertEquals(30_000L, RetryPolicy(random = { 0.0 }).delayMs(0, serverHintMs = 600_000)) // but is capped
    }

    @Test fun a404IsNotRetried() {
        server.queue { MockResponse().setResponseCode(404) }
        val e = failure { ResumableDownloader(env()).download(file(), dir) }
        assertEquals(DownloadErrorCode.HTTP_STATUS, e.code); assertEquals(404, e.httpStatus)
        assertEquals(1, server.seen.size); assertTrue(sleeps.isEmpty())
    }

    @Test fun a429HonoursRetryAfter() {
        server.queue { MockResponse().setResponseCode(429).setHeader("Retry-After", "20") }
        ResumableDownloader(env()).download(file(), dir)
        assertEquals(listOf(20_000L), sleeps)
    }

    @Test fun aWrongContentLengthIsRefusedBeforeDownloadingTheBody() {
        val e = failure { ResumableDownloader(env()).download(file(size = data.size + 5), dir) }
        assertEquals(DownloadErrorCode.SIZE_MISMATCH, e.code)
        assertEquals(data.size.toLong(), e.actualBytes); assertEquals(data.size + 5L, e.expectedBytes)
        assertEquals(1, server.seen.size)
        assertNothingLeftBehind()
    }

    // --- integrity ---

    @Test fun aFileThatFailsItsHashIsDeletedAndReportedNotKept() {
        val e = failure { ResumableDownloader(env()).download(file(sha = sha256(sampleBytes(10))), dir) }
        assertEquals(DownloadErrorCode.HASH_MISMATCH, e.code)
        assertEquals(1, server.seen.size) // a clean download that is wrong is not retried: the server is serving the wrong bytes
        assertNothingLeftBehind()
    }

    @Test fun aFileWithNoPinnedHashIsSizeCheckedAndItsFirstHashIsRecordedAsUnverified() {
        val result = ResumableDownloader(env()).download(file(sha = null), dir)
        assertFalse(result.verified)
        assertEquals(sha256(data), Sha256Record.read(target()))
        assertTrue(File(dir, "model.bin.sha256").readText().startsWith("unverified "))
    }

    @Test fun withoutAPinnedHashAPartIsOnlyContinuedWhenItIsProvablyTheSameObject() {
        part().writeBytes(data.copyOf(250_000)) // no meta file: cannot be proven to belong to this URL
        ResumableDownloader(env()).download(file(sha = null), dir)
        assertNull(server.seen.single().getHeader("Range"))
        assertArrayEquals(data, target().readBytes())
    }

    // --- mirrors ---

    @Test fun whenTheFirstUrlFailsTheNextOneIsTried() {
        server.queue { MockResponse().setResponseCode(404) }
        val result = ResumableDownloader(env()).download(file(urls = arrayOf(server.url("/a"), server.url("/b"))), dir)
        assertEquals(1, result.urlIndex)
        assertEquals(listOf("/a", "/b"), server.seen.map { it.path })
        assertArrayEquals(data, target().readBytes())
    }

    @Test fun whenEveryUrlFailsTheLastErrorIsReported() {
        repeat(2) { server.queue { MockResponse().setResponseCode(404) } }
        val e = failure { ResumableDownloader(env()).download(file(urls = arrayOf(server.url("/a"), server.url("/b"))), dir) }
        assertEquals(404, e.httpStatus)
        assertEquals(2, server.seen.size)
    }

    @Test fun aMirrorThatServesWrongBytesIsDroppedAndTheNextIsUsed() {
        server.queue { MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(data.size) { 1 })) }
        val result = ResumableDownloader(env()).download(file(urls = arrayOf(server.url("/bad"), server.url("/good"))), dir)
        assertEquals(1, result.urlIndex)
        assertArrayEquals(data, target().readBytes())
    }

    // --- free space ---

    @Test fun notEnoughFreeSpaceIsReportedBeforeAnyRequest() {
        val e = failure { ResumableDownloader(env(freeSpace = { 1_000_000 })).download(file(), dir) }
        assertEquals(DownloadErrorCode.NO_SPACE, e.code)
        assertTrue(e.message!!.matches(Regex("Not enough free storage \\(about \\d+ MB needed\\)")))
        assertEquals(0, server.seen.size)
    }

    @Test fun theSpaceCheckCountsOnlyWhatIsStillToDownloadPlusTheMarginAndExtractionSize() {
        val remaining = Space.required(data.size.toLong() - 250_000)
        leaveKilledDownload(250_000)
        ResumableDownloader(env(freeSpace = { remaining })).download(file(), dir) // exactly enough because 250 000 bytes are held
        assertArrayEquals(data, target().readBytes())

        target().delete()
        val e = failure { ResumableDownloader(env(freeSpace = { remaining })).download(file(), dir) } // a fresh start needs more
        assertEquals(DownloadErrorCode.NO_SPACE, e.code)
        val withExtraction = failure { ResumableDownloader(env(freeSpace = { Space.required(data.size.toLong()) })).download(file(), dir, extraBytesNeeded = 1_000_000) }
        assertEquals(DownloadErrorCode.NO_SPACE, withExtraction.code)
    }

    @Test fun noSpaceIsFinalAndIsNotRetriedOnTheNextMirror() {
        var checks = 0
        val e = failure { ResumableDownloader(env(freeSpace = { checks++; 1_000_000 })).download(file(urls = arrayOf(server.url("/a"), server.url("/b"))), dir) }
        assertEquals(DownloadErrorCode.NO_SPACE, e.code)
        assertEquals("a second mirror cannot make room", 1, checks)
        assertEquals(0, server.seen.size)
    }

    @Test fun anUnknownFreeSpaceOfZeroDoesNotBlockTheDownload() {
        ResumableDownloader(env(freeSpace = { 0 })).download(file(), dir)
        assertTrue(target().exists())
    }

    // --- cancellation ---

    @Test fun cancellingStopsTheDownloadKeepsThePartAndTheNextRunResumesIt() {
        var cancelled = false
        val big = sampleBytes(3_000_000); server.data = big
        val f = DownloadFile(listOf(server.url()), "model.bin", big.size.toLong(), sha256(big))
        try {
            ResumableDownloader(env(isCancelled = { cancelled })).download(f, dir) { cancelled = true }
            fail("expected cancellation")
        } catch (e: DownloadCancelledException) {
            assertTrue("a CancellationException so coroutines and the reporter treat it as control flow", CancellationException::class.java.isInstance(e))
        }
        assertFalse(target().exists())
        assertTrue(part().length() in 1L until big.size.toLong())
        val held = part().length()
        ResumableDownloader(env()).download(f, dir)
        assertEquals("bytes=$held-", server.seen.last().getHeader("Range"))
        assertArrayEquals(big, target().readBytes())
    }

    @Test fun cancellingDuringABackoffWaitStopsWithoutAnotherRequest() {
        var cancelled = false
        server.queue { MockResponse().setResponseCode(503) }
        val cancelOnSleep = Sleeper { _, _ -> cancelled = true }
        try {
            ResumableDownloader(DownloadEnvironment(sleeper = cancelOnSleep, isCancelled = { cancelled }, cleartextAllowed = { true })).download(file(), dir)
            fail("expected cancellation")
        } catch (_: DownloadCancelledException) { }
        assertEquals(1, server.seen.size)
    }

    // --- network changes ---

    @Test fun whileTheDeviceIsOfflineTheDownloaderWaitsInsteadOfBurningAttempts() {
        server.queue { MockResponse().setResponseCode(503) }
        var polls = 0
        val online = { ++polls > 3 } // offline for the first three checks after the failure
        ResumableDownloader(env(isOnline = online)).download(file(), dir)
        assertEquals(2, server.seen.size)
        assertEquals(listOf(1000L, 1000L, 1000L), sleeps.take(3))
    }

    @Test fun aWrongOfflineAnswerNeverBlocksADownloadForLongerThanItsBudgetAndThenFailsOpen() {
        repeat(3) { server.queue { MockResponse().setResponseCode(503) } }
        val policy = RetryPolicy(offlineWaitMs = 5_000, random = { 0.5 })
        // isOnline stays false forever (a broken probe): the download must still go ahead after the budget and succeed
        ResumableDownloader(env(retry = policy, isOnline = { false })).download(file(), dir)
        assertEquals(4, server.seen.size)
        assertEquals("one shared budget of five 1 s waits, not five per failure", 5, sleeps.count { it == 1_000L })
        assertArrayEquals(data, target().readBytes())
    }

    @Test fun aProbeThatThrowsCountsAsOnlineAndDelaysNothing() {
        server.queue { MockResponse().setResponseCode(503) }
        ResumableDownloader(env(isOnline = { throw SecurityException("no permission") })).download(file(), dir)
        assertEquals(listOf(750L), sleeps) // only the normal backoff, no offline polling
    }

    @Test fun anUnreachableHostEndsAsOfflineAfterTheRetriesAndKeepsTheCause() {
        val dead = server.url(); server.close(); server = ObjectServer(data)
        val e = failure { ResumableDownloader(env()).download(DownloadFile(listOf(dead), "model.bin", data.size.toLong(), sha256(data)), dir) }
        assertEquals(DownloadErrorCode.RETRIES_EXHAUSTED, e.code)
        assertNotNull("the original I/O error stays attached so the failure reporter still sees it was a connectivity problem", e.cause)
    }

    // --- https only ---

    private val httpsOnly = DownloadEnvironment(retry = RetryPolicy(random = { 0.5 }), sleeper = sleeper)

    @Test fun aCleartextModelUrlIsRefusedBeforeAnyRequestOrAnyFile() {
        val e = failure { ResumableDownloader(httpsOnly).download(file(), dir) }
        assertEquals(DownloadErrorCode.INSECURE_URL, e.code)
        assertEquals(0, server.seen.size)
        assertEquals(0, dir.list()!!.size)
    }

    @Test fun aCleartextMirrorIsRefusedEvenWhenTheFirstUrlIsFine() {
        val e = failure { ResumableDownloader(env()).download(file(urls = arrayOf(server.url("/a"), "http://example.invalid/m.bin")).let { f -> DownloadFile(f.urls, f.fileName, f.sizeBytes, f.sha256) }, dir) }
        // env() allows only localhost over http, so the second URL is the one refused, and nothing was fetched from the first
        assertEquals(DownloadErrorCode.INSECURE_URL, e.code)
        assertEquals(0, server.seen.size)
    }

    @Test fun aRedirectToCleartextOnAnotherHostIsRefusedAndNeverFollowed() {
        ObjectServer(data).use { elsewhere ->
            server.queue { MockResponse().setResponseCode(302).setHeader("Location", elsewhere.url("/stolen.bin")) }
            val allowOnlyTheFirst = DownloadEnvironment(retry = RetryPolicy(random = { 0.5 }), sleeper = sleeper, cleartextAllowed = { it.port == server.url().substringAfter("//").substringAfter(":").substringBefore("/").toInt() })
            val e = failure { ResumableDownloader(allowOnlyTheFirst).download(file(), dir) }
            assertEquals(DownloadErrorCode.INSECURE_URL, e.code)
            assertEquals(0, elsewhere.seen.size)
        }
    }

    @Test fun redirectsAreFollowedByHandAndKeepRangeAndIfRangeOnEveryHop() {
        leaveKilledDownload(250_000)
        server.queue { MockResponse().setResponseCode(302).setHeader("Location", "/cdn/model.bin") }
        ResumableDownloader(env()).download(file(), dir)
        assertEquals(listOf("/model.bin", "/cdn/model.bin"), server.seen.map { it.path })
        server.seen.forEach { assertEquals("bytes=250000-", it.getHeader("Range")); assertEquals("\"v1\"", it.getHeader("If-Range")) }
        assertArrayEquals(data, target().readBytes())
    }

    @Test fun aRedirectLoopEndsAsABadResponse() {
        repeat(20) { server.queue { MockResponse().setResponseCode(302).setHeader("Location", "/model.bin") } }
        assertEquals(DownloadErrorCode.BAD_RESPONSE, failure { ResumableDownloader(env()).download(file(), dir) }.code)
        assertTrue(server.seen.size <= 7)
    }

    // --- housekeeping ---

    @Test fun stalePartsAreSweptAndRecentOnesKept() {
        val old = File(dir, "a.bin.part").also { it.writeText("x"); it.setLastModified(1_000) }
        val oldMeta = File(dir, "a.bin.part.meta").also { it.writeText("x"); it.setLastModified(1_000) }
        val fresh = File(dir, "b.bin.part").also { it.writeText("x"); it.setLastModified(10_000_000) }
        val model = File(dir, "model.bin").also { it.writeText("x"); it.setLastModified(1_000) }
        assertEquals(2, ResumableDownloader.sweepStaleParts(dir, nowMs = 10_000_000 + 1000, maxAgeMs = 5_000_000))
        assertFalse(old.exists()); assertFalse(oldMeta.exists()); assertTrue(fresh.exists()); assertTrue("real models are never swept", model.exists())
    }
}
