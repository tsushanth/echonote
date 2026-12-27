package com.kreativekoala.echonote.service.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** The pure parts of the decoding fallbacks: file sniffing, PCM conversion and the WAV, Ogg and AMR readers. */
class AudioFormatsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun bytes(s: String) = s.toByteArray(Charsets.US_ASCII)

    @Test fun sniffsTheCommonSharedFormatsByTheirHeader() {
        assertEquals("ogg", AudioSniff.container(bytes("OggS\u0000\u0002rest")))
        assertEquals("amr_nb", AudioSniff.container(bytes("#!AMR\n<frames>")))
        assertEquals("amr_wb", AudioSniff.container(bytes("#!AMR-WB\n<frames>")))
        assertEquals("wav", AudioSniff.container(bytes("RIFF\u0000\u0000\u0000\u0000WAVEfmt ")))
        assertEquals("3gp", AudioSniff.container(bytes("\u0000\u0000\u0000\u0018ftyp3gp4")))
        assertEquals("mp4", AudioSniff.container(bytes("\u0000\u0000\u0000\u0018ftypM4A ")))
        assertEquals("mp3", AudioSniff.container(bytes("ID3\u0004\u0000")))
        assertEquals("empty", AudioSniff.container(ByteArray(0), 0))
        assertEquals("other", AudioSniff.container(bytes("hello world")))
    }

    @Test fun codecLabelsAreClosed() {
        assertEquals("opus", AudioSniff.codec("audio/opus"))
        assertEquals("amr_nb", AudioSniff.codec("audio/3gpp"))
        assertEquals("amr_wb", AudioSniff.codec("audio/amr-wb"))
        assertEquals("aac", AudioSniff.codec("audio/mp4a-latm"))
        assertEquals("other", AudioSniff.codec("audio/x-something"))
        assertEquals("none", AudioSniff.codec(null))
        for (m in listOf("audio/opus", "audio/raw", "video/avc", null)) assertTrue(AudioSniff.codec(m) in AudioSniff.CODECS)
    }

    @Test fun floatAnd24BitDecoderOutputIsConvertedNotReadAs16Bit() {
        val f = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.5f).putFloat(-1f)
        f.flip()
        assertArrayEquals(shortArrayOf(16383, -32767), PcmConvert.toShorts(f, PcmConvert.ENCODING_PCM_FLOAT))
        // 24-bit little endian: 0x400000 (half scale) and -0x400000
        val b24 = ByteBuffer.wrap(byteArrayOf(0x00, 0x00, 0x40, 0x00, 0x00, 0xC0.toByte()))
        assertArrayEquals(shortArrayOf(0x4000, -0x4000), PcmConvert.toShorts(b24, PcmConvert.ENCODING_PCM_24BIT_PACKED))
        val b8 = ByteBuffer.wrap(byteArrayOf(0x80.toByte(), 0xFF.toByte(), 0x00))
        assertArrayEquals(shortArrayOf(0, (127 shl 8).toShort(), -32768), PcmConvert.toShorts(b8, PcmConvert.ENCODING_PCM_8BIT))
        assertArrayEquals(shortArrayOf(150), PcmConvert.toMono(shortArrayOf(100, 200), 2))
    }

    private fun wav(tag: Int, channels: Int, rate: Int, bits: Int, data: ByteArray, dataSize: Int = data.size): File {
        val out = ByteArrayOutputStream()
        fun le32(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        fun le16(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
        out.write(bytes("RIFF")); out.write(le32(36 + data.size)); out.write(bytes("WAVE"))
        out.write(bytes("LIST")); out.write(le32(4)); out.write(bytes("INFO")) // an extra chunk before fmt/data
        out.write(bytes("fmt ")); out.write(le32(16)); out.write(le16(tag)); out.write(le16(channels)); out.write(le32(rate))
        out.write(le32(rate * channels * bits / 8)); out.write(le16(channels * bits / 8)); out.write(le16(bits))
        out.write(bytes("data")); out.write(le32(dataSize)); out.write(data)
        return tmp.newFile().also { it.writeBytes(out.toByteArray()) }
    }

    private fun read(file: File): ShortArray {
        val r = WavReader.open(file)!!
        val all = ArrayList<Short>()
        r.readMono { all.addAll(it.toList()) }
        return all.toShortArray()
    }

    @Test fun wavReaderHandlesFloat24BitStereoAndG711() {
        val float = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.25f).putFloat(-0.25f).array()
        assertArrayEquals(shortArrayOf(8191, -8191), read(wav(WavReader.FORMAT_FLOAT, 1, 48000, 32, float)))

        val stereo24 = byteArrayOf(0x00, 0x00, 0x40, 0x00, 0x00, 0x20) // L = 0x400000, R = 0x200000
        assertArrayEquals(shortArrayOf(((0x4000 + 0x2000) / 2).toShort()), read(wav(WavReader.FORMAT_PCM, 2, 44100, 24, stereo24)))

        val ulaw = read(wav(WavReader.FORMAT_MULAW, 1, 8000, 8, byteArrayOf(0xFF.toByte(), 0x00, 0x80.toByte())))
        assertEquals(0, ulaw[0].toInt())
        assertTrue(ulaw[1] < -30000 && ulaw[2] > 30000)

        val alaw = read(wav(WavReader.FORMAT_ALAW, 1, 8000, 8, byteArrayOf(0xD5.toByte(), 0x55)))
        assertTrue(abs(alaw[0].toInt()) < 16 && abs(alaw[1].toInt()) < 16)
    }

    @Test fun wavWithAStreamingSizeOfZeroReadsToTheEndAndAdpcmIsLeftToThePlatform() {
        val pcm = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putShort(1000).putShort(-1000).array()
        assertArrayEquals(shortArrayOf(1000, -1000), read(wav(WavReader.FORMAT_PCM, 1, 16000, 16, pcm, dataSize = 0)))
        assertEquals(125, WavReader.open(wav(WavReader.FORMAT_PCM, 1, 16000, 16, ByteArray(4000)))!!.durationMs)
        assertNull(WavReader.open(wav(0x11, 1, 16000, 4, ByteArray(64)))) // IMA ADPCM
    }

    private fun oggPage(serial: Int, seq: Int, granule: Long, packets: List<ByteArray>): ByteArray {
        val lacing = ByteArrayOutputStream()
        for (p in packets) {
            var left = p.size
            while (left >= 255) { lacing.write(255); left -= 255 }
            lacing.write(left)
        }
        val lace = lacing.toByteArray()
        val h = ByteBuffer.allocate(27).order(ByteOrder.LITTLE_ENDIAN)
        h.put(bytes("OggS")); h.put(0); h.put(0); h.putLong(granule); h.putInt(serial); h.putInt(seq); h.putInt(0); h.put(lace.size.toByte())
        return h.array() + lace + packets.fold(ByteArray(0)) { a, b -> a + b }
    }

    @Test fun oggReaderJoinsLacedPacketsAndSkipsOtherStreams() {
        val head = bytes("OpusHead") + byteArrayOf(1, 1, 0x38, 0x01) + ByteArray(7)
        val big = ByteArray(600) { it.toByte() }
        val stream = oggPage(7, 0, 0, listOf(head)) +
            oggPage(99, 0, 0, listOf(bytes("skeleton"))) +
            oggPage(7, 1, 0, listOf(bytes("OpusTags"))) +
            oggPage(7, 2, 48000 + 312, listOf(big, byteArrayOf(1, 2, 3)))
        val r = OggPacketReader(ByteArrayInputStream(stream))
        val first = r.next()!!
        val parsed = OpusHead.parse(first)!!
        assertEquals(1, parsed.channels)
        assertEquals(312, parsed.preSkip)
        assertArrayEquals(bytes("OpusTags"), r.next())
        assertArrayEquals(big, r.next())
        assertArrayEquals(byteArrayOf(1, 2, 3), r.next())
        assertNull(r.next())
        assertEquals(48000L + 312, r.lastGranule)
        assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(6_500_000).array(), OpusHead.nanosLe(6_500_000))
    }

    @Test fun amrFrameLengthsFollowTheStorageFormat() {
        assertEquals(32, AmrFrames.frameLength(0x3C, wideband = false)) // MR122 (FT 7)
        assertEquals(13, AmrFrames.frameLength(0x04, wideband = false)) // MR475 (FT 0)
        assertEquals(6, AmrFrames.frameLength(8 shl 3, wideband = false)) // SID
        assertEquals(1, AmrFrames.frameLength(15 shl 3, wideband = false)) // no data
        assertEquals(61, AmrFrames.frameLength(8 shl 3, wideband = true)) // 23.85 kbit/s
        assertEquals(6, AmrFrames.headerLength(wideband = false))
        assertEquals(9, AmrFrames.headerLength(wideband = true))
    }

    @Test fun levelMeterFindsTheLoudestSecond() {
        val m = com.kreativekoala.echonote.service.LevelMeter()
        m.accept(ShortArray(16000), 16000) // a silent second
        m.accept(ShortArray(16000) { if (it % 2 == 0) 3000 else -3000 }, 16000)
        m.finish()
        assertEquals(32000L, m.samples)
        assertEquals(3000.0, m.loudestP95, 0.5)
        val silent = com.kreativekoala.echonote.service.LevelMeter().apply { accept(ShortArray(8000), 8000); finish() }
        assertTrue(silent.loudestDbfs < com.kreativekoala.echonote.service.QuietAudio.SILENCE_DBFS)
    }
}
