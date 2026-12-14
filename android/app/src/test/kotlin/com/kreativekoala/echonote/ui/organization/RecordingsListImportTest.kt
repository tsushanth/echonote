package com.kreativekoala.echonote.ui.organization

import android.net.Uri
import com.kreativekoala.echonote.data.repository.RecordingRepository
import com.kreativekoala.echonote.service.PremiumManager
import com.kreativekoala.echonote.share.ShareFailure
import com.kreativekoala.echonote.share.SharedAudioImporter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingsListImportTest {
    private val importer = mockk<SharedAudioImporter>()
    private val uri = mockk<Uri>()

    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun viewModel(): RecordingsListViewModel {
        val repo = mockk<RecordingRepository>(relaxed = true)
        every { repo.getAllRecordings() } returns flowOf(emptyList())
        return RecordingsListViewModel(repo, mockk<PremiumManager>(relaxed = true), importer)
    }

    @Test fun failedImportIsReported() = runTest {
        coEvery { importer.import(uri, 0) } returns SharedAudioImporter.Outcome.Fail(ShareFailure.UNREADABLE)
        val vm = viewModel()
        vm.importFile(uri)
        assertEquals(ShareFailure.UNREADABLE, vm.importFailures.first())
        coVerify(exactly = 1) { importer.import(uri, 0) }
    }

    @Test fun oversizedImportIsReported() = runTest {
        coEvery { importer.import(uri, 0) } returns SharedAudioImporter.Outcome.Fail(ShareFailure.TOO_LONG)
        val vm = viewModel()
        vm.importFile(uri)
        assertEquals(ShareFailure.TOO_LONG, vm.importFailures.first())
    }

    @Test fun successfulImportReportsNothing() = runTest {
        coEvery { importer.import(uri, 0) } returns SharedAudioImporter.Outcome.Ok("id")
        val vm = viewModel()
        vm.importFile(uri)
        assertNull(withTimeoutOrNull(100) { vm.importFailures.first() })
    }
}
