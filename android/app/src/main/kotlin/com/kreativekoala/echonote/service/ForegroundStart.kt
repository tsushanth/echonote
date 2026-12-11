package com.kreativekoala.echonote.service

/**
 * Starting a foreground service can be refused by the system: a SecurityException from startForeground when the
 * foreground-service type check fails (seen in production for the microphone type on Android 16), or
 * ForegroundServiceStartNotAllowedException (an IllegalStateException) when the app is not allowed to start one.
 * The foreground service only keeps a recording alive while the screen is off. The recorder itself already runs, so a
 * refusal must not take the whole app down with it. This runs [block] and says whether it was allowed.
 */
object ForegroundStart {
    fun attempt(onRefused: (Exception) -> Unit = {}, block: () -> Unit): Boolean =
        try {
            block()
            true
        } catch (e: SecurityException) {
            onRefused(e)
            false
        } catch (e: IllegalStateException) {
            onRefused(e)
            false
        }
}
