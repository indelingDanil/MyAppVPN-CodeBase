package com.myappvpn.data.repository

import com.myappvpn.data.model.ServerProfile
import com.myappvpn.data.model.VlessConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BalancerPoolPolicyTest {

    private fun s(
        i: Int,
        address: String = "10.0.$i.1",
        rank: Int = i,
        latency: Int = -1,
        transport: String = "tcp",
        security: String = "reality",
        protocol: String = VlessConfig.PROTOCOL_VLESS,
    ) = ServerProfile(
        id = "s$i", name = "s$i", flag = "", country = "Germany", address = address, port = 443,
        vlessUri = "vless://s$i", transport = transport, security = security, latencyMs = latency,
        protocol = protocol, subRank = rank,
    )

    private fun ids(l: List<ServerProfile>) = l.map { it.id }

    @Test fun `order - recent successes first, failed-before last, timeouts after unknowns, then subRank`() {
        val list = listOf(s(0), s(1, latency = 0), s(2), s(3), s(4, latency = 50))
        val o = BalancerPoolPolicy.order(list, recentSuccesses = listOf("s3", "s2"), failedBefore = setOf("s0"))
        assertEquals(listOf("s3", "s2", "s4", "s1", "s0"), ids(o))
    }

    @Test fun `order - latency is only a tie-breaker within equal subRank`() {
        val list = listOf(s(0, rank = 5, latency = 300), s(1, rank = 5, latency = 40), s(2, rank = 1, latency = 900))
        assertEquals(listOf("s2", "s1", "s0"), ids(BalancerPoolPolicy.order(list, emptyList(), emptySet())))
    }

    @Test fun `small list - everything in subRank order, no exploration`() {
        val list = (0 until 8).map { s(it) }.shuffled()
        val pool = BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(list), 10)
        assertEquals((0 until 8).map { "s$it" }, ids(pool))
    }

    @Test fun `at most two per address while alternatives exist`() {
        val list = (0 until 30).map { s(it, address = if (it < 10) "1.1.1.1" else "10.0.$it.1") }
        val pool = BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(list), 10)
        assertEquals(10, pool.size)
        assertEquals(2, pool.count { it.address == "1.1.1.1" })
    }

    @Test fun `one transport capped at 60 percent when others exist`() {
        val list = (0 until 40).map { s(it) } + (40 until 50).map { s(it, transport = "ws", security = "tls") }
        val pool = BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(list), 20)
        assertEquals(20, pool.size)
        assertTrue(pool.count { it.transport == "tcp" } <= 12)
        assertTrue(pool.count { it.transport == "ws" } >= 8)
    }

    @Test fun `exploration slots come from deeper in the list and are seed-stable`() {
        val list = (0 until 200).map { s(it) }
        val a = BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(list, seed = 42), 50)
        val b = BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(list, seed = 42), 50)
        assertEquals(ids(a), ids(b))
        assertEquals(50, a.size)
        assertEquals((0 until 45).map { "s$it" }, ids(a.take(45)))
        assertTrue(a.drop(45).all { it.subRank >= 45 })
    }

    @Test fun `cooling down and tried are skipped`() {
        val list = (0 until 100).map { s(it) }
        val pool = BalancerPoolPolicy.select(
            BalancerPoolPolicy.Inputs(list, coolingDown = setOf("s0", "s1"), tried = setOf("s2")), 10,
        )
        assertFalse(pool.any { it.id in setOf("s0", "s1", "s2") })
        assertEquals("s3", pool.first().id)
    }

    @Test fun `tried walking - second call with tried = first pool returns the next slice`() {
        val list = (0 until 120).map { s(it) }
        val first = BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(list, seed = 1), 50)
        val second = BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(list, tried = ids(first).toSet(), seed = 1), 50)
        assertEquals(50, second.size)
        assertTrue(second.none { it.id in ids(first) })
        val firstMainMax = first.take(45).maxOf { it.subRank }
        assertTrue(second.take(10).all { it.subRank > firstMainMax })
        // third walk: only 20 untried left → they come first, then tried ones as filler
        val third = BalancerPoolPolicy.select(
            BalancerPoolPolicy.Inputs(list, tried = (ids(first) + ids(second)).toSet(), seed = 1), 50,
        )
        assertEquals(50, third.size)
        assertTrue(third.take(20).none { it.id in ids(first) || it.id in ids(second) })
    }

    @Test fun `relax - cooldown then tried used as filler, never empty`() {
        val list = (0 until 5).map { s(it) }
        val all = ids(list).toSet()
        val p1 = BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(list, coolingDown = all), 3)
        assertEquals(listOf("s0", "s1", "s2"), ids(p1))
        val p2 = BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(list, coolingDown = setOf("s0"), tried = all - "s0"), 3)
        assertEquals("s0", p2.first().id)   // cooling beats tried
        assertEquals(3, p2.size)
    }

    @Test fun `relax - diversity caps dropped when only one address exists`() {
        val list = (0 until 6).map { s(it, address = "1.1.1.1") }
        assertEquals(6, BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(list), 10).size)
    }

    @Test fun `hysteria2 reserve - ranked-low hy2 still get slots, unless cooling down`() {
        val vless = (0 until 100).map { s(it) }
        val hy2 = (100 until 115).map { s(it, protocol = VlessConfig.PROTOCOL_HYSTERIA2, transport = "udp", security = "tls") }
        val pool = BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(vless + hy2, seed = 3), 50)
        assertTrue(pool.count { it.isHysteria2 } >= 10)
        val cooled = BalancerPoolPolicy.select(
            BalancerPoolPolicy.Inputs(vless + hy2, coolingDown = hy2.take(12).map { it.id }.toSet(), seed = 3), 50,
        )
        assertTrue(cooled.filter { it.isHysteria2 }.all { it.subRank >= 112 })
        assertEquals(3, cooled.count { it.isHysteria2 })
    }

    @Test fun `recent success on this network leads even with a bad subRank`() {
        val list = (0 until 100).map { s(it) }
        val pool = BalancerPoolPolicy.select(BalancerPoolPolicy.Inputs(list, recentSuccesses = listOf("s99")), 10)
        assertEquals("s99", pool.first().id)
    }

    @Test fun `rankBySubscription - builtins first, customs after, duplicates keep first position`() {
        val b1 = listOf(s(1), s(2))
        val c = listOf(s(9), s(1))
        val fb = listOf(s(3))
        val out = ConfigRepository.rankBySubscription(listOf(b1, c, null, fb), isCustom = { it == 1 })
        assertEquals(listOf("s1", "s2", "s3", "s9"), ids(out))
        assertEquals(listOf(0, 1, 2, 3), out.map { it.subRank })
    }
}
