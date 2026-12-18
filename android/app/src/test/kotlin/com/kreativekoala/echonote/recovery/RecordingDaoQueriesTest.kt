package com.kreativekoala.echonote.recovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.sql.Connection

/**
 * Runs the real @Query strings of RecordingDao (read from the source file) against SQLite built from the exported v5 schema,
 * so "an in-progress row never shows in a list" is checked in SQL, not only in the fake DAO.
 */
class RecordingDaoQueriesTest {
    private val source = File("src/main/kotlin/com/kreativekoala/echonote/data/local/RecordingDao.kt").readText()

    private fun queryOf(fn: String): String {
        val m = Regex("@Query\\(\\s*((?:\"(?:[^\"\\\\]|\\\\.)*\"\\s*\\+?\\s*)+)\\)\\s*(?:suspend\\s+)?fun\\s+$fn\\(").find(source)
            ?: error("no @Query found for $fn")
        return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(m.groupValues[1]).joinToString("") { it.groupValues[1] }
    }

    private fun ids(conn: Connection, fn: String, vararg args: Any?): List<String> {
        val sql = queryOf(fn)
        val params = Regex(":(\\w+)").findAll(sql).count()
        assertEquals("$fn args", params, args.size)
        conn.prepareStatement(sql.replace(Regex(":\\w+"), "?")).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.executeQuery().use { rs -> return buildList { while (rs.next()) add(rs.getString("id")) } }
        }
    }

    private fun seeded(): Connection {
        val conn = RoomSchemaDb.open(5)
        fun row(id: String, state: String, extra: Map<String, Any?> = emptyMap()) =
            RoomSchemaDb.insertRecording(conn, mapOf("id" to id, "title" to "title $id", "fileUri" to "/f/$id.m4a", "state" to state, "dateCreated" to 100) + extra)
        row("done", "COMPLETE")
        row("fav", "COMPLETE", mapOf("isFavorite" to 1))
        row("rec", "RECOVERED")
        row("int", "INTERRUPTED")
        row("live", "IN_PROGRESS", mapOf("isFavorite" to 1))
        row("trash", "COMPLETE", mapOf("deletedAt" to 5))
        return conn
    }

    @Test fun everyListHidesInProgressRows_andKeepsRecoveredAndInterruptedOnes() {
        seeded().use { c ->
            assertEquals(setOf("done", "fav", "rec", "int"), ids(c, "getAllRecordings").toSet())
            assertEquals(setOf("done", "fav", "rec", "int"), ids(c, "getAllRecordingsOnce").toSet())
            assertEquals(listOf("fav"), ids(c, "getFavoriteRecordings"))
            assertEquals(setOf("done", "fav", "rec", "int"), ids(c, "searchRecordings", "title").toSet())
        }
    }

    @Test fun countActiveExcludesTrashedAndInProgressRows() {
        seeded().use { c ->
            val n = c.createStatement().use { s -> s.executeQuery(queryOf("countActive")).use { it.next(); it.getInt(1) } }
            assertEquals("done, fav, rec and int only", 4, n)
        }
    }

    @Test fun folderListHidesInProgressRows() {
        val c = seeded()
        c.use {
            it.createStatement().use { s -> s.executeUpdate("UPDATE recordings SET folderId='f1' WHERE id IN ('done','live')") }
            assertEquals(listOf("done"), ids(it, "getRecordingsByFolder", "f1"))
        }
    }

    @Test fun trashStillWorks() {
        seeded().use { assertEquals(listOf("trash"), ids(it, "getDeletedRecordings")) }
    }

    @Test fun getInProgressReturnsOnlyUnfinishedRows() {
        seeded().use { assertEquals(listOf("live"), ids(it, "getInProgress")) }
    }

    @Test fun allFileUrisIncludesEveryRowSoTheOrphanScanNeverDuplicates() {
        seeded().use { c ->
            val sql = queryOf("getAllFileUris")
            val uris = c.createStatement().use { s -> s.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }
            assertEquals(6, uris.size)
            assertTrue(uris.contains("/f/live.m4a") && uris.contains("/f/trash.m4a"))
        }
    }

    @Test fun discardingARecordingRemovesItsBookmarksThroughTheCascade() {
        seeded().use { c ->
            c.createStatement().use { s ->
                s.execute("PRAGMA foreign_keys=ON") // Room turns this on for every connection
                s.executeUpdate("INSERT INTO bookmarks (id, timestamp, note, dateCreated, recordingId) VALUES ('b1', 1000, '', 1, 'live'), ('b2', 2000, '', 1, 'done')")
            }
            c.prepareStatement(queryOf("deleteByIds").replace(":ids", "?")).use { ps -> ps.setString(1, "live"); ps.executeUpdate() }
            val left = c.createStatement().use { s -> s.executeQuery("SELECT id FROM bookmarks").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }
            assertEquals(listOf("b2"), left)
        }
    }

    @Test fun heartbeatUpdatesOnlyAnInProgressRow() {
        seeded().use { c ->
            val sql = queryOf("touchInProgress").replace(Regex(":\\w+"), "?")
            fun touch(id: String) = c.prepareStatement(sql).use { ps ->
                // parameter order in the query: duration, fileSize, now, id
                ps.setLong(1, 7_000); ps.setLong(2, 8_000); ps.setLong(3, 9_000); ps.setString(4, id); ps.executeUpdate()
            }
            assertEquals(1, touch("live"))
            assertEquals("a finished recording is never changed by a late heartbeat", 0, touch("done"))
            val d = c.createStatement().use { s -> s.executeQuery("SELECT duration FROM recordings WHERE id='live'").use { it.next(); it.getLong(1) } }
            assertEquals(7_000L, d)
        }
    }
}
