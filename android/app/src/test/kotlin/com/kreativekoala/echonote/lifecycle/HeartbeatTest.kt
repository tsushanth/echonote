package com.kreativekoala.echonote.lifecycle

import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatTest {
    private val state = LifecycleState(installId = "2f1c6d3e-9c1b-4c55-8a4e-0d2f6a1b7c90", sessions = 7, lastScreen = "recordings", lastError = "tx_run")
    private val facts = DeviceFacts("1.15.11", 60, 34, "Pixel 8", "NZ", "en", 20_800)

    @Test fun theHeartbeatCarriesExactlyTheDocumentedFieldsAndNothingElse() {
        val o = JSONObject(HeartbeatPayload.build(state, facts))
        assertEquals(HeartbeatPayload.KEYS, o.keys().asSequence().toSet())
        assertEquals("clearvoice", o.getString("app"))
        assertEquals("2f1c6d3e-9c1b-4c55-8a4e-0d2f6a1b7c90", o.getString("iid"))
        assertEquals("NZ", o.getString("country")); assertEquals("en", o.getString("lang"))
        assertEquals("2026-12-13", o.getString("installed_day"))
        assertEquals("recordings", o.getString("last_screen")); assertEquals("tx_run", o.getString("last_error"))
        assertEquals(7, o.getInt("sessions")); assertEquals(60, o.getInt("vc")); assertEquals(34, o.getInt("os"))
        assertTrue(HeartbeatPayload.build(state, facts).toByteArray().size < 400)
    }

    @Test fun optionalFieldsAreLeftOutWhenUnknownAndBadValuesAreDropped() {
        val o = JSONObject(HeartbeatPayload.build(LifecycleState(installId = "x"), facts.copy(country = "New Zealand", lang = "e", installedDay = null)))
        for (k in listOf("country", "lang", "installed_day", "last_screen", "last_error")) assertFalse(k, o.has(k))
    }

    private class FakePoster(var code: Int = 200, var throwIo: Boolean = false) : HttpPoster {
        val calls = ArrayList<Triple<String, Map<String, String>, String>>()
        override fun post(url: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Int): Int {
            calls += Triple(url, headers, String(body))
            if (throwIo) throw IOException("offline")
            return code
        }
    }

    @Test fun theSenderPostsToTheRightPathsWithTheKeyHeader() {
        val p = FakePoster()
        val s = LifecycleSender("https://x.supabase.co/functions/v1/lifecycle/", "key-12345678", p)
        assertEquals(SendOutcome.SENT, s.heartbeat("{}"))
        assertEquals(SendOutcome.SENT, s.signal("{}"))
        assertEquals("https://x.supabase.co/functions/v1/lifecycle/v1/heartbeat", p.calls[0].first)
        assertEquals("https://x.supabase.co/functions/v1/lifecycle/v1/signal", p.calls[1].first)
        assertEquals("key-12345678", p.calls[0].second["X-Report-Key"])
    }

    @Test fun anUnconfiguredSenderNeverTouchesTheNetwork() {
        val p = FakePoster()
        for (s in listOf(LifecycleSender("", "k-12345678", p), LifecycleSender("https://x.co/a", "", p), LifecycleSender("http://x.co/a", "k-12345678", p))) {
            assertFalse(s.configured)
            assertEquals(SendOutcome.REJECTED, s.heartbeat("{}")); assertEquals(SendOutcome.REJECTED, s.signal("{}"))
        }
        assertTrue(p.calls.isEmpty())
    }

    @Test fun failuresNeverThrowAndAreClassified() {
        val url = "https://x.co/a"
        assertEquals(SendOutcome.RETRY_LATER, LifecycleSender(url, "k", FakePoster(throwIo = true)).heartbeat("{}"))
        for (c in listOf(429, 500, 503)) assertEquals(SendOutcome.RETRY_LATER, LifecycleSender(url, "k", FakePoster(c)).signal("{}"))
        for (c in listOf(400, 403, 413)) assertEquals(SendOutcome.REJECTED, LifecycleSender(url, "k", FakePoster(c)).signal("{}"))
        val boom = HttpPoster { _, _, _, _ -> throw IllegalStateException("x") }
        assertEquals(SendOutcome.RETRY_LATER, LifecycleSender(url, "k", boom).heartbeat("{}"))
    }

    @Test fun deviceTagsAreTopLevelKeysAndNeverOverrideAgreedFields() {
        val t = mapOf("device_model" to "OnePlus OnePlus8Pro", "sdk_int" to 30, "installer" to null, "robot_suspect" to true, "prtest" to false, "model" to "evil")
        val o = org.json.JSONObject(HeartbeatPayload.build(state, facts.copy(tags = t)))
        org.junit.Assert.assertEquals("OnePlus OnePlus8Pro", o.getString("device_model"))
        org.junit.Assert.assertEquals(30, o.getInt("sdk_int"))
        org.junit.Assert.assertTrue(o.isNull("installer"))
        org.junit.Assert.assertTrue(o.getBoolean("robot_suspect"))
        org.junit.Assert.assertFalse(o.getString("model") == "evil")
        org.junit.Assert.assertTrue(HeartbeatPayload.build(state, facts.copy(tags = t)).toByteArray().size < 4096)
    }
}
