package com.kreativekoala.echonote.lifecycle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsentPolicyTest {
    private val outside = false
    private val inside = true

    // ---- the region gate ---------------------------------------------------------------------------------------------------

    @Test fun euEeaUkAndSwitzerlandAreRestricted() {
        for (c in listOf("DE", "FR", "IE", "ES", "SE", "NO", "IS", "LI", "GB", "CH")) assertTrue(c, RegionGate.restricted(listOf(c)))
        assertEquals("every EU member state is listed", 27, RegionGate.RESTRICTED.intersect(
            "AT BE BG HR CY CZ DK EE FI FR DE GR HU IE IT LV LT LU MT NL PL PT RO SK SI ES SE".split(" ").toSet()).size)
    }

    @Test fun otherCountriesAreNotRestricted() {
        for (c in listOf("US", "NZ", "AU", "CA", "IN", "JP", "BR", "TR")) assertFalse(c, RegionGate.restricted(listOf(c)))
    }

    @Test fun unknownFailsClosed() {
        assertTrue(RegionGate.restricted(emptyList()))
        assertTrue(RegionGate.restricted(listOf(null, null, null)))
        assertTrue(RegionGate.restricted(listOf("", " ", "USA", "1", "u")))
    }

    @Test fun anySignalInsideWinsAndCaseAndSpacesDoNotMatter() {
        assertTrue("US phone with a German SIM", RegionGate.restricted(listOf("US", "de", null)))
        assertTrue(RegionGate.restricted(listOf("US", null, " fr ")))
        assertFalse(RegionGate.restricted(listOf("us", "nz", "")))
        assertFalse("one usable signal outside is enough", RegionGate.restricted(listOf("NZ", null, null)))
    }

    // ---- both paths --------------------------------------------------------------------------------------------------------

    @Test fun outsideTheRestrictedCountriesItIsOnByDefaultOnceTheNoticeWasShown() {
        assertFalse("before the notice was shown nothing is sent", ConsentPolicy.effective(ConsentChoice.UNSET, false, outside))
        assertTrue(ConsentPolicy.effective(ConsentChoice.UNSET, true, outside))
        assertTrue(ConsentPolicy.switchOn(ConsentChoice.UNSET, outside))
        assertEquals(NoticeKind.INFO, ConsentPolicy.notice(true, ConsentChoice.UNSET, false, outside))
        assertEquals("shown once", NoticeKind.NONE, ConsentPolicy.notice(true, ConsentChoice.UNSET, true, outside))
    }

    @Test fun turningItOffAlwaysWinsAndStopsEverything() {
        for (r in listOf(outside, inside)) for (seen in listOf(false, true)) {
            assertFalse(ConsentPolicy.effective(ConsentChoice.DECLINED, seen, r))
            assertFalse(ConsentPolicy.switchOn(ConsentChoice.DECLINED, r))
            assertEquals(NoticeKind.NONE, ConsentPolicy.notice(true, ConsentChoice.DECLINED, seen, r))
        }
    }

    @Test fun insideTheRestrictedCountriesNothingRunsUntilAllow() {
        for (seen in listOf(false, true)) {
            assertFalse("no choice yet", ConsentPolicy.effective(ConsentChoice.UNSET, seen, inside))
            assertEquals("Allow / Not now until answered", NoticeKind.ASK, ConsentPolicy.notice(true, ConsentChoice.UNSET, seen, inside))
        }
        assertFalse(ConsentPolicy.switchOn(ConsentChoice.UNSET, inside))
        assertTrue(ConsentPolicy.effective(ConsentChoice.GRANTED, true, inside))
        assertTrue(ConsentPolicy.switchOn(ConsentChoice.GRANTED, inside))
        assertEquals(NoticeKind.NONE, ConsentPolicy.notice(true, ConsentChoice.GRANTED, true, inside))
    }

    @Test fun allowAlwaysCountsEvenOutside() {
        assertTrue(ConsentPolicy.effective(ConsentChoice.GRANTED, false, outside))
    }

    // ---- inert while the flag is off -----------------------------------------------------------------------------------------

    @Test fun withTheSwitchOffNoNoticeAndNothingActiveWhateverTheChoice() {
        for (choice in ConsentChoice.entries) for (seen in listOf(false, true)) for (r in listOf(outside, inside)) {
            assertEquals("$choice $seen $r", NoticeKind.NONE, ConsentPolicy.notice(false, choice, seen, r))
            val featureOff = LifecycleGate.featureOn("https://x.co/a", "k-12345678", false, false, remote = false, buildDefault = false)
            assertFalse(featureOff)
            assertFalse("$choice $seen $r", LifecycleGate.active(featureOff, ConsentPolicy.effective(choice, seen, r)))
        }
    }

    @Test fun theDefaultBuildIsInertEvenWithDefaultOnConsent() {
        val blank = LifecycleGate.featureOn("", "", false, false, remote = true, buildDefault = true)
        assertFalse(blank)
        assertFalse(LifecycleGate.active(blank, ConsentPolicy.effective(ConsentChoice.UNSET, true, outside)))
        assertEquals(NoticeKind.NONE, ConsentPolicy.notice(blank, ConsentChoice.UNSET, false, inside))
    }
}
