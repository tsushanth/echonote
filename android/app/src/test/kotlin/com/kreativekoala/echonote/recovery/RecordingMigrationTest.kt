package com.kreativekoala.echonote.recovery

import androidx.sqlite.db.SupportSQLiteDatabase
import com.kreativekoala.echonote.data.local.EchoNoteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.sql.Connection

/** Database 4 to 5 adds the `state` column. Runs the real Migration object against a SQLite built from Room's exported v4 schema. */
class RecordingMigrationTest {

    /** A SupportSQLiteDatabase that forwards execSQL to the JDBC connection; the migration uses nothing else. */
    private fun support(conn: Connection): SupportSQLiteDatabase =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, m, args ->
            if (m.name == "execSQL" && args != null && args.size == 1) { conn.createStatement().use { it.execute(args[0] as String) }; null }
            else throw UnsupportedOperationException("migration used ${m.name}")
        } as SupportSQLiteDatabase

    private fun migrate(conn: Connection) = EchoNoteDatabase.MIGRATION_4_5.migrate(support(conn))

    @Test fun migrationGoesFromVersion4To5() {
        assertEquals(4, EchoNoteDatabase.MIGRATION_4_5.startVersion)
        assertEquals(5, EchoNoteDatabase.MIGRATION_4_5.endVersion)
    }

    @Test fun existingRecordingsSurviveUntouchedAndBecomeComplete() {
        RoomSchemaDb.open(4).use { conn ->
            RoomSchemaDb.insertRecording(conn, mapOf("id" to "a", "title" to "Interview", "fileUri" to "/files/Recordings/a.m4a", "duration" to 61_000, "fileSize" to 123_456, "transcript" to "hello world", "isFavorite" to 1))
            RoomSchemaDb.insertRecording(conn, mapOf("id" to "b", "title" to "Trashed", "fileUri" to "/files/Recordings/b.m4a", "deletedAt" to 99))
            val before = dump(conn)

            migrate(conn)

            val after = dump(conn)
            assertEquals(2, after.size)
            for (id in listOf("a", "b")) {
                assertEquals("every pre-existing column of $id is unchanged", before.getValue(id), after.getValue(id) - "state")
                assertEquals("COMPLETE", after.getValue(id)["state"])
            }
            assertEquals("Interview", after.getValue("a")["title"])
            assertEquals(99, (after.getValue("b")["deletedAt"] as Number).toInt())
        }
    }

    @Test fun migratedTableHasTheSameColumnsAsAFreshVersion5Install() {
        fun shape(conn: Connection) = RoomSchemaDb.columns(conn, "recordings").map { Triple(it.name, it.type, it.notNull to it.pk) }.sortedBy { it.first }
        val migrated = RoomSchemaDb.open(4).use { migrate(it); shape(it) }
        val fresh = RoomSchemaDb.open(5).use { shape(it) }
        assertEquals(fresh, migrated)
        assertTrue(migrated.any { it.first == "state" })
    }

    @Test fun newRowsAfterMigrationCanBeInProgress() {
        RoomSchemaDb.open(4).use { conn ->
            migrate(conn)
            RoomSchemaDb.insertRecording(conn, mapOf("id" to "n", "title" to "x", "fileUri" to "/f", "state" to "IN_PROGRESS"))
            assertEquals("IN_PROGRESS", dump(conn).getValue("n")["state"])
        }
    }

    @Test fun migrationIsRegisteredWithTheDatabase() {
        val src = java.io.File("src/main/kotlin/com/kreativekoala/echonote/data/local/EchoNoteDatabase.kt").readText()
        assertTrue(src.contains("version = 5"))
        assertTrue(src.contains("exportSchema = true"))
        assertTrue(Regex("addMigrations\\([^)]*MIGRATION_4_5").containsMatchIn(src))
    }

    @Test fun exportedV5SchemaListsTheStateColumn() {
        val json = RoomSchemaDb.schemaFile(5).readText()
        assertTrue(json.contains("\"columnName\": \"state\""))
        assertTrue(json.contains("\"version\": 5"))
    }

    private fun dump(conn: Connection): Map<String, Map<String, Any?>> = conn.createStatement().use { st ->
        st.executeQuery("SELECT * FROM recordings").use { rs ->
            val md = rs.metaData
            buildMap {
                while (rs.next()) {
                    val row = (1..md.columnCount).associate { md.getColumnName(it) to rs.getObject(it) }
                    put(row.getValue("id") as String, row)
                }
            }
        }
    }
}
