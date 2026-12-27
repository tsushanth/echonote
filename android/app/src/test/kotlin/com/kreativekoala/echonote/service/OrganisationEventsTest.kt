package com.kreativekoala.echonote.service

import org.junit.Assert.assertEquals
import org.junit.Test

/** Feature events added 2026-12-26: folders, favourites, transcript editor, recycle bin. Closed labels only. */
class OrganisationEventsTest {
    private class Sink : FunnelSink {
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        override fun log(name: String, params: Map<String, String>) { events += name to params }
    }
    private class Once : OnceStore {
        private val seen = mutableSetOf<String>()
        override fun firstTime(key: String) = seen.add(key)
    }

    @Test fun eventsCarryOnlyClosedLabels() {
        val s = Sink(); val t = FunnelTracker(s, Once())
        t.folderCreated(0)
        t.folderCreated(7)
        t.favoriteToggled(true, "list")
        t.favoriteToggled(false, "favorites")
        t.favoriteToggled(true, "My secret folder name")
        t.editorOpened("paragraph")
        t.editorOpened("Hello this is transcript text")
        t.recycleRestore()
        assertEquals(
            listOf(
                "folder_created" to mapOf("folders" to "0"),
                "folder_created" to mapOf("folders" to "6_20"),
                "favorite_toggled" to mapOf("on" to "1", "source" to "list"),
                "favorite_toggled" to mapOf("on" to "0", "source" to "favorites"),
                "favorite_toggled" to mapOf("on" to "1", "source" to "other"),
                "editor_opened" to mapOf("kind" to "paragraph"),
                "editor_opened" to mapOf("kind" to "other"),
                "recycle_restore" to emptyMap(),
            ),
            s.events
        )
    }

    @Test fun editorOutcomesCarryOnlyClosedLabels() {
        val s = Sink(); val t = FunnelTracker(s, Once())
        t.editorSaved("plain")
        t.editorSaveFailed("paragraph", "write")
        t.editorSaveFailed("paragraph", "SQLiteFullException: database or disk is full")
        assertEquals(
            listOf(
                "editor_saved" to mapOf("kind" to "plain"),
                "editor_save_fail" to mapOf("kind" to "paragraph", "reason" to "write"),
                "editor_save_fail" to mapOf("kind" to "paragraph", "reason" to "other"),
            ),
            s.events
        )
    }
}
