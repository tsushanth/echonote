package com.kreativekoala.echonote.di

import android.content.Context
import com.kreativekoala.echonote.data.local.EchoNoteDatabase
import com.kreativekoala.echonote.data.local.BookmarkDao
import com.kreativekoala.echonote.data.local.RecordingDao
import com.kreativekoala.echonote.data.local.RecordingFolderDao
import com.kreativekoala.echonote.recovery.AudioProbe
import com.kreativekoala.echonote.recovery.MediaAudioProbe
import com.kreativekoala.echonote.recovery.RecordingJournal
import com.kreativekoala.echonote.recovery.RecordingRecovery
import com.kreativekoala.echonote.ui.widget.WidgetRefresher
import com.kreativekoala.echonote.util.DateFormatting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): EchoNoteDatabase {
        return EchoNoteDatabase.create(context)
    }

    @Provides
    fun provideRecordingDao(database: EchoNoteDatabase): RecordingDao {
        return database.recordingDao()
    }

    @Provides
    fun provideRecordingFolderDao(database: EchoNoteDatabase): RecordingFolderDao {
        return database.recordingFolderDao()
    }

    @Provides
    fun provideBookmarkDao(database: EchoNoteDatabase): BookmarkDao {
        return database.bookmarkDao()
    }

    @Provides
    @Singleton
    fun provideAudioProbe(): AudioProbe = MediaAudioProbe()

    @Provides
    @Singleton
    fun provideRecordingRecovery(dao: RecordingDao, probe: AudioProbe): RecordingRecovery =
        RecordingRecovery(dao, probe, titleFor = { DateFormatting.formatDateTime(it) })

    /** One journal for the whole process, on its own scope, so a screen being closed never cancels a database write. */
    @Provides
    @Singleton
    fun provideRecordingJournal(
        @ApplicationContext context: Context,
        dao: RecordingDao,
        recovery: RecordingRecovery
    ): RecordingJournal =
        RecordingJournal(
            dao, CoroutineScope(SupervisorJob() + Dispatchers.IO), recovery,
            onListChanged = { WidgetRefresher.refresh(context) }
        )
}
