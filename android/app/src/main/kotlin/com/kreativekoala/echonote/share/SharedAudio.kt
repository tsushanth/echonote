package com.kreativekoala.echonote.share

import androidx.annotation.StringRes
import com.kreativekoala.echonote.R
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/**
 * Where audio shared into ClearVoice came from. Only these fixed values ever reach analytics: never a raw package name,
 * file name, or URI.
 */
enum class ShareSource(val code: String) {
    WHATSAPP("whatsapp"),
    WHATSAPP_BUSINESS("whatsapp_business"),
    TELEGRAM("telegram"),
    OTHER("other"),
    UNKNOWN("unknown");

    companion object {
        /**
         * The URI authority is the more reliable signal: the share sheet can report itself as the caller, but a WhatsApp
         * file always lives behind a `com.whatsapp...` provider. [callerPackage] (the activity referrer) is the fallback.
         */
        fun detect(uriAuthority: String?, callerPackage: String?): ShareSource {
            fun fromName(name: String?): ShareSource? {
                val n = name?.lowercase(Locale.ROOT) ?: return null
                return when {
                    n.startsWith("com.whatsapp.w4b") -> WHATSAPP_BUSINESS
                    n.startsWith("com.whatsapp") -> WHATSAPP
                    n.startsWith("org.telegram") || n.startsWith("org.thunderdog.challegram") -> TELEGRAM
                    else -> null
                }
            }
            fromName(uriAuthority)?.let { return it }
            fromName(callerPackage)?.let { return it }
            val hasCaller = !callerPackage.isNullOrBlank() && callerPackage != "android"
            val hasAuthority = !uriAuthority.isNullOrBlank()
            return if (hasCaller || hasAuthority) OTHER else UNKNOWN
        }
    }
}

/** Why a shared file could not be opened. [code] is the fixed value sent to analytics; [message] is what the person reads. */
enum class ShareFailure(val code: String, @StringRes val message: Int) {
    COPY_FAILED("copy_failed", R.string.share_err_copy),
    NO_SPACE("no_space", R.string.share_err_no_space),
    TOO_LONG("too_long", R.string.share_err_too_long),
    NO_AUDIO("no_audio", R.string.share_err_no_audio),
    UNREADABLE("unreadable", R.string.share_err_unreadable)
}

object ShareLimits {
    /** A voice note is a few hundred KB. This bounds a mistakenly shared video or a podcast, not normal use. */
    const val MAX_BYTES = 300L * 1024 * 1024
    const val MAX_DURATION_MS = 2L * 60 * 60 * 1000
    /** More files than this in one share are ignored beyond the limit; keeps a runaway share from filling the phone. */
    const val MAX_FILES = 10

    /** Null when the file is within limits. A duration of 0 means the container did not say; the size cap still applies. */
    fun verdict(durationMs: Long, bytes: Long): ShareFailure? = when {
        bytes > MAX_BYTES -> ShareFailure.TOO_LONG
        durationMs > MAX_DURATION_MS -> ShareFailure.TOO_LONG
        else -> null
    }
}

object SharedAudio {
    /** Recordings that came in through the share sheet are stored as `Shared_<time>_<n>.<ext>`; the prefix is the marker. */
    const val FILE_PREFIX = "Shared_"

    fun isSharedIn(fileName: String): Boolean = fileName.startsWith(FILE_PREFIX)

    fun fileName(timestampMs: Long, index: Int, extension: String) = "$FILE_PREFIX${timestampMs}_$index.$extension"

    /**
     * File extension for what was shared. WhatsApp voice notes are Ogg Opus (`.opus`, mime `audio/ogg` or `audio/opus`). The
     * container is stored as `.ogg` so the library that finds orphaned recordings knows the name; players sniff the content.
     */
    fun extensionFor(mime: String?, displayName: String?): String {
        val m = mime?.lowercase(Locale.ROOT).orEmpty()
        val name = displayName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        return when {
            "ogg" in m || "opus" in m || name == "opus" || name == "ogg" || name == "oga" -> "ogg"
            "mp4" in m || "m4a" in m || name == "m4a" || name == "mp4" -> "m4a"
            "mpeg" in m || "mp3" in m || name == "mp3" -> "mp3"
            "wav" in m || "wave" in m || name == "wav" -> "wav"
            "aac" in m || name == "aac" -> "aac"
            else -> "m4a"
        }
    }

    /** File extension for a file whose header says it is [container] ([AudioSniff] label); null to fall back to [extensionFor]. */
    fun extensionForContainer(container: String): String? = when (container) {
        "ogg" -> "ogg"
        "amr_nb", "amr_wb" -> "amr"
        "3gp" -> "3gp" // i18n-ok: file extension
        "wav" -> "wav"
        "mp3" -> "mp3"
        "flac" -> "flac"
        "webm" -> "webm"
        "aac_adts" -> "aac"
        "mp4" -> "m4a"
        else -> null
    }

    /** Closed label for the MIME type the sending app gave (never the raw value). */
    fun mimeClass(mime: String?): String {
        val m = mime?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim() ?: return "none"
        return when {
            m.isEmpty() -> "none"
            m == "application/ogg" -> "application_ogg"
            m == "application/octet-stream" -> "octet"
            m.startsWith("video/") -> "video"
            !m.startsWith("audio/") -> "other"
            "ogg" in m -> "audio_ogg"
            "opus" in m -> "audio_opus"
            "amr" in m -> "audio_amr"
            "3gp" in m -> "audio_3gpp"
            "mp4" in m || "m4a" in m -> "audio_mp4"
            "wav" in m || "wave" in m -> "audio_wav"
            "mpeg" in m || "mp3" in m -> "audio_mpeg"
            "aac" in m -> "audio_aac"
            "flac" in m -> "audio_flac"
            "webm" in m -> "audio_webm"
            else -> "audio_other"
        }
    }

    const val MAX_TITLE_LENGTH = 100

    /**
     * Recording title for an imported file: the display name without its extension, trimmed and capped at
     * [MAX_TITLE_LENGTH] characters. [fallback] (the date title) when the name is missing or blank.
     */
    fun titleFor(displayName: String?, fallback: String): String {
        val name = displayName?.trim().orEmpty()
        val dot = name.lastIndexOf('.')
        val base = (if (dot > 0) name.substring(0, dot) else name).trim().take(MAX_TITLE_LENGTH).trim()
        return base.ifEmpty { fallback }
    }

    /** Thrown by [copyCapped] when the source is bigger than the cap. */
    class TooLarge : IOException("source larger than limit")

    /** Copies [input] to [output], giving up once more than [maxBytes] have been read. Returns the bytes copied. */
    fun copyCapped(input: InputStream, output: OutputStream, maxBytes: Long, onChunk: () -> Unit = {}): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw TooLarge()
            output.write(buffer, 0, n)
            onChunk()
        }
        return total
    }

    /** True when an I/O error means the disk is full. Android reports it as an IOException with the errno text. */
    fun isNoSpace(e: Throwable): Boolean {
        var t: Throwable? = e
        while (t != null) {
            val m = t.message?.lowercase(Locale.ROOT).orEmpty()
            if ("enospc" in m || "no space left" in m) return true
            t = t.cause
        }
        return false
    }
}
