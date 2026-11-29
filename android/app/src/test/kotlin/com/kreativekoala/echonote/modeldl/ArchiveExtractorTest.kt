package com.kreativekoala.echonote.modeldl

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveExtractorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun tarBz2(vararg entries: Pair<String, ByteArray>): File {
        val f = tmp.newFile()
        TarArchiveOutputStream(BZip2CompressorOutputStream(f.outputStream())).use { tar ->
            for ((name, bytes) in entries) { tar.putArchiveEntry(TarArchiveEntry(name).also { it.size = bytes.size.toLong() }); tar.write(bytes); tar.closeArchiveEntry() }
        }
        return f
    }

    private fun zip(vararg entries: Pair<String, ByteArray>): File {
        val f = tmp.newFile()
        ZipOutputStream(f.outputStream()).use { z -> for ((name, bytes) in entries) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() } }
        return f
    }

    private fun code(block: () -> Unit): DownloadErrorCode = try { block(); fail("expected failure"); throw AssertionError() } catch (e: ModelDownloadException) { e.code }

    private val a = sampleBytes(4000, 1)
    private val b = "tokens\n".toByteArray()
    private val specs = listOf(ExtractSpec("model.onnx", a.size.toLong(), sha256(a), archiveName = "model.int8.onnx"), ExtractSpec("tokens.txt", b.size.toLong(), sha256(b)))

    // --- tar.bz2 ---

    @Test fun tarTakesTheWantedFilesRenamesThemAndLeavesNoStagingFolder() {
        val dest = tmp.newFolder()
        ArchiveExtractor.extractTarBz2(tarBz2("pkg/model.int8.onnx" to a, "pkg/tokens.txt" to b, "pkg/test_wavs/x.wav" to ByteArray(50)), specs, dest)
        assertEquals(listOf("model.onnx", "tokens.txt"), dest.list()!!.sorted())
        assertArrayEquals(a, File(dest, "model.onnx").readBytes())
    }

    @Test fun aFailureOnTheSecondFileLeavesNoFirstFileBehind() {
        val dest = tmp.newFolder()
        val badTokens = "tokenz\n".toByteArray()
        assertEquals(DownloadErrorCode.ARCHIVE_ENTRY_HASH, code { ArchiveExtractor.extractTarBz2(tarBz2("p/model.int8.onnx" to a, "p/tokens.txt" to badTokens), specs, dest) })
        assertEquals(emptyList<String>(), dest.list()!!.toList()) // all or nothing; and no .staging left
    }

    @Test fun aWrongSizedEntryIsRefusedAndAMissingOneIsReported() {
        assertEquals(DownloadErrorCode.ARCHIVE_ENTRY_SIZE, code { ArchiveExtractor.extractTarBz2(tarBz2("p/model.int8.onnx" to a + 1, "p/tokens.txt" to b), specs, tmp.newFolder()) })
        val dest = tmp.newFolder()
        assertEquals(DownloadErrorCode.ARCHIVE_ENTRY_MISSING, code { ArchiveExtractor.extractTarBz2(tarBz2("p/model.int8.onnx" to a), specs, dest) })
        assertEquals(0, dest.list()!!.size)
    }

    @Test fun anArchiveThatIsNotValidBzip2IsUnreadableNotACrash() {
        val junk = tmp.newFile().also { it.writeBytes(ByteArray(2000) { 9 }) }
        val dest = tmp.newFolder()
        assertEquals(DownloadErrorCode.ARCHIVE_UNREADABLE, code { ArchiveExtractor.extractTarBz2(junk, specs, dest) })
        assertEquals(0, dest.list()!!.size)
    }

    @Test fun anArchiveCutOffInTheMiddleIsUnreadableAndLeavesNothing() {
        val whole = tarBz2("p/model.int8.onnx" to sampleBytes(200_000, 5), "p/tokens.txt" to b)
        val cut = tmp.newFile().also { it.writeBytes(whole.readBytes().copyOf((whole.length() / 2).toInt())) }
        val dest = tmp.newFolder()
        val bigSpecs = listOf(ExtractSpec("model.onnx", 200_000, sha256(sampleBytes(200_000, 5)), archiveName = "model.int8.onnx"), specs[1])
        val c = code { ArchiveExtractor.extractTarBz2(cut, bigSpecs, dest) }
        assertTrue(c == DownloadErrorCode.ARCHIVE_UNREADABLE || c == DownloadErrorCode.ARCHIVE_ENTRY_MISSING)
        assertEquals(0, dest.list()!!.size)
    }

    // --- zip ---

    @Test fun zipDropsTheTopFolderAndAppearsOnlyWhenComplete() {
        val dest = File(tmp.newFolder(), "vosk-model-en")
        ArchiveExtractor.extractZip(zip("vosk-model-small/am/final.mdl" to a, "vosk-model-small/README" to b), dest, maxExtractedBytes = 1_000_000)
        assertArrayEquals(a, File(dest, "am/final.mdl").readBytes())
        assertArrayEquals(b, File(dest, "README").readBytes())
        assertEquals(listOf("vosk-model-en"), dest.parentFile.list()!!.toList()) // staging folder gone
    }

    @Test fun zipSlipEntriesAreRefusedAndNothingIsCreated() {
        val parent = tmp.newFolder(); val dest = File(parent, "vosk-model-en")
        assertEquals(DownloadErrorCode.ARCHIVE_UNREADABLE, code { ArchiveExtractor.extractZip(zip("top/ok.txt" to b, "top/../../evil.txt" to a), dest, 1_000_000) })
        assertEquals(emptyList<String>(), parent.list()!!.toList())
        assertFalse(File(parent.parentFile, "evil.txt").exists())
    }

    @Test fun aZipThatUnpacksToMoreThanTheCapIsRefused() {
        val parent = tmp.newFolder()
        assertEquals(DownloadErrorCode.ARCHIVE_ENTRY_SIZE, code { ArchiveExtractor.extractZip(zip("top/big" to ByteArray(100_000)), File(parent, "m"), maxExtractedBytes = 50_000) })
        assertEquals(0, parent.list()!!.size)
    }

    /** A zip whose central directory claims [claimed] bytes for the first entry while it really holds more: a zip bomb with a lying header. */
    private fun zipWithLyingSize(real: ByteArray, claimed: Int): File {
        val f = zip("top/bomb" to real)
        val bytes = f.readBytes()
        val central = (0 until bytes.size - 4).first { bytes[it] == 0x50.toByte() && bytes[it + 1] == 0x4b.toByte() && bytes[it + 2] == 0x01.toByte() && bytes[it + 3] == 0x02.toByte() }
        for (i in 0 until 4) bytes[central + 24 + i] = ((claimed shr (8 * i)) and 0xff).toByte() // uncompressed size
        f.writeBytes(bytes)
        return f
    }

    @Test fun aZipWhoseHeaderUnderstatesItsSizeIsStoppedWhileStreamingAndLeavesNothing() {
        val parent = tmp.newFolder()
        val bomb = zipWithLyingSize(ByteArray(2_000_000), claimed = 10) // deflates to a few KB, inflates to 2 MB
        val c = code { ArchiveExtractor.extractZip(bomb, File(parent, "m"), maxExtractedBytes = 100_000) }
        assertEquals(DownloadErrorCode.ARCHIVE_ENTRY_SIZE, c)
        assertEquals("nothing may be left behind, not even the staging folder", 0, parent.list()!!.size)
    }

    @Test fun theDeclaredSizeIsCheckedBeforeAnythingIsWrittenOrSpaceIsChecked() {
        val parent = tmp.newFolder()
        var spaceChecks = 0
        val c = code { ArchiveExtractor.extractZip(zip("top/big" to ByteArray(100_000)), File(parent, "m"), maxExtractedBytes = 50_000) { spaceChecks++ } }
        assertEquals(DownloadErrorCode.ARCHIVE_ENTRY_SIZE, c)
        assertEquals("an oversize zip must be refused before it is considered for unpacking", 0, spaceChecks)
        assertEquals(0, parent.list()!!.size)
    }

    @Test fun aZipThatIsNotAZipIsUnreadableAndAnExistingModelFolderSurvives() {
        val parent = tmp.newFolder(); val dest = File(parent, "m").also { it.mkdirs(); File(it, "old").writeText("keep") }
        val junk = tmp.newFile().also { it.writeBytes(ByteArray(500) { 3 }) }
        assertEquals(DownloadErrorCode.ARCHIVE_UNREADABLE, code { ArchiveExtractor.extractZip(junk, dest, 1_000_000) })
        assertEquals("keep", File(dest, "old").readText()) // the old folder is replaced only after the new one is complete
        assertEquals(listOf("m"), parent.list()!!.toList())
    }

    @Test fun theSpaceCheckRunsOnTheExactUnpackedSizeBeforeAnythingIsWritten() {
        val parent = tmp.newFolder()
        var asked = -1L
        val c = code { ArchiveExtractor.extractZip(zip("top/x" to a, "top/y" to b), File(parent, "m"), 1_000_000) { asked = it; throw Space.exception(Space.required(it)) } }
        assertEquals(DownloadErrorCode.NO_SPACE, c)
        assertEquals((a.size + b.size).toLong(), asked)
        assertEquals(0, parent.list()!!.size)
    }
}
