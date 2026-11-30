package com.kreativekoala.echonote.measurement

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallReferrerTest {
    private val fixture: JSONObject = JSONObject(
        requireNotNull(javaClass.classLoader!!.getResourceAsStream("install-referrer-labels.json")) { "fixture missing" }
            .bufferedReader().use { it.readText() }
    )

    private fun strings(a: JSONArray) = (0 until a.length()).map { a.getString(it) }

    @Test fun labelAndCampaignSetsEqualTheFixture() {
        assertEquals(strings(fixture.getJSONArray("labels")).toSet(), InstallReferrerParser.LABELS)
        assertEquals(strings(fixture.getJSONArray("campaigns")).toSet(), InstallReferrerParser.CAMPAIGNS)
    }

    @Test fun everyFixtureCaseGetsItsLabelAndCampaign() {
        val cases = fixture.getJSONArray("cases")
        assertTrue(cases.length() >= 20)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val raw = if (c.isNull("referrer")) null else c.getString("referrer")
            assertEquals(c.getString("name"), c.getString("label"), InstallReferrerParser.sourceOf(raw))
            assertEquals(c.getString("name"), c.getString("campaign"), InstallReferrerParser.campaignOf(raw))
        }
    }

    @Test fun everyLabelAndEveryCampaignHasAtLeastOneCase() {
        val cases = fixture.getJSONArray("cases")
        val labels = (0 until cases.length()).map { cases.getJSONObject(it).getString("label") }.toSet()
        val campaigns = (0 until cases.length()).map { cases.getJSONObject(it).getString("campaign") }.toSet()
        assertEquals(InstallReferrerParser.LABELS, labels)
        assertEquals(InstallReferrerParser.CAMPAIGNS, campaigns)
    }

    @Test fun outputsAreAlwaysFromTheClosedSetsWhateverTheInput() {
        val hostile = listOf(
            "utm_campaign=" + "x".repeat(5000), "utm_campaign=%", "%%%%", "=", "&&&&", "utm_source=", "utm_campaign=exp100_c%00",
            "utm_campaign=\u0000", "utm_source=web&utm_source=share", "gclid", "gclid=", "a=b=c=d", "\n\n", "utm_campaign=my name is Maria Lopez",
            "utm_campaign=maria@example.com", "utm_content=3f2c9a54-1111-4222-8333-444455556666&utm_campaign=whatsapp-group-lagos"
        )
        for (raw in hostile) {
            assertTrue(raw.take(30), InstallReferrerParser.sourceOf(raw) in InstallReferrerParser.LABELS)
            assertTrue(raw.take(30), InstallReferrerParser.campaignOf(raw) in InstallReferrerParser.CAMPAIGNS)
        }
    }

    @Test fun anOwnCampaignIsOnlyAnExactMatch() {
        assertEquals("exp100_c", InstallReferrerParser.campaignOf("utm_campaign=exp100_c"))
        assertEquals("other", InstallReferrerParser.campaignOf("utm_campaign=exp100_c2"))
        assertEquals("other", InstallReferrerParser.campaignOf("utm_campaign=exp100"))
        assertEquals("none", InstallReferrerParser.campaignOf("utm_source=web"))
    }

    // ---- ReferrerCollector ----

    private class MapStore : KeyValueStore {
        val map = linkedMapOf<String, String>()
        override fun getString(key: String) = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }
    private class FakeSource(val answer: ReferrerAnswer?) : ReferrerSource {
        var reads = 0
        override fun read(onAnswer: (ReferrerAnswer) -> Unit) { reads++; answer?.let(onAnswer) }
    }

    private val now = 1_800_000_000_000L
    private val day = 24 * 3600 * 1000L

    @Test fun aNewInstallReadsOnceStoresOnlyTheLabelsAndReports() {
        val store = MapStore(); val reports = mutableListOf<Pair<String, String>>()
        val source = FakeSource(ReferrerAnswer(true, "gclid=SECRET-CLICK-ID&utm_source=google&utm_medium=cpc&utm_campaign=exp100_c"))
        val c = ReferrerCollector(store, { source }) { s, m -> reports += s to m }
        c.run(installTimeMs = now - day, nowMs = now)
        c.run(installTimeMs = now - day, nowMs = now + 1000)
        assertEquals(1, source.reads)
        assertEquals(listOf("ads" to "exp100_c"), reports)
        assertEquals(mapOf("referrer_cmp" to "exp100_c", "referrer_src" to "ads"), store.map)
        assertFalse("the click id must not be stored", store.map.values.any { it.contains("SECRET") })
    }

    @Test fun anOldInstallIsNeverRead() {
        val store = MapStore(); var created = 0
        val c = ReferrerCollector(store, { created++; FakeSource(ReferrerAnswer(true, "utm_source=google-play&utm_medium=organic")) }) { _, _ -> error("no report") }
        c.run(installTimeMs = now - 8 * day, nowMs = now)
        c.run(installTimeMs = now + day, nowMs = now) // an install time in the future is not trusted either
        assertEquals("the Play service must not even be created", 0, created)
        assertTrue(store.map.isEmpty())
    }

    @Test fun aFailedReadStoresNothingSoItIsTriedAgainNextLaunch() {
        val store = MapStore(); val reports = mutableListOf<String>()
        ReferrerCollector(store, { FakeSource(ReferrerAnswer(false, null)) }) { s, _ -> reports += s }.run(now - day, now)
        assertTrue(store.map.isEmpty()); assertTrue(reports.isEmpty())
        val source = FakeSource(ReferrerAnswer(true, null)) // Play answered, but with no referrer at all
        ReferrerCollector(store, { source }) { s, _ -> reports += s }.run(now - day, now)
        assertEquals(listOf("none"), reports)
        assertEquals("none", store.map["referrer_src"])
    }

    @Test fun aSourceThatNeverAnswersLeavesNoTrace() {
        val store = MapStore()
        ReferrerCollector(store, { FakeSource(null) }) { _, _ -> error("no report") }.run(now - day, now)
        assertNull(store.map["referrer_src"])
        assertNotNull(store)
    }
}
