package com.kreativekoala.echonote.measurement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The two switches decide whether the referrer is read at all; with either off the Play service is never created. */
class ReferrerFlagOffTest {
    private class MapStore : KeyValueStore {
        val map = linkedMapOf<String, String>()
        override fun getString(key: String) = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private fun flags(body: String): Pair<AppFlags, MapStore> {
        val store = MapStore()
        val f = AppFlags(store, { body }, { 1_800_000_000_000L }, listOf(LanguageFunnel.FLAG, InstallReferrerParser.FLAG))
        f.refreshIfStale()
        return f to store
    }

    @Test fun bothFlagsAreRequired() {
        assertFalse(LanguageFunnel.referrerWanted(flags("""{"language_funnel": true, "install_referrer_read": false}""").first))
        assertFalse(LanguageFunnel.referrerWanted(flags("""{"language_funnel": false, "install_referrer_read": true}""").first))
        assertFalse(LanguageFunnel.referrerWanted(flags("""{}""").first))
        assertFalse(LanguageFunnel.referrerWanted(flags("garbage").first))
        assertTrue(LanguageFunnel.referrerWanted(flags("""{"language_funnel": true, "install_referrer_read": true}""").first))
    }

    @Test fun theCachedFlagStoreHoldsNothingButFlags() {
        val (_, store) = flags("""{"language_funnel": true, "install_referrer_read": true}""")
        assertEquals(setOf("flag_language_funnel", "flag_install_referrer_read", "flag_at"), store.map.keys)
    }
}
