package com.kreativekoala.echonote.measurement

/** Only installs this young join a measurement cohort: an older install that merely updated into a build with the flag on would mix into "new installs". */
object InstallAge {
    const val MAX_AGE_MS = 7 * 24 * 3600 * 1000L
    fun eligible(installTimeMs: Long, nowMs: Long): Boolean = nowMs - installTimeMs in 0..MAX_AGE_MS
}
