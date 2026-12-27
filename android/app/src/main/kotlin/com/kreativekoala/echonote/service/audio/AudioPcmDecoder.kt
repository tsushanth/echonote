package com.kreativekoala.echonote.service.audio

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Decodes an audio file to mono 16-bit PCM, for transcription and for the share-import check.
 *
 * 1. The platform path: MediaExtractor (by path, then by file descriptor) and a MediaCodec decoder. When the first decoder
 *    cannot be created, configured or produces nothing, up to [MAX_DECODERS] others that claim the format are tried
 *    (software first: hardware decoders can be busy with playback, and some vendor decoders fail on valid files).
 *    Any output PCM encoding (16-bit, 8-bit, 24-bit, 32-bit, float) is converted; before 1.15.26 float or 24-bit output
 *    (e.g. a float WAV through the raw decoder) was read as 16-bit noise.
 * 2. When the platform path produced no audio, a fallback chosen by the file's own header: a WAV reader, an Ogg Opus
 *    demuxer feeding the platform Opus decoder, or a raw AMR (NB/WB) frame reader feeding the platform AMR decoder.
 *    None of this needs FFmpeg.
 *
 * [Info] carries closed labels only (container, codec, stage, which decoder worked) for analytics and failure reports.
 */
object AudioPcmDecoder {

    /** What happened, in closed labels. [stage] is set only when nothing was decoded. */
    class Info {
        var container: String = "other"
        var codec: String = "none"
        var decoder: String = "none"
        var stage: String = ""
        var durationMs: Long = 0L
        var error: Throwable? = null
    }

    class Result(val samples: Long, val info: Info) {
        val ok: Boolean get() = samples > 0
    }

    private const val MAX_DECODERS = 3
    private const val TIMEOUT_US = 10_000L
    /** Empty 10 ms polls tolerated after the input end before giving up on a decoder that never signals its own end (~2 s). */
    private const val DRAIN_TRIES = 200

    /**
     * Decodes [path]. [onPcm] gets mono samples and their sample rate as they are produced (the rate can change once,
     * e.g. HE-AAC). [shouldStop] ends the decode early (counts as success if anything was produced).
     */
    fun decode(
        path: String,
        onProgress: (Float) -> Unit = {},
        shouldStop: () -> Boolean = { false },
        onPcm: (ShortArray, Int) -> Unit
    ): Result {
        val file = File(path)
        val info = Info()
        info.container = AudioSniff.container(file)
        var produced = 0L
        val sink: (ShortArray, Int) -> Unit = { mono, rate -> if (mono.isNotEmpty()) { produced += mono.size; onPcm(mono, rate) } }

        platform(path, info, onProgress, shouldStop, sink)
        if (produced > 0 || shouldStop()) return Result(produced, info)

        val platformStage = info.stage
        val fallback = when (info.container) {
            "wav" -> "wav"
            "ogg" -> "ogg_opus"
            "amr_nb", "amr_wb" -> "amr"
            else -> null
        }
        if (fallback != null) {
            try {
                when (fallback) {
                    "wav" -> wav(file, info, onProgress, shouldStop, sink)
                    "ogg_opus" -> oggOpus(file, info, onProgress, shouldStop, sink)
                    "amr" -> amr(file, info.container == "amr_wb", info, onProgress, shouldStop, sink)
                }
            } catch (e: Exception) {
                if (info.error == null) info.error = e
            }
            if (produced > 0) {
                info.decoder = fallback
                info.stage = ""
            } else {
                info.stage = if (platformStage.isNotEmpty()) platformStage else "no_output"
            }
        }
        if (produced == 0L && info.stage.isEmpty()) info.stage = "no_output"
        return Result(produced, info)
    }

    /** Duration without decoding: from the extractor, else from the fallback readers' headers. 0 when unknown. */
    fun durationMs(path: String): Long {
        val file = File(path)
        val extractor = MediaExtractor()
        try {
            if (openExtractor(extractor, path)) {
                for (i in 0 until extractor.trackCount) {
                    val f = extractor.getTrackFormat(i)
                    if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true && f.containsKey(MediaFormat.KEY_DURATION)) {
                        val d = f.getLong(MediaFormat.KEY_DURATION) / 1000
                        if (d > 0) return d
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
        return try {
            when (AudioSniff.container(file)) {
                "wav" -> WavReader.open(file)?.durationMs ?: 0L
                "amr_nb" -> amrFrameCount(file, false) * 20
                "amr_wb" -> amrFrameCount(file, true) * 20
                "ogg" -> oggDurationMs(file)
                else -> 0L
            }
        } catch (_: Exception) { 0L }
    }

    // --- platform path ---

    private fun openExtractor(extractor: MediaExtractor, path: String): Boolean {
        try {
            extractor.setDataSource(path)
            return true
        } catch (_: Exception) {}
        // Some extractors only accept a file descriptor.
        return try {
            FileInputStream(path).use { extractor.setDataSource(it.fd) }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun platform(
        path: String,
        info: Info,
        onProgress: (Float) -> Unit,
        shouldStop: () -> Boolean,
        sink: (ShortArray, Int) -> Unit
    ) {
        val extractor = MediaExtractor()
        try {
            if (!openExtractor(extractor, path)) { info.stage = "extractor"; return }
            var track = -1
            for (i in 0 until extractor.trackCount) {
                if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { track = i; break }
            }
            if (track < 0) { info.stage = "no_track"; return }
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: run { info.stage = "no_track"; return }
            info.codec = AudioSniff.codec(mime)
            val totalUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            info.durationMs = totalUs / 1000
            extractor.selectTrack(track)

            val candidates = decoderNames(mime)
            if (candidates.isEmpty()) { info.stage = "no_decoder"; return }
            var produced = 0L
            for ((index, name) in candidates.withIndex()) {
                if (index > 0) try { extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC) } catch (_: Exception) {}
                val codec = try {
                    if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(mime)
                } catch (e: Exception) {
                    info.error = e; info.stage = "no_decoder"; continue
                }
                try {
                    try {
                        codec.configure(format, null, null, 0)
                        codec.start()
                    } catch (e: Exception) {
                        info.error = e; info.stage = "configure"; continue
                    }
                    val inputEncoding = if (mime == "audio/raw" && format.containsKey(MediaFormat.KEY_PCM_ENCODING))
                        format.getInteger(MediaFormat.KEY_PCM_ENCODING) else PcmConvert.ENCODING_PCM_16BIT
                    try {
                        produced += runCodec(
                            codec,
                            sampleRate = intOr(format, MediaFormat.KEY_SAMPLE_RATE, 16000),
                            channels = intOr(format, MediaFormat.KEY_CHANNEL_COUNT, 1),
                            encoding = inputEncoding,
                            shouldStop = shouldStop,
                            sink = sink
                        ) { buf ->
                            val size = extractor.readSampleData(buf, 0)
                            if (size < 0) null else {
                                val t = extractor.sampleTime
                                extractor.advance()
                                if (totalUs > 0) onProgress((t.toFloat() / totalUs).coerceIn(0f, 1f))
                                Feed(size, t)
                            }
                        }
                    } catch (e: Exception) {
                        // Audio already handed out stays used (a broken tail should not cost the whole file).
                        info.error = e
                        if (produced == 0L) info.stage = "decode"
                    }
                } finally {
                    try { codec.stop() } catch (_: Exception) {}
                    try { codec.release() } catch (_: Exception) {}
                }
                if (produced > 0) {
                    info.decoder = if (index == 0) "platform" else "platform_alt"
                    info.stage = ""
                    return
                }
                if (shouldStop()) return
                if (info.stage.isEmpty()) info.stage = "no_output"
            }
        } catch (e: Exception) {
            info.error = e
            if (info.stage.isEmpty()) info.stage = "extractor"
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /** Software-only decoders first (from Android 10, where that can be asked), then the rest; null = createDecoderByType. */
    private fun decoderNames(mime: String): List<String?> {
        val names = ArrayList<String>()
        val software = ArrayList<String>()
        try {
            for (ci in MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos) {
                if (ci.isEncoder) continue
                if (ci.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ci.isSoftwareOnly) software.add(ci.name) else names.add(ci.name)
            }
        } catch (_: Exception) {}
        val all = (software + names).distinct().take(MAX_DECODERS)
        return if (all.isEmpty()) listOf(null) else all
    }

    private fun intOr(f: MediaFormat, key: String, default: Int): Int =
        try { if (f.containsKey(key)) f.getInteger(key) else default } catch (_: Exception) { default }

    private class Feed(val size: Int, val timeUs: Long)

    /**
     * Pumps one started decoder: [feed] fills an input buffer and returns its size and time, or null at the end of the
     * input. Output is converted to mono 16-bit and handed to [sink]. Returns the mono samples produced.
     */
    private fun runCodec(
        codec: MediaCodec,
        sampleRate: Int,
        channels: Int,
        encoding: Int,
        shouldStop: () -> Boolean,
        sink: (ShortArray, Int) -> Unit,
        feed: (ByteBuffer) -> Feed?
    ): Long {
        var rate = sampleRate
        var ch = channels.coerceAtLeast(1)
        var enc = encoding
        val bufferInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var idleAfterEos = 0
        var produced = 0L
        while (!shouldStop()) {
            if (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                if (inIndex >= 0) {
                    val buf = codec.getInputBuffer(inIndex) ?: throw IllegalStateException("no input buffer")
                    buf.clear()
                    val f = feed(buf)
                    if (f == null) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inIndex, 0, f.size, f.timeUs, 0)
                    }
                }
            }
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
            when {
                outIndex >= 0 -> {
                    idleAfterEos = 0
                    val out = codec.getOutputBuffer(outIndex)
                    if (out != null && bufferInfo.size > 0) {
                        out.position(bufferInfo.offset)
                        out.limit(bufferInfo.offset + bufferInfo.size)
                        val mono = PcmConvert.toMono(PcmConvert.toShorts(out, enc), ch)
                        produced += mono.size
                        sink(mono, rate)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    ch = intOr(f, MediaFormat.KEY_CHANNEL_COUNT, ch).coerceAtLeast(1)
                    rate = intOr(f, MediaFormat.KEY_SAMPLE_RATE, rate)
                    enc = intOr(f, MediaFormat.KEY_PCM_ENCODING, PcmConvert.ENCODING_PCM_16BIT)
                }
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone -> {
                    if (++idleAfterEos >= DRAIN_TRIES) break
                }
            }
        }
        return produced
    }

    // --- fallbacks ---

    private fun wav(file: File, info: Info, onProgress: (Float) -> Unit, shouldStop: () -> Boolean, sink: (ShortArray, Int) -> Unit) {
        val reader = WavReader.open(file) ?: run { info.stage = "fallback_header"; return }
        info.codec = when (reader.formatTag) { WavReader.FORMAT_ALAW, WavReader.FORMAT_MULAW -> "g711"; else -> "raw" }
        info.durationMs = reader.durationMs
        val totalFrames = (reader.durationMs * reader.sampleRate / 1000).coerceAtLeast(1)
        var done = 0L
        reader.readMono(shouldStop) { block ->
            done += block.size
            onProgress((done.toFloat() / totalFrames).coerceIn(0f, 1f))
            sink(block, reader.sampleRate)
        }
    }

    private fun oggOpus(file: File, info: Info, onProgress: (Float) -> Unit, shouldStop: () -> Boolean, sink: (ShortArray, Int) -> Unit) {
        BufferedInputStream(FileInputStream(file), 64 * 1024).use { input ->
            val counting = CountingStream(input)
            val ogg = OggPacketReader(counting)
            val headPacket = ogg.next() ?: run { info.stage = "fallback_header"; return }
            val head = OpusHead.parse(headPacket) ?: run { info.stage = "fallback_header"; return } // Vorbis or other: no fallback
            info.codec = "opus"
            ogg.next() // OpusTags
            val format = MediaFormat.createAudioFormat("audio/opus", 48000, head.channels.coerceIn(1, 2))
            format.setByteBuffer("csd-0", ByteBuffer.wrap(headPacket))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(OpusHead.nanosLe(head.preSkip * 1_000_000_000L / 48000)))
            format.setByteBuffer("csd-2", ByteBuffer.wrap(OpusHead.nanosLe(80_000_000L)))
            val total = file.length().coerceAtLeast(1)
            var timeUs = 0L
            withDecoder("audio/opus", format, info) { codec ->
                runCodec(codec, 48000, head.channels.coerceIn(1, 2), PcmConvert.ENCODING_PCM_16BIT, shouldStop, sink) { buf ->
                    val packet = ogg.next() ?: return@runCodec null
                    if (packet.size > buf.remaining()) return@runCodec Feed(0, timeUs)
                    buf.put(packet)
                    val t = timeUs
                    timeUs += 20_000
                    onProgress((counting.count.toFloat() / total).coerceIn(0f, 1f))
                    Feed(packet.size, t)
                }
            }
        }
    }

    private fun amr(file: File, wideband: Boolean, info: Info, onProgress: (Float) -> Unit, shouldStop: () -> Boolean, sink: (ShortArray, Int) -> Unit) {
        val mime = if (wideband) "audio/amr-wb" else "audio/3gpp"
        val rate = if (wideband) 16000 else 8000
        info.codec = if (wideband) "amr_wb" else "amr_nb"
        info.durationMs = amrFrameCount(file, wideband) * 20
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(AmrFrames.headerLength(wideband).toLong())
            val total = raf.length().coerceAtLeast(1)
            val format = MediaFormat.createAudioFormat(mime, rate, 1)
            var timeUs = 0L
            val frame = ByteArray(64)
            withDecoder(mime, format, info) { codec ->
                runCodec(codec, rate, 1, PcmConvert.ENCODING_PCM_16BIT, shouldStop, sink) { buf ->
                    val toc = raf.read()
                    if (toc < 0) return@runCodec null
                    val len = AmrFrames.frameLength(toc, wideband)
                    frame[0] = toc.toByte()
                    if (len > 1 && raf.read(frame, 1, len - 1) < len - 1) return@runCodec null
                    buf.put(frame, 0, len)
                    val t = timeUs
                    timeUs += 20_000
                    onProgress((raf.filePointer.toFloat() / total).coerceIn(0f, 1f))
                    Feed(len, t)
                }
            }
        }
    }

    /** Creates, configures and starts the first decoder for [mime] that accepts [format], runs [block], always releases it. */
    private fun withDecoder(mime: String, format: MediaFormat, info: Info, block: (MediaCodec) -> Long) {
        for (name in decoderNames(mime)) {
            val codec = try {
                if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) { info.error = e; continue }
            try {
                try {
                    codec.configure(format, null, null, 0)
                    codec.start()
                } catch (e: Exception) { info.error = e; continue }
                block(codec)
                return
            } finally {
                try { codec.stop() } catch (_: Exception) {}
                try { codec.release() } catch (_: Exception) {}
            }
        }
        info.stage = "no_decoder"
    }

    private fun amrFrameCount(file: File, wideband: Boolean): Long {
        var frames = 0L
        RandomAccessFile(file, "r").use { raf ->
            var pos = AmrFrames.headerLength(wideband).toLong()
            val len = raf.length()
            while (pos < len) {
                raf.seek(pos)
                val toc = raf.read()
                if (toc < 0) break
                pos += AmrFrames.frameLength(toc, wideband)
                frames++
            }
        }
        return frames
    }

    private fun oggDurationMs(file: File): Long {
        BufferedInputStream(FileInputStream(file), 64 * 1024).use { input ->
            val ogg = OggPacketReader(input)
            val head = ogg.next()?.let { OpusHead.parse(it) } ?: return 0L
            while (ogg.next() != null) { /* walk to the last page */ }
            val samples = ogg.lastGranule - head.preSkip
            return if (samples > 0) samples * 1000 / 48000 else 0L
        }
    }

    private class CountingStream(private val inner: java.io.InputStream) : java.io.InputStream() {
        var count = 0L
            private set
        override fun read(): Int = inner.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len).also { if (it > 0) count += it }
    }
}
