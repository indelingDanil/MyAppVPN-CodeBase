package com.myappvpn.data.repository

import com.myappvpn.data.model.EmptySubscriptionReason.Kind
import com.myappvpn.data.model.ServerProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubscriptionContributionTest {

    private fun s(id: String, country: String = "Germany") =
        ServerProfile(id = id, name = id, flag = "", country = country, address = "203.0.113.1", port = 443, vlessUri = "vless://$id")

    private val keep: (ServerProfile) -> Boolean = { it.country != "Ukraine" }

    @Test fun countsAfterCountryFilterAndDedupe() {
        val r = SubscriptionContribution.statuses(
            perSource = listOf(
                listOf(s("a"), s("b")),                                       // built-in
                listOf(s("c"), s("c"), s("d", "Ukraine"), s("e")),           // custom: c twice, d filtered
            ),
            customIds = listOf(null, "sub1"),
            keep = keep,
        )
        val st = r.getValue("sub1")
        assertEquals(2, st.servers)            // c, e — not 4
        assertEquals(0, st.alreadyListed)
        assertNull(st.empty)
        assertEquals(setOf("sub1"), r.keys)
    }

    @Test fun duplicatesOfOtherSourcesAreReported() {
        val r = SubscriptionContribution.statuses(
            perSource = listOf(listOf(s("a"), s("b")), listOf(s("a"), s("b"), s("x")), listOf(s("b"))),
            customIds = listOf(null, "sub1", "sub2"),   // index 2 here is a custom sub too
            keep = keep,
        )
        assertEquals(3, r.getValue("sub1").servers)
        assertEquals(2, r.getValue("sub1").alreadyListed)
        assertEquals(1, r.getValue("sub2").servers)
        assertEquals(1, r.getValue("sub2").alreadyListed)
    }

    @Test fun fallbackListBeyondTargetsCountsAsAnotherSource() {
        val r = SubscriptionContribution.statuses(
            perSource = listOf(listOf(s("a")), null, listOf(s("a"))),   // MyAppVPN failed → fallback appended
            customIds = listOf("sub1", null),
            keep = keep,
        )
        assertEquals(1, r.getValue("sub1").alreadyListed)
    }

    @Test fun allFilteredGivesAReason_failedSourceIsSkipped() {
        val r = SubscriptionContribution.statuses(
            perSource = listOf(listOf(s("u1", "Ukraine"), s("u2", "Ukraine")), null),
            customIds = listOf("sub1", "sub2"),
            keep = keep,
        )
        assertEquals(0, r.getValue("sub1").servers)
        assertEquals(Kind.ALL_FILTERED, r.getValue("sub1").empty?.kind)
        assertNull(r["sub2"])   // its failure status comes from the fetch, not from here
    }
}
