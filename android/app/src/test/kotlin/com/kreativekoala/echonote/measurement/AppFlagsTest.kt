package com.kreativekoala.echonote.measurement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppFlagsTest {
    private class MapStore : KeyValueStore {
        val map = linkedMapOf<String, String>()
        override fun getString(key: String) = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private val key = "language_funnel"

    @Test fun onlyARealJsonTrueTurnsAFlagOn() {
        assertTrue(AppFlags.parse("""{"language_funnel": true}""", key))
        assertFalse(AppFlags.parse("""{"language_funnel": false}""", key))
        assertFalse(AppFlags.parse("""{"language_funnel": "true"}""", key))
        assertFalse(AppFlags.parse("""{"language_funnel": 1}""", key))
        assertFalse(AppFlags.parse("""{"other": true}""", key))
        assertFalse(AppFlags.parse("not json", key))
        assertFalse(AppFlags.parse("", key))
        assertFalse(AppFlags.parse(null, key))
        assertFalse(AppFlags.parse("[true]", key))
    }

    @Test fun nothingIsOnBeforeTheFirstFetchAndReadingTheCacheNeverFetches() {
        val store = MapStore(); var fetches = 0
        val flags = AppFlags(store, { fetches++; """{"language_funnel": true}""" }, { 1_000L }, listOf(key))
        assertFalse(flags.cached(key))
        assertEquals(0, fetches)
        assertTrue(store.map.isEmpty())
    }

    @Test fun aFetchStoresTheAnswerAndTheTimeAndIsNotRepeatedWithinTheTtl() {
        val store = MapStore(); var fetches = 0; var now = 1_700_000_000_000L
        val flags = AppFlags(store, { fetches++; """{"language_funnel": true}""" }, { now }, listOf(key))
        flags.refreshIfStale()
        assertTrue(flags.cached(key))
        assertEquals(1, fetches)
        now += AppFlags.TTL_MS - 1
        flags.refreshIfStale()
        assertEquals(1, fetches)
        now += 2
        flags.refreshIfStale()
        assertEquals(2, fetches)
        assertEquals(setOf("flag_language_funnel", "flag_at"), store.map.keys)
    }

    @Test fun aFailedFetchKeepsTheOldValueAndWaitsOutTheTtl() {
        val store = MapStore(); var body: String? = """{"language_funnel": true}"""; var fetches = 0; var now = 1_700_000_000_000L
        val flags = AppFlags(store, { fetches++; body }, { now }, listOf(key))
        flags.refreshIfStale()
        assertTrue(flags.cached(key))
        body = null; now += AppFlags.TTL_MS + 1
        flags.refreshIfStale()
        assertTrue("an offline phone must not flip the switch", flags.cached(key))
        flags.refreshIfStale()
        assertEquals("one attempt per TTL even when it fails", 2, fetches)
    }

    @Test fun aThrowingFetchIsSwallowedAndTheFlagStaysOff() {
        val store = MapStore()
        val flags = AppFlags(store, { error("network") }, { 5L }, listOf(key))
        flags.refreshIfStale()
        assertFalse(flags.cached(key))
    }

    @Test fun aGarbageBodyTurnsAnOnFlagOff() {
        val store = MapStore(); var body = """{"language_funnel": true}"""; var now = 1_700_000_000_000L
        val flags = AppFlags(store, { body }, { now }, listOf(key))
        flags.refreshIfStale(); assertTrue(flags.cached(key))
        body = "<html>moved</html>"; now += AppFlags.TTL_MS + 1
        flags.refreshIfStale()
        assertFalse(flags.cached(key))
    }
}
