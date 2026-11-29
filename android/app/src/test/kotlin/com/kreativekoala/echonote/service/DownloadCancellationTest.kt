package com.kreativekoala.echonote.service

import com.kreativekoala.echonote.modeldl.DownloadCancelledException
import com.kreativekoala.echonote.modeldl.ObjectServer
import com.kreativekoala.echonote.modeldl.sampleBytes
import com.kreativekoala.echonote.modeldl.sha256
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** Leaving the screen (the ViewModel's coroutine being cancelled) must not stop a download; only an explicit cancel does. */
class DownloadCancellationTest {
    companion object { @BeforeClass @JvmStatic fun noKeepAlive() { System.setProperty("http.keepAlive", "false") } }

    @get:Rule val tmp = TemporaryFolder()
    private fun service() = TranscriptionService(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))

    @Test fun cancellingTheCallersCoroutineDoesNotCancelTheDownloadEnvironment() = runBlocking {
        val env = service().newDownloadEnvironment()
        val job = launch(Dispatchers.Default) { kotlinx.coroutines.delay(60_000) }
        job.cancel(); job.join()
        assertFalse(env.isCancelled())
    }

    @Test fun anExplicitCancelIsSeenByTheEnvironment() {
        val s = service(); val env = s.newDownloadEnvironment().also { it.cleartextAllowed = { true } }
        assertFalse(env.isCancelled())
        s.cancelDownload()
        assertTrue(env.isCancelled())
    }

    @Test fun aDownloadStartedByACoroutineThatIsCancelledMidwayStillCompletes() = runBlocking {
        val model = sampleBytes(300_000, 4)
        ObjectServer(model).use { server ->
            server.queue { MockResponse().setBody(server.body()).setBodyDelay(600, TimeUnit.MILLISECONDS) }
            val dir = tmp.newFolder()
            val s = service()
            val job = launch(Dispatchers.IO) {
                ModelDownloader.ensure(dir, listOf(ModelFile(server.url(), "model.onnx", model.size.toLong(), sha256(model))), s.newDownloadEnvironment().also { it.cleartextAllowed = { true } }) {}
            }
            kotlinx.coroutines.delay(150)
            job.cancel() // what clearing the ViewModel does
            job.join()
            assertArrayEquals(model, File(dir, "model.onnx").readBytes())
        }
    }

    @Test fun anExplicitCancelStopsTheDownloadAndKeepsThePartForTheNextTry() {
        val model = sampleBytes(3_000_000, 5)
        ObjectServer(model).use { server ->
            val dir = tmp.newFolder(); val s = service()
            try {
                ModelDownloader.ensure(dir, listOf(ModelFile(server.url(), "model.onnx", model.size.toLong(), sha256(model))), s.newDownloadEnvironment().also { it.cleartextAllowed = { true } }) { s.cancelDownload() }
                fail("expected the download to stop")
            } catch (_: DownloadCancelledException) { }
            assertTrue(File(dir, "model.onnx.part").exists())
            assertFalse(File(dir, "model.onnx").exists())
            s.newDownloadEnvironment().also { it.cleartextAllowed = { true } }.let { assertTrue("the flag stays set until the next transcription resets it", it.isCancelled()) }
        }
    }
}
