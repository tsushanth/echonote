package com.kreativekoala.echonote.feedback

import org.junit.Assert.assertEquals
import org.junit.Test

class FeatureEventsTest {
    private class MapStore : FeatureEvents.Store {
        val m = HashMap<String, String>()
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String) { m[key] = value }
    }

    @Test fun sendsOncePerDayWithThePrefixAndOnlyKnownNames() {
        val sent = mutableListOf<String>(); var day = "2026-12-26"
        val t = FeatureEvents.Tracker(MapStore(), FeatureEvents.Steps.ALL, { day }) { sent += it; true }
        t.step("editor_save_fail_write"); t.step("editor_save_fail_write"); t.step("some transcript text")
        day = "2026-12-27"; t.step("editor_save_fail_write")
        assertEquals(listOf("step.editor_save_fail_write", "step.editor_save_fail_write"), sent)
    }

    @Test fun aFailedSendIsRetriedTheSameDayOnly() {
        val sent = mutableListOf<String>(); var ok = false; var day = "2026-12-26"
        val store = MapStore()
        val t = FeatureEvents.Tracker(store, FeatureEvents.Steps.ALL, { day }) { sent += it; ok }
        t.step("editor_saved"); ok = true; t.flush()
        assertEquals(2, sent.size)
        ok = false; day = "2026-12-27"; t.step("editor_saved"); day = "2026-12-28"; ok = true; t.flush()
        assertEquals(3, sent.size)
    }
}
