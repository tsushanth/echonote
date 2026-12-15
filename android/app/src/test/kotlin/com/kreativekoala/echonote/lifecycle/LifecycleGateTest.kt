package com.kreativekoala.echonote.lifecycle

import com.kreativekoala.echonote.measurement.AppFlags
import com.kreativekoala.echonote.measurement.KeyValueStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LifecycleGateTest {
    private val url = "https://example.supabase.co/functions/v1/lifecycle"
    private fun on(
        baseUrl: String = url, key: String = "k-12345678", debug: Boolean = false, testEnv: Boolean = false,
        remote: Boolean? = true, default: Boolean = false,
    ) = LifecycleGate.featureOn(baseUrl, key, debug, testEnv, remote, default)

    @Test fun theDefaultBuildIsInertWhateverTheRemoteSwitchSays() {
        assertFalse(on(baseUrl = "", key = ""))
        assertFalse(on(baseUrl = "", remote = true, default = true))
        assertFalse(on(key = "", remote = true, default = true))
        assertFalse(on(key = "   "))
    }

    @Test fun onlyHttpsAddressesCount() {
        assertNull(LifecycleGate.baseUrl("http://example.com/x"))
        assertNull(LifecycleGate.baseUrl("ftp://example.com"))
        assertNull(LifecycleGate.baseUrl("not a url"))
        assertNull(LifecycleGate.baseUrl(""))
        assertEquals("https://example.com/x", LifecycleGate.baseUrl(" https://example.com/x/ "))
        assertEquals("http://localhost:8080", LifecycleGate.baseUrl("http://localhost:8080"))
        assertFalse(on(baseUrl = "http://example.com/x"))
    }

    @Test fun theSwitchIsOffUnlessSomethingTurnsItOn() {
        assertFalse(on(remote = null, default = false))
        assertFalse(on(remote = false, default = false))
        assertTrue(on(remote = true))
        assertTrue(on(remote = null, default = true))
        assertFalse("a remote false is a kill switch even for a test build", on(remote = false, default = true, debug = true))
    }

    @Test fun debugBuildsAndTestLabsNeverJoinTheCohortByAccident() {
        assertFalse(on(debug = true, remote = true, default = false))
        assertTrue(on(debug = true, remote = null, default = true))
        assertFalse(on(testEnv = true, remote = true, default = true))
    }

    @Test fun theSwitchAndConsentBothHaveToHold() {
        assertTrue(LifecycleGate.active(true, true))
        assertFalse(LifecycleGate.active(true, false))
        assertFalse("switch off beats any consent", LifecycleGate.active(false, true))
    }

    @Test fun theStoredRemoteValueIsThreeStateAndMatchesWhatAppFlagsWrites() {
        assertEquals(true, LifecycleGate.remoteValue("1"))
        assertEquals(false, LifecycleGate.remoteValue("0"))
        assertNull(LifecycleGate.remoteValue(null))
        assertNull(LifecycleGate.remoteValue("true"))
        val map = HashMap<String, String>()
        val store = object : KeyValueStore {
            override fun getString(key: String) = map[key]
            override fun putString(key: String, value: String) { map[key] = value }
        }
        AppFlags(store, { """{"lifecycle_capture": true}""" }, { 1_700_000_000_000L }, listOf(LifecycleGate.FLAG)).refreshIfStale()
        assertEquals(true, LifecycleGate.remoteValue(store.getString(LifecycleGate.FLAG_PREF_KEY)))
    }

    @Test fun theCommittedSwitchIsARealBooleanAndTheBuildDefaultIsOff() {
        val flags = File("../app-flags.json").readText()
        // On since 2026-12-14 (docs/lifecycle-capture.md). Not pinned to true: setting it to false is the rollback and must stay a one-line change.
        assertTrue("app-flags.json must hold a real true or false", org.json.JSONObject(flags).get(LifecycleGate.FLAG) is Boolean)
        val gradle = File("build.gradle.kts").readText()
        assertTrue(gradle.contains("""providers.gradleProperty("lifecycleDefault").orNull == "true""""))
        assertTrue(gradle.contains("clearvoice.lifecycleUrl") && gradle.contains("clearvoice.lifecycleKey"))
    }

    // ---- consent store -----------------------------------------------------------------------------------------------------

    private class MapStore : KeyValueStore {
        val map = HashMap<String, String>()
        override fun getString(key: String) = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    @Test fun consentStartsUnsetAndRemembersTheAnswerAndTheNotice() {
        val s = MapStore(); val c = LifecycleConsent(s)
        assertEquals(ConsentChoice.UNSET, c.choice()); assertFalse(c.noticeSeen())
        c.markNoticeSeen(); assertTrue(c.noticeSeen()); assertEquals(ConsentChoice.UNSET, c.choice())
        c.grant(); assertEquals(ConsentChoice.GRANTED, c.choice()); assertTrue(c.noticeSeen())
        c.decline(); assertEquals(ConsentChoice.DECLINED, c.choice())
    }

    @Test fun anAnswerGivenUnderOlderWordingCountsAsUnanswered() {
        val s = MapStore()
        s.putString("consent_choice", "granted"); s.putString("notice_seen", "1"); s.putString("consent_version", (LifecycleConsent.VERSION - 1).toString())
        val c = LifecycleConsent(s)
        assertEquals(ConsentChoice.UNSET, c.choice()); assertFalse(c.noticeSeen())
        c.markNoticeSeen()
        assertEquals("the old choice does not come back", ConsentChoice.UNSET, c.choice())
        s.map.remove("consent_version")
        assertEquals(ConsentChoice.UNSET, LifecycleConsent(s).choice())
    }
}
