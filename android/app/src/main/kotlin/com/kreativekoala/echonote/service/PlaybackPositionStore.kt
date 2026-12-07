package com.kreativekoala.echonote.service

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Remembers where the user left off in each recording, so reopening it resumes there. */
@Singleton
class PlaybackPositionStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("playback_positions", Context.MODE_PRIVATE)

    fun get(recordingId: String): Long? = prefs.getLong(recordingId, -1L).takeIf { it > 0L }

    /** Stores [positionMs], or clears the entry when it is too close to the start or the end to be worth resuming. */
    fun save(recordingId: String, positionMs: Long, durationMs: Long) {
        val keep = positionToKeep(positionMs, durationMs)
        if (keep == null) clear(recordingId) else prefs.edit().putLong(recordingId, keep).apply()
    }

    fun clear(recordingId: String) = prefs.edit().remove(recordingId).apply()

    companion object {
        const val THRESHOLD_MS = 5_000L

        /** The position worth remembering, or null when the entry should be cleared. */
        fun positionToKeep(positionMs: Long, durationMs: Long): Long? = when {
            positionMs < THRESHOLD_MS -> null
            durationMs > 0L && positionMs >= durationMs - THRESHOLD_MS -> null
            else -> positionMs
        }
    }
}
