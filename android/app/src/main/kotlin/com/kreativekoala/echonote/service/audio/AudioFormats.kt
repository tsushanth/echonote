package com.kreativekoala.echonote.service.audio

import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-JVM pieces of audio decoding (no Android classes, so they are unit tested): what kind of file this is, closed
 * labels for analytics, PCM sample conversion, and small readers for the containers the fallback decoders handle
 * themselves (WAV, Ogg Opus, raw AMR).
 */
object AudioSniff {
    /** Closed container labels for analytics and the failure reporter. Never a file name. */
    val CONTAINERS = setOf("ogg", "mp4", "3gp", "amr_nb", "amr_wb", "wav", "mp3", "webm", "flac", "aac_adts", "caf", "empty", "other")

    fun container(file: File): String {
        val head = ByteArray(16)
        val n = try {
            file.inputStream().use { input -> readUpTo(input, head) }
        } catch (_: Exception) {
            return "other"
        }
        return container(head, n)
    }

    fun container(head: ByteArray, n: Int = head.size): String {
        if (n <= 0) return "empty"
        fun at(offset: Int, ascii: String) = n >= offset + ascii.length &&
            ascii.indices.all { head[offset + it] == ascii[it].code.toByte() }
        return when {
            at(0, "OggS") -> "ogg"
            at(0, "#!AMR-WB\n") -> "amr_wb"
            at(0, "#!AMR\n") -> "amr_nb"
            at(0, "RIFF") && at(8, "WAVE") -> "wav"
            at(0, "RF64") -> "wav"
            at(4, "ftyp") && at(8, "3g") -> "3gp" // i18n-ok: container label
            at(4, "ftyp") -> "mp4"
            at(0, "ID3") -> "mp3"
            at(0, "fLaC") -> "flac"
            at(0, "caff") -> "caf"
            n >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> "webm"
            n >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xF6) == 0xF0 -> "aac_adts"
            n >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0 -> "mp3"
            else -> "other"
        }
    }

    /** Closed codec label for a track MIME type. */
    fun codec(mime: String?): String {
        val m = mime?.lowercase() ?: return "none"
        return when {
            m == "audio/opus" -> "opus"
            m == "audio/vorbis" -> "vorbis"
            m == "audio/mp4a-latm" || m == "audio/aac" -> "aac"
            m == "audio/3gpp" || m == "audio/amr" || m == "audio/amr-nb" -> "amr_nb"
            m == "audio/amr-wb" -> "amr_wb"
            m == "audio/mpeg" -> "mp3"
            m == "audio/flac" -> "flac"
            m == "audio/raw" -> "raw"
            m == "audio/g711-alaw" || m == "audio/g711-mlaw" -> "g711"
            m.startsWith("audio/") -> "other"
            else -> "none"
        }
    }

    val CODECS = setOf("opus", "vorbis", "aac", "amr_nb", "amr_wb", "mp3", "flac", "raw", "g711", "other", "none")

    internal fun readUpTo(input: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return n
    }
}

/** Converts decoder output in any PCM encoding to 16-bit samples, and mixes channels down. */
object PcmConvert {
    // android.media.AudioFormat values, repeated so this file stays free of Android classes.
    const val ENCODING_PCM_16BIT = 2
    const val ENCODING_PCM_8BIT = 3
    const val ENCODING_PCM_FLOAT = 4
    const val ENCODING_PCM_24BIT_PACKED = 21
    const val ENCODING_PCM_32BIT = 22

    fun bytesPerSample(encoding: Int): Int = when (encoding) {
        ENCODING_PCM_8BIT -> 1
        ENCODING_PCM_24BIT_PACKED -> 3
        ENCODING_PCM_FLOAT, ENCODING_PCM_32BIT -> 4
        else -> 2
    }

    /** All remaining bytes of [buf] (little-endian, as MediaCodec hands them out) as 16-bit samples. */
    fun toShorts(buf: ByteBuffer, encoding: Int): ShortArray {
        val b = buf.slice().order(ByteOrder.LITTLE_ENDIAN)
        return when (encoding) {
            ENCODING_PCM_8BIT -> ShortArray(b.remaining()) { (((b.get().toInt() and 0xFF) - 128) shl 8).toShort() }
            ENCODING_PCM_FLOAT -> {
                val f = b.asFloatBuffer()
                ShortArray(f.remaining()) { floatToShort(f.get()) }
            }
            ENCODING_PCM_24BIT_PACKED -> ShortArray(b.remaining() / 3) {
                b.get() // lowest byte is dropped
                val mid = b.get().toInt() and 0xFF
                val hi = b.get().toInt()
                ((hi shl 8) or mid).toShort()
            }
            ENCODING_PCM_32BIT -> {
                val i = b.asIntBuffer()
                ShortArray(i.remaining()) { (i.get() shr 16).toShort() }
            }
            else -> {
                val s = b.asShortBuffer()
                ShortArray(s.remaining()).also { s.get(it) }
            }
        }
    }

    fun floatToShort(v: Float): Short = (v.coerceIn(-1f, 1f) * 32767f).toInt().toShort()

    /** Interleaved [frames] of [channels] samples to mono (average). */
    fun toMono(interleaved: ShortArray, channels: Int): ShortArray {
        if (channels <= 1) return interleaved
        val frames = interleaved.size / channels
        return ShortArray(frames) { i ->
            var sum = 0L
            for (ch in 0 until channels) sum += interleaved[i * channels + ch]
            (sum / channels).toShort()
        }
    }
}

/**
 * Minimal WAV reader for the encodings the platform's WAV extractor or raw decoder may not take on every phone: PCM 8/16/24/32
 * bit, 32/64-bit float, A-law and µ-law, any channel count. Reads the file in place; [readMono] streams mono 16-bit blocks.
 */
class WavReader private constructor(
    private val file: File,
    val formatTag: Int,
    val channels: Int,
    val sampleRate: Int,
    val bitsPerSample: Int,
    private val dataOffset: Long,
    val dataBytes: Long
) {
    val durationMs: Long
        get() {
            val frameBytes = (bitsPerSample / 8).coerceAtLeast(1) * channels
            return if (sampleRate > 0 && frameBytes > 0) dataBytes / frameBytes * 1000 / sampleRate else 0L
        }

    /** Hands out mono 16-bit blocks until the data ends or [shouldStop] says so; returns the frames handed out. */
    fun readMono(shouldStop: () -> Boolean = { false }, onBlock: (ShortArray) -> Unit): Long {
        val bytesPerSample = bitsPerSample / 8
        val frameBytes = bytesPerSample * channels
        val buf = ByteArray(frameBytes * 4096)
        var left = dataBytes
        var frames = 0L
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(dataOffset)
            while (left >= frameBytes && !shouldStop()) {
                val want = minOf(buf.size.toLong(), left - left % frameBytes).toInt()
                val got = readFully(raf, buf, want)
                if (got < frameBytes) break
                val usable = got - got % frameBytes
                left -= usable
                val n = usable / frameBytes
                val mono = ShortArray(n)
                val bb = ByteBuffer.wrap(buf, 0, usable).order(ByteOrder.LITTLE_ENDIAN)
                for (f in 0 until n) {
                    var sum = 0L
                    for (c in 0 until channels) sum += sample(bb)
                    mono[f] = (sum / channels).toShort()
                }
                frames += n
                onBlock(mono)
                if (got < want) break
            }
        }
        return frames
    }

    private fun sample(bb: ByteBuffer): Int = when {
        formatTag == FORMAT_ALAW -> G711.alaw(bb.get().toInt() and 0xFF)
        formatTag == FORMAT_MULAW -> G711.ulaw(bb.get().toInt() and 0xFF)
        formatTag == FORMAT_FLOAT && bitsPerSample == 32 -> PcmConvert.floatToShort(bb.float).toInt()
        formatTag == FORMAT_FLOAT && bitsPerSample == 64 -> PcmConvert.floatToShort(bb.double.toFloat()).toInt()
        bitsPerSample == 8 -> ((bb.get().toInt() and 0xFF) - 128) shl 8
        bitsPerSample == 16 -> bb.short.toInt()
        bitsPerSample == 24 -> { bb.get(); val mid = bb.get().toInt() and 0xFF; val hi = bb.get().toInt(); ((hi shl 8) or mid).toShort().toInt() }
        bitsPerSample == 32 -> bb.int shr 16
        else -> 0
    }

    private fun readFully(raf: RandomAccessFile, buf: ByteArray, len: Int): Int {
        var n = 0
        while (n < len) {
            val r = raf.read(buf, n, len - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    companion object {
        const val FORMAT_PCM = 1
        const val FORMAT_FLOAT = 3
        const val FORMAT_ALAW = 6
        const val FORMAT_MULAW = 7
        private const val FORMAT_EXTENSIBLE = 0xFFFE

        /** Null when the file is not a WAV this reader can decode (e.g. ADPCM or a broken header). */
        fun open(file: File): WavReader? = try {
            parse(file)
        } catch (_: Exception) {
            null
        }

        private fun parse(file: File): WavReader? {
            RandomAccessFile(file, "r").use { raf ->
                val riff = ByteArray(12)
                raf.readFully(riff)
                if (AudioSniff.container(riff, 12) != "wav") return null
                var tag = -1; var ch = 0; var rate = 0; var bits = 0
                var dataOffset = -1L; var dataBytes = 0L
                val header = ByteArray(8)
                while (raf.filePointer + 8 <= raf.length()) {
                    raf.readFully(header)
                    val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                    val id = String(header, 0, 4, Charsets.US_ASCII)
                    val size = bb.getInt(4).toLong() and 0xFFFFFFFFL
                    val start = raf.filePointer
                    when (id) {
                        "fmt " -> {
                            val fmt = ByteArray(minOf(size, 40L).toInt())
                            raf.readFully(fmt)
                            val f = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                            tag = f.getShort(0).toInt() and 0xFFFF
                            ch = f.getShort(2).toInt() and 0xFFFF
                            rate = f.getInt(4)
                            bits = f.getShort(14).toInt() and 0xFFFF
                            if (tag == FORMAT_EXTENSIBLE && fmt.size >= 26) tag = f.getShort(24).toInt() and 0xFFFF
                        }
                        "data" -> {
                            dataOffset = start
                            // A streaming writer may leave the size at 0 or 0xFFFFFFFF: then the data runs to the end of the file.
                            val rest = raf.length() - start
                            dataBytes = if (size == 0L || size > rest) rest else size
                            break
                        }
                    }
                    raf.seek(start + size + (size and 1L))
                }
                val supported = when (tag) {
                    FORMAT_PCM -> bits in setOf(8, 16, 24, 32)
                    FORMAT_FLOAT -> bits == 32 || bits == 64
                    FORMAT_ALAW, FORMAT_MULAW -> bits == 8
                    else -> false
                }
                return if (!supported || ch !in 1..8 || rate !in 1000..384_000 || dataOffset < 0 || dataBytes <= 0) null
                else WavReader(file, tag, ch, rate, bits, dataOffset, dataBytes)
            }
        }
    }
}

/** G.711 expansion to 16-bit. */
object G711 {
    fun ulaw(b: Int): Int {
        val u = b.inv() and 0xFF
        val sign = u and 0x80
        val exponent = (u shr 4) and 0x07
        val mantissa = u and 0x0F
        var sample = ((mantissa shl 3) + 0x84) shl exponent
        sample -= 0x84
        return if (sign != 0) -sample else sample
    }

    fun alaw(b: Int): Int {
        val a = b xor 0x55
        val sign = a and 0x80
        val exponent = (a shr 4) and 0x07
        val mantissa = a and 0x0F
        var sample = if (exponent == 0) (mantissa shl 4) + 8 else ((mantissa shl 4) + 0x108) shl (exponent - 1)
        return if (sign != 0) sample else -sample
    }
}

/**
 * Reads the packets of the first logical stream of an Ogg file (RFC 3533). Enough for Ogg Opus voice notes (WhatsApp,
 * Telegram, Signal): pages are walked in order, lacing values joined into packets, and other streams ignored.
 */
class OggPacketReader(private val input: InputStream) {
    private var serial: Int? = null
    private val pending = ArrayDeque<ByteArray>()
    private var partial: java.io.ByteArrayOutputStream? = null

    /** Granule position of the last page read (for Opus: 48 kHz samples including the pre-skip). */
    var lastGranule: Long = -1
        private set

    /** The next packet, or null at the end of the stream. */
    fun next(): ByteArray? {
        while (pending.isEmpty()) {
            if (!readPage()) return null
        }
        return pending.removeFirst()
    }

    private fun readPage(): Boolean {
        val header = ByteArray(27)
        if (AudioSniff.readUpTo(input, header) < 27) return false
        if (header[0] != 'O'.code.toByte() || header[1] != 'g'.code.toByte() || header[2] != 'g'.code.toByte() || header[3] != 'S'.code.toByte()) {
            throw EOFException("lost Ogg sync")
        }
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val granule = bb.getLong(6)
        val pageSerial = bb.getInt(14)
        val segments = header[26].toInt() and 0xFF
        val lacing = ByteArray(segments)
        if (AudioSniff.readUpTo(input, lacing) < segments) return false
        val bodySize = lacing.sumOf { it.toInt() and 0xFF }
        val body = ByteArray(bodySize)
        if (AudioSniff.readUpTo(input, body) < bodySize) return false
        if (serial == null) serial = pageSerial
        if (pageSerial != serial) return true // another logical stream (e.g. a skeleton or video track)
        if (granule != -1L) lastGranule = granule
        var pos = 0
        for (l in lacing) {
            val len = l.toInt() and 0xFF
            val out = partial ?: java.io.ByteArrayOutputStream().also { partial = it }
            out.write(body, pos, len)
            pos += len
            if (len < 255) {
                pending.addLast(out.toByteArray())
                partial = null
            }
        }
        return true
    }
}

/** Opus identification header ("OpusHead") fields that the decoder set-up needs. */
class OpusHead(val channels: Int, val preSkip: Int) {
    companion object {
        fun parse(packet: ByteArray): OpusHead? {
            if (packet.size < 19 || String(packet, 0, 8, Charsets.US_ASCII) != "OpusHead") return null
            val bb = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
            return OpusHead(channels = packet[9].toInt() and 0xFF, preSkip = bb.getShort(10).toInt() and 0xFFFF)
        }

        /** MediaCodec wants the pre-skip and seek pre-roll as 64-bit nanoseconds (csd-1, csd-2). */
        fun nanosLe(nanos: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(nanos).array()
    }
}

/** Frame layout of raw AMR files (RFC 4867 storage format): each frame is a ToC byte plus a mode-dependent payload. */
object AmrFrames {
    private val NB_BYTES = intArrayOf(12, 13, 15, 17, 19, 20, 26, 31, 5, 0, 0, 0, 0, 0, 0, 0)
    private val WB_BYTES = intArrayOf(17, 23, 32, 36, 40, 46, 50, 58, 60, 5, 0, 0, 0, 0, 0, 0)

    /** Total frame length including the ToC byte. */
    fun frameLength(toc: Int, wideband: Boolean): Int {
        val ft = (toc shr 3) and 0x0F
        return 1 + (if (wideband) WB_BYTES[ft] else NB_BYTES[ft])
    }

    fun headerLength(wideband: Boolean): Int = if (wideband) 9 else 6
}
