package com.kreativekoala.echonote.recovery

import android.media.MediaMetadataRetriever
import java.io.File

/**
 * Says whether a file on disk is audio a player can open, and how long it is. Null means it could not be read as audio.
 * An interface so the recovery rules are tested on the JVM without Android's media stack.
 */
fun interface AudioProbe {
    fun durationMs(file: File): Long?
}

/**
 * The real probe. A recording the encoder never finished has no index (the `moov` box of an M4A is written when the
 * recorder stops), and Android refuses to open it: setDataSource throws or reports no duration. Both mean null here.
 */
class MediaAudioProbe : AudioProbe {
    override fun durationMs(file: File): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            if (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "no") return null
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0L }
        } catch (_: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }
}
