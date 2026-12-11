package com.kreativekoala.echonote.util

sealed class ExportFormat {
    object TXT : ExportFormat()
    object SRT : ExportFormat()
    object VTT : ExportFormat()
}

internal const val EXPORT_NAME_MAX_LENGTH = 60
private val illegalFileNameChars = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

/**
 * File name for an exported transcript, built from the recording title. Characters that are
 * illegal in file names become "_", the result is trimmed and capped, and a title with no
 * letters or digits falls back to "transcript".
 */
fun exportFileName(title: String, ext: String): String {
    var base = title.replace(illegalFileNameChars, "_").trim().trimStart('.')
    if (base.length > EXPORT_NAME_MAX_LENGTH) {
        base = base.take(EXPORT_NAME_MAX_LENGTH)
        // Don't leave half of a surrogate pair (emoji, some scripts) at the end.
        if (base.last().isHighSurrogate()) base = base.dropLast(1)
        base = base.trimEnd()
    }
    base = base.trimEnd('.', ' ')
    if (base.none { it.isLetterOrDigit() }) base = "transcript"
    return "$base.$ext"
}
