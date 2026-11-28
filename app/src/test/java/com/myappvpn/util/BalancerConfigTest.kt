package com.myappvpn.util

import com.myappvpn.data.model.ServerProfile
import com.myappvpn.data.model.VlessConfig
import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.data.repository.ConfigRepository
import com.myappvpn.util.XrayTestFixtures.HY2_PLAIN
import com.myappvpn.util.XrayTestFixtures.HY2_SALAMANDER
import com.myappvpn.util.XrayTestFixtures.REALITY_VISION
import com.myappvpn.util.XrayTestFixtures.TLS_WS
import com.myappvpn.util.XrayTestFixtures.XHTTP_EXTRA_LINK
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Auto-mode balancer: burstObservatory + leastLoad + fallbackTag (T11). */
class BalancerConfigTest {

    private fun cfg(uri: String): VlessConfig = VlessUriParser.parse(uri) ?: error("unparseable: $uri")

    // proxy-0 reality, proxy-1 hy2, proxy-2 ws, proxy-3 hy2, proxy-4 xhttp
    private val pool by lazy {
        listOf(cfg(REALITY_VISION), cfg(HY2_SALAMANDER), cfg(TLS_WS), cfg(HY2_PLAIN), cfg(XHTTP_EXTRA_LINK))
    }

    private fun balancer(root: JSONObject): JSONObject {
        val arr = root.getJSONObject("routing").getJSONArray("balancers")
        assertEquals(1, arr.length())
        return arr.getJSONObject(0)
    }

    private fun costs(b: JSONObject): Map<String, Double> {
        val arr = b.getJSONObject("strategy").getJSONObject("settings").optJSONArray("costs") ?: return emptyMap()
        return (0 until arr.length()).associate {
            val c = arr.getJSONObject(it)
            assertTrue(c.getBoolean("regexp"))
            c.getString("match") to c.getDouble("value")
        }
    }

    /** Tags (proxy-0…N) a cost regexp hits — the way Xray's WeightManager evaluates it. */
    private fun hits(regex: String, n: Int) = (0 until n).map { "proxy-$it" }.filter { Regex(regex).containsMatchIn(it) }

    @Test
    fun burstObservatory_replacesObservatory() {
        val root = JSONObject(XrayConfigBuilder.buildBalancer(pool))
        assertFalse("observatory and burstObservatory are the same feature in Xray", root.has("observatory"))
        val bo = root.getJSONObject("burstObservatory")
        assertEquals("proxy-", bo.getJSONArray("subjectSelector").getString(0))
        val p = bo.getJSONObject("pingConfig")
        assertEquals(setOf("destination", "connectivity", "interval", "sampling", "timeout", "httpMethod"), p.keys().asSequence().toSet())
        assertEquals("https://www.gstatic.com/generate_204", p.getString("destination"))
        assertEquals("https://ya.ru/", p.getString("connectivity"))
        assertEquals("2m", p.getString("interval"))
        assertEquals(3, p.getInt("sampling"))
        assertEquals("8s", p.getString("timeout"))
        assertEquals("HEAD", p.getString("httpMethod"))
    }

    @Test
    fun leastLoad_settings_stableSingleExit() {
        val b = balancer(JSONObject(XrayConfigBuilder.buildBalancer(pool)))
        assertEquals("balancer", b.getString("tag"))
        assertEquals("proxy-", b.getJSONArray("selector").getString(0))
        val st = b.getJSONObject("strategy")
        assertEquals("leastLoad", st.getString("type"))
        val s = st.getJSONObject("settings")
        assertEquals(1, s.getInt("expected"))
        assertEquals("4s", s.getString("maxRTT"))
        assertEquals(0.5, s.getDouble("tolerance"), 1e-9)
        assertFalse("baselines would randomize the exit among near-equal nodes", s.has("baselines"))
    }

    @Test
    fun noHints_fallbackIsProxy0_onlyHysteriaCosted() {
        val b = balancer(JSONObject(XrayConfigBuilder.buildBalancer(pool)))
        assertEquals("proxy-0", b.getString("fallbackTag"))
        val c = costs(b)
        assertEquals(1, c.size)
        val (match, value) = c.entries.single()
        assertEquals(XrayConfigBuilder.COST_HYSTERIA2, value, 1e-9)
        assertEquals(listOf("proxy-1", "proxy-3"), hits(match, pool.size))
    }

    @Test
    fun hints_fallbackAndUnverifiedCosts() {
        val hints = XrayConfigBuilder.BalancerHints(fallbackIndex = 2, verifiedIndices = setOf(1, 2))
        val b = balancer(JSONObject(XrayConfigBuilder.buildBalancer(pool, hints = hints)))
        assertEquals("proxy-2", b.getString("fallbackTag"))
        val c = costs(b).entries.associate { (m, v) -> v to hits(m, pool.size) }
        assertEquals(listOf("proxy-1"), c[XrayConfigBuilder.COST_HYSTERIA2])                        // verified hy2
        assertEquals(listOf("proxy-0", "proxy-4"), c[XrayConfigBuilder.COST_UNVERIFIED])           // unverified
        assertEquals(listOf("proxy-3"), c[XrayConfigBuilder.COST_HYSTERIA2 * XrayConfigBuilder.COST_UNVERIFIED])
        assertEquals(3, c.size)
    }

    @Test
    fun costRegexp_isAnchored_noPrefixCollisions() {
        val big = List(12) { cfg(REALITY_VISION) }
        val hints = XrayConfigBuilder.BalancerHints(verifiedIndices = (0 until 12).toSet() - 1)
        val c = costs(balancer(JSONObject(XrayConfigBuilder.buildBalancer(big, hints = hints))))
        assertEquals(listOf("proxy-1"), hits(c.keys.single(), 12))   // not proxy-10 / proxy-11
    }

    @Test
    fun outOfRangeFallback_clampsToProxy0_allVerified_noCosts() {
        val vless = listOf(cfg(REALITY_VISION), cfg(TLS_WS))
        val b = balancer(JSONObject(XrayConfigBuilder.buildBalancer(vless,
            hints = XrayConfigBuilder.BalancerHints(fallbackIndex = 7, verifiedIndices = setOf(0, 1)))))
        assertEquals("proxy-0", b.getString("fallbackTag"))
        assertNull(b.getJSONObject("strategy").getJSONObject("settings").optJSONArray("costs"))
    }

    // ── quarantine blackholes never become fallback / default handler ──

    /** Plaintext VLESS to a public IP: the builder refuses it → same-tag quarantine blackhole. */
    private val bad = VlessConfig(uuid = XrayTestFixtures.UUID, address = "8.8.4.4", port = 80, security = "none")

    @Test
    fun fallback_skipsBlackholes_hintedOrDefault() {
        val pool = listOf(bad, bad, cfg(TLS_WS), cfg(REALITY_VISION))
        val json = XrayConfigBuilder.buildBalancer(pool)
        assertEquals(setOf("proxy-0", "proxy-1"), XrayConfigBuilder.blackholeMemberTags(json))
        assertEquals("proxy-2", balancer(JSONObject(json)).getString("fallbackTag"))
        // A hinted fallback that is a blackhole is ignored too.
        val hinted = XrayConfigBuilder.buildBalancer(pool, hints = XrayConfigBuilder.BalancerHints(fallbackIndex = 1))
        assertEquals("proxy-2", balancer(JSONObject(hinted)).getString("fallbackTag"))
        val ok = XrayConfigBuilder.buildBalancer(pool, hints = XrayConfigBuilder.BalancerHints(fallbackIndex = 3))
        assertEquals("proxy-3", balancer(JSONObject(ok)).getString("fallbackTag"))
    }

    @Test
    fun defaultHandler_firstOutboundIsARealServer_tagsUnchanged() {
        val root = JSONObject(XrayConfigBuilder.buildBalancer(listOf(bad, cfg(TLS_WS), cfg(REALITY_VISION))))
        val outs = root.getJSONArray("outbounds")
        val first = outs.getJSONObject(0)
        assertEquals("proxy-1", first.getString("tag"))
        assertFalse(first.getString("protocol") == "blackhole")
        assertEquals(listOf("proxy-1", "proxy-0", "proxy-2"), (0 until 3).map { outs.getJSONObject(it).getString("tag") })
    }

    @Test
    fun allBlackholes_fallbackProxy0_noHealthyFound() {
        val json = XrayConfigBuilder.buildBalancer(listOf(bad, bad))
        assertEquals("proxy-0", balancer(JSONObject(json)).getString("fallbackTag"))
        assertEquals(setOf("proxy-0", "proxy-1"), XrayConfigBuilder.blackholeMemberTags(json))
        assertTrue(XrayConfigBuilder.blackholeMemberTags("not json").isEmpty())
        assertTrue(XrayConfigBuilder.blackholeMemberTags(XrayConfigBuilder.buildBalancer(pool)).isEmpty())
    }

    @Test
    fun blackholeMemberTags_seesPreflightQuarantine() {
        val q = XrayPoolPreflight.quarantine(XrayConfigBuilder.buildBalancer(pool), listOf("proxy-3"))!!
        assertEquals(setOf("proxy-3"), XrayConfigBuilder.blackholeMemberTags(q))
    }

    // ── probe group (opt-in) ──

    @Test
    fun memberTag_andIndex_roundTrip() {
        assertEquals("proxy-3", XrayConfigBuilder.memberTag(3))
        assertEquals("proxy-3", XrayConfigBuilder.memberTag(3, probeGroupSize = 10))
        assertEquals("spare-12", XrayConfigBuilder.memberTag(12, probeGroupSize = 10))
        assertEquals(3, XrayConfigBuilder.memberIndex("proxy-3"))
        assertEquals(12, XrayConfigBuilder.memberIndex("spare-12"))
        assertNull(XrayConfigBuilder.memberIndex("direct"))
        assertNull(XrayConfigBuilder.memberIndex("proxy-x"))
        assertNull(XrayConfigBuilder.memberIndex("proxy"))
        assertNull(XrayConfigBuilder.memberIndex(null))
    }

    @Test
    fun probeGroup_observesOnlyFirstN_restAreSparePinnableMembers() {
        val big = List(14) { if (it % 2 == 0) cfg(REALITY_VISION) else cfg(HY2_SALAMANDER) }
        val hints = XrayConfigBuilder.BalancerHints(fallbackIndex = 12, verifiedIndices = emptySet(), probeGroupSize = 10)
        val root = JSONObject(XrayConfigBuilder.buildBalancer(big, hints = hints))
        val tags = root.getJSONArray("outbounds").let { o -> (0 until o.length()).map { o.getJSONObject(it).getString("tag") } }
        assertEquals((0 until 10).map { "proxy-$it" } + (10 until 14).map { "spare-$it" }, tags.take(14))
        // Observatory selector "proxy-" (plain prefix, Xray outbound.Manager.Select) can't hit "spare-".
        val observed = tags.filter { it.startsWith(root.getJSONObject("burstObservatory").getJSONArray("subjectSelector").getString(0)) }
        assertEquals(10, observed.size)
        val b = balancer(root)
        assertEquals(listOf("proxy-", "spare-"), b.getJSONArray("selector").let { s -> (0 until s.length()).map { s.getString(it) } })
        assertEquals("spare-12", b.getString("fallbackTag"))
        // Costs only for observed members (spares are never ranked).
        val hit = costs(b).keys.flatMap { m -> tags.filter { Regex(m).containsMatchIn(it) } }
        assertTrue(hit.isNotEmpty() && hit.all { it.startsWith("proxy-") })
        // Group ≥ pool size: no split.
        val small = JSONObject(XrayConfigBuilder.buildBalancer(pool, hints = XrayConfigBuilder.BalancerHints(probeGroupSize = 10)))
        assertEquals(listOf("proxy-"), balancer(small).getJSONArray("selector").let { s -> (0 until s.length()).map { s.getString(it) } })
    }

    @Test
    fun balancerRule_stillCatchAll_apiRuleFirst() {
        val rules = JSONObject(XrayConfigBuilder.buildBalancer(pool)).getJSONObject("routing").getJSONArray("rules")
        val tags = (0 until rules.length()).map { rules.getJSONObject(it) }
        assertTrue(tags.any { it.optString("balancerTag") == "balancer" })
        val api = JSONObject(XrayConfigBuilder.buildBalancer(pool)).getJSONObject("api").getJSONArray("services")
        assertEquals(listOf("RoutingService"), (0 until api.length()).map { api.getString(it) })
    }

    // ── ConfigRepository.balancerHints ──

    private val now = System.currentTimeMillis()
    private fun sp(
        id: String, latency: Int = 100, verifiedAgo: Long? = null, state: String? = null,
        protocol: String = VlessConfig.PROTOCOL_VLESS,
    ) = ServerProfile(
        id = id, name = id, flag = "", country = "Germany", address = "1.2.3.4", port = 443, vlessUri = "",
        latencyMs = latency,
        validationState = state ?: if (verifiedAgo != null) "VERIFIED" else "UNTESTED",
        verifiedAt = verifiedAgo?.let { now - it } ?: 0L,
        protocol = protocol,
    )

    @Test
    fun hints_pickBestVerified_asFallback() {
        val pool = listOf(
            sp("a", latency = 50),                                   // fastest but never verified
            sp("b", latency = 300, verifiedAgo = 2 * 3_600_000L),
            sp("c", latency = 200, verifiedAgo = 60_000L),          // fresh + faster → best
            sp("d", latency = 100, verifiedAgo = 30 * 3_600_000L),  // stamp older than 24h
        )
        val h = ConfigRepository.balancerHints(pool, now)
        assertEquals(setOf(1, 2), h.verifiedIndices)
        assertEquals(2, h.fallbackIndex)
    }

    @Test
    fun hints_noneVerified_bestNonHysteria() {
        val pool = listOf(
            sp("h", latency = 10, protocol = VlessConfig.PROTOCOL_HYSTERIA2),
            sp("x", latency = 400),
            sp("y", latency = 150),
            sp("s", latency = 500, verifiedAgo = 60_000L, state = "STALE"),   // stamp but not VERIFIED
        )
        val h = ConfigRepository.balancerHints(pool, now)
        assertEquals(emptySet<Int>(), h.verifiedIndices)
        assertEquals(2, h.fallbackIndex)
    }

    @Test
    fun hints_onlyHysteria_fallsBackToIndex0() {
        val pool = listOf(sp("h1", protocol = VlessConfig.PROTOCOL_HYSTERIA2), sp("h2", protocol = VlessConfig.PROTOCOL_HYSTERIA2))
        assertEquals(0, ConfigRepository.balancerHints(pool, now).fallbackIndex)
        assertEquals(0, ConfigRepository.balancerHints(emptyList(), now).fallbackIndex)
    }
}
