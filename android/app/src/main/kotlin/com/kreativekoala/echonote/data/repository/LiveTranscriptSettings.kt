package com.kreativekoala.echonote.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.liveDataStore by preferencesDataStore(name = "live_transcript")

/** The "Live transcript while recording" switch. Its own small store, so it can't collide with SettingsRepository. */
@Singleton
class LiveTranscriptSettings @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val key = booleanPreferencesKey("enabled")

    /** OFF until [seedDefault] has written a value (or the person flips the switch). A read error counts as OFF. */
    val enabled: Flow<Boolean> = context.liveDataStore.data
        .map { it[key] ?: false }
        .catch { emit(false) }

    suspend fun setEnabled(value: Boolean) {
        context.liveDataStore.edit { it[key] = value }
    }

    /**
     * Activation push 1.15.30 (79): live words are ON for people who install this version or later, so the first recording
     * shows words at once; everyone who installed earlier keeps what they had (OFF unless they switched it on).
     * Writes once, only while no value is stored; a fresh install is one whose first install time equals its last update time.
     */
    suspend fun seedDefault() {
        try {
            val fresh = isFreshInstall(context)
            context.liveDataStore.edit { if (it[key] == null) it[key] = fresh }
        } catch (_: Throwable) {}
    }

    companion object {
        fun isFreshInstall(context: Context): Boolean = try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.firstInstallTime == info.lastUpdateTime
        } catch (_: Throwable) { false }
    }
}
