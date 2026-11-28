package com.myappvpn.service

import com.myappvpn.service.InvalidUidFallback.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerCheckPolicyTest {

    private val invalid = OwnerCheckPolicy.INVALID_UID
    private val appUid = 10_123

    @Test
    fun ownerCheck_offOnAndroid10AndBelow_onFromAndroid11() {
        assertFalse(OwnerCheckPolicy.isOwnerCheckEnabled(28))
        assertFalse(OwnerCheckPolicy.isOwnerCheckEnabled(29))
        assertTrue(OwnerCheckPolicy.isOwnerCheckEnabled(30))
        assertTrue(OwnerCheckPolicy.isOwnerCheckEnabled(35))
    }

    @Test
    fun shouldDegrade_needsCountAndRatio() {
        assertFalse(InvalidUidFallback.shouldDegrade(lookups = 19, invalid = 19))
        assertTrue(InvalidUidFallback.shouldDegrade(lookups = 20, invalid = 20))
        assertTrue(InvalidUidFallback.shouldDegrade(lookups = 25, invalid = 20))   // exactly 80 %
        assertFalse(InvalidUidFallback.shouldDegrade(lookups = 26, invalid = 20))  // < 80 %
    }

    @Test
    fun invalidUid_deniedUntilThreshold_thenAllowedOnceDegraded() {
        val f = InvalidUidFallback()
        var degradeCalls = 0
        repeat(19) {
            assertTrue(f.decide(invalid) { _, _ -> degradeCalls++ } is Verdict.Deny)
        }
        assertFalse(f.degraded)
        // 20th INVALID_UID trips the rule and is itself allowed.
        assertEquals(Verdict.Allow(invalid), f.decide(invalid) { _, _ -> degradeCalls++ })
        assertTrue(f.degraded)
        repeat(50) { assertEquals(Verdict.Allow(invalid), f.decide(invalid) { _, _ -> degradeCalls++ }) }
        assertEquals("onDegrade fires exactly once", 1, degradeCalls)
        assertEquals(51L, f.invalidAllowed)
        assertEquals(Verdict.Allow(appUid), f.decide(appUid))
    }

    @Test
    fun workingLookup_withFewLeaks_neverDegrades() {
        val f = InvalidUidFallback()
        // Mostly valid owners, one leaking socket in five: 20 % < 80 %.
        repeat(1000) { i -> f.decide(if (i % 5 == 0) invalid else appUid) }
        assertFalse(f.degraded)
        assertTrue(f.decide(invalid) is Verdict.Deny)
    }

    @Test
    fun invalidFlood_afterWindow_doesNotDegrade() {
        val f = InvalidUidFallback()
        repeat(OwnerCheckPolicy.DEGRADE_WINDOW) { f.decide(appUid) }
        repeat(500) { assertTrue(f.decide(invalid) is Verdict.Deny) }
        assertFalse(f.degraded)
    }

    @Test
    fun includeListDenials_countAsWorkingLookups_andStayDeniedWhenDegraded() {
        val included = 10_001
        val other = 10_002
        val f = InvalidUidFallback(allowedAppIds = setOf(included))
        // Many include-list denials: the lookup works → no degrade.
        repeat(100) { assertTrue(f.decide(other) is Verdict.Deny) }
        repeat(30) { f.decide(invalid) }
        assertFalse(f.degraded)

        val g = InvalidUidFallback(allowedAppIds = setOf(included))
        repeat(20) { g.decide(invalid) }
        assertTrue(g.degraded)
        assertEquals(Verdict.Deny("uid=$other not in the include list"), g.decide(other))
        // Secondary user (uid = 10 * 100000 + appId) of an included app is still allowed.
        assertEquals(Verdict.Allow(1_000_000 + included), g.decide(1_000_000 + included))
    }

    @Test
    fun mixedEarlySession_degradesOnlyWhenInvalidDominates() {
        val f = InvalidUidFallback()
        repeat(3) { f.decide(appUid) }           // e.g. UDP lookups that work
        repeat(19) { f.decide(invalid) }         // 19/22: count not reached
        assertFalse(f.degraded)
        f.decide(invalid)                        // 20/23 = 87 %
        assertTrue(f.degraded)
    }
}
