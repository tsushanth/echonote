package com.kreativekoala.echonote.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.kreativekoala.echonote.data.model.Bookmark
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.RecordingFolder

@Database(
    entities = [Recording::class, RecordingFolder::class, Bookmark::class],
    version = 5,
    exportSchema = true
)
abstract class EchoNoteDatabase : RoomDatabase() {

    abstract fun recordingDao(): RecordingDao
    abstract fun recordingFolderDao(): RecordingFolderDao
    abstract fun bookmarkDao(): BookmarkDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE recordings ADD COLUMN deletedAt INTEGER")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE recordings ADD COLUMN transcriptSegmentsJson TEXT")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE recordings ADD COLUMN contributionLanguage TEXT")
                database.execSQL("ALTER TABLE recordings ADD COLUMN contributedAt INTEGER")
                database.execSQL("ALTER TABLE recordings ADD COLUMN pendingContribution INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Rows are written when recording starts, so each one says whether it is finished. Every existing row was saved at
         * the end of a recording, hence COMPLETE. No data is rewritten or removed.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE recordings ADD COLUMN state TEXT NOT NULL DEFAULT 'COMPLETE'")
            }
        }

        fun create(context: Context): EchoNoteDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                EchoNoteDatabase::class.java,
                "echonote.db"
            )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .build()
        }
    }
}
