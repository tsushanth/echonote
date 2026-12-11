package com.kreativekoala.echonote.measurement

import com.kreativekoala.echonote.data.model.TranscriptionLanguage
import com.kreativekoala.echonote.modeldl.ModelDownloadException
import java.util.Locale

/**
 * Closed value sets for the language funnel. Every value that can reach an analytics parameter comes out of one of the
 * functions here and is one of a short fixed list: no free text, no names, no paths, no ids.
 */
object FunnelLabels {
    /** The user-interface languages the app ships (res/xml/locales_config.xml), reduced to the language part. Keep in step; a test compares. */
    val UI_LANGUAGES = setOf(
        "en", "es", "fr", "de", "ja", "zh", "ko", "pt", "it", "hi", "ar", "id", "ms", "nl", "pl", "ru", "th", "fil", "tr", "vi",
        "cs", "el", "fi", "hu", "ro", "sv", "uk", "af", "am", "az", "be", "bg", "bn", "bs", "ca", "da", "et", "eu", "fa", "gl",
        "gu", "he", "hr", "hy", "is", "ka", "kk", "km", "kn", "ky", "lo", "lt", "lv", "mk", "ml", "mn", "mr", "my", "nb", "ne",
        "pa", "si", "sk", "sl", "sq", "sr", "sw", "ta", "te", "ur", "uz", "zu"
    )

    /** The app's language as one of [UI_LANGUAGES] or "other". Java still reports Indonesian as "in", Filipino as "tl" and Hebrew as "iw". */
    fun uiLanguage(locale: Locale): String = uiLanguage(locale.language)

    /** [languageCode] is what `Locale.getLanguage()` returned; Android still gives "in" for Indonesian (newer JVMs give "id"). */
    fun uiLanguage(languageCode: String): String {
        val code = when (val raw = languageCode.lowercase()) {
            "in" -> "id"
            "tl" -> "fil"
            "iw" -> "he" // Android still reports Hebrew as "iw"
            else -> raw
        }
        return if (code in UI_LANGUAGES) code else "other"
    }

    /** The transcription language as a short lower-case enum name (about 40 values), never display text. */
    fun transcriptionLanguage(language: TranscriptionLanguage): String = language.name.lowercase()

    /** Model download size: what is fetched in this run, bucketed. */
    fun sizeBucket(bytes: Long): String {
        val mb = bytes / (1024 * 1024)
        return when {
            mb < 50 -> "lt_50mb"
            mb < 150 -> "50_150mb" // i18n-ok
            mb < 300 -> "150_300mb" // i18n-ok
            else -> "gt_300mb"
        }
    }

    /** Free storage on the phone when the download began, bucketed. */
    fun freeSpaceBucket(bytes: Long): String {
        val mb = bytes / (1024 * 1024)
        return when {
            bytes <= 0 -> "unknown"
            mb < 500 -> "lt_500mb"
            mb < 1024 -> "500mb_1gb" // i18n-ok
            mb < 2048 -> "1_2gb" // i18n-ok
            mb < 5120 -> "2_5gb" // i18n-ok
            else -> "gt_5gb"
        }
    }

    /** The fixed failure code of a download (the 14 values of DownloadErrorCode in lower case), or "exception" for anything else. */
    fun downloadFailure(t: Throwable): String = when (t) {
        is ModelDownloadException -> t.code.name.lowercase()
        else -> "exception"
    }
}

/** What a model download tells the funnel: nothing but closed labels. */
data class ModelDownloadInfo(val language: String, val engine: String, val size: String, val free: String)

/**
 * The one switch for everything the language funnel adds. [Off] is what runs when the build has no flag address, when the
 * flag file says false, in tests and in previews: every method of the tracker then behaves exactly as it did before.
 */
interface FunnelGate {
    /** True only while the remote flag `language_funnel` is on. Cheap and never blocks. */
    fun on(): Boolean

    /** The app language as a [FunnelLabels.uiLanguage] value. Only asked while [on]. */
    fun uiLanguage(): String

    /** The chosen transcription language ([FunnelLabels.transcriptionLanguage]) or null when not known yet. Only asked while [on]. */
    fun transcriptionLanguage(): String?

    object Off : FunnelGate {
        override fun on() = false
        override fun uiLanguage() = "other"
        override fun transcriptionLanguage(): String? = null
    }
}
