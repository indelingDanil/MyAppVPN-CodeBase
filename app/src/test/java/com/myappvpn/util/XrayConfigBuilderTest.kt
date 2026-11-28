package com.myappvpn.util

import com.myappvpn.data.model.VlessConfig
import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.util.XrayTestFixtures.HY2_PLAIN
import com.myappvpn.util.XrayTestFixtures.HY2_QUIC_ONLY
import com.myappvpn.util.XrayTestFixtures.HY2_SALAMANDER
import com.myappvpn.util.XrayTestFixtures.REALITY_VISION
import com.myappvpn.util.XrayTestFixtures.TLS_WS
import com.myappvpn.util.XrayTestFixtures.XHTTP_EXTRA_LINK
import com.myappvpn.util.XrayTestFixtures.fragmentMasks
import com.myappvpn.util.XrayTestFixtures.outbound
import com.myappvpn.util.XrayTestFixtures.outbounds
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class XrayConfigBuilderTest {

    private fun cfg(uri: String): VlessConfig = VlessUriParser.parse(uri) ?: error("unparseable: $uri")

    // ── Hysteria2: quicParams moved to finalmask (Xray #5772) ──

    @Test
    fun hysteria2_quicParamsLiveInFinalmask_notHysteriaSettings() {
        val root = JSONObject(XrayConfigBuilder.build(cfg(HY2_SALAMANDER)))
        val stream = outbound(root, "proxy").getJSONObject("streamSettings")
        val hy = stream.getJSONObject("hysteriaSettings")
        assertEquals(setOf("version", "auth"), hy.keys().asSequence().toSet())
        assertEquals(2, hy.getInt("version"))
        assertEquals("s3cret", hy.getString("auth"))

        val fm = stream.getJSONObject("finalmask")
        val q = fm.getJSONObject("quicParams")
        assertEquals("bbr", q.getString("congestion"))
        assertEquals(30, q.getInt("maxIdleTimeout"))
        assertEquals(10, q.getInt("keepAlivePeriod"))
        val udp = fm.getJSONArray("udp").getJSONObject(0)
        assertEquals("salamander", udp.getString("type"))
        assertEquals("obfspw", udp.getJSONObject("settings").getString("password"))
        assertFalse(fm.has("tcp"))
    }

    @Test
    fun hysteria2_finalmaskCreatedWithoutSalamander() {
        val stream = outbound(JSONObject(XrayConfigBuilder.build(cfg(HY2_QUIC_ONLY))), "proxy")
            .getJSONObject("streamSettings")
        val fm = stream.getJSONObject("finalmask")
        assertFalse(fm.has("udp"))
        assertEquals("reno", fm.getJSONObject("quicParams").getString("congestion"))
        assertFalse(fm.getJSONObject("quicParams").has("maxIdleTimeout"))
    }

    @Test
    fun hysteria2_noFinalmaskWhenNothingToSet() {
        val stream = outbound(JSONObject(XrayConfigBuilder.build(cfg(HY2_PLAIN))), "proxy")
            .getJSONObject("streamSettings")
        assertFalse(stream.has("finalmask"))
    }

    // ── TLS fragmentation via finalmask.tcp (freedom "fragment" deprecated, #7242) ──

    @Test
    fun fragmentOn_single_addsTcpMaskAndNoHelperOutbound() {
        val root = JSONObject(XrayConfigBuilder.build(cfg(TLS_WS)))
        assertEquals(1, XrayConfigBuilder.applyTlsFragment(root, true))
        val proxy = outbound(root, "proxy")
        val masks = fragmentMasks(proxy)
        assertEquals(1, masks.size)
        val s = masks[0].getJSONObject("settings")
        assertEquals("tlshello", s.getString("packets"))
        // Descending on purpose (Xray orders Int32Range itself): marks the mask as ours.
        assertEquals("200-100", s.getString("length"))
        assertEquals("20-10", s.getString("delay"))
        assertFalse(s.has("interval"))
        assertFalse(proxy.getJSONObject("streamSettings").has("sockopt"))
        assertTrue(outbounds(root).none { it.optString("tag") == "tls-fragment" })
        // direct / dns-out / block untouched
        for (tag in listOf("direct", "dns-out", "block")) assertFalse(outbound(root, tag).has("streamSettings"))
    }

    @Test
    fun fragment_skipsReality_andStripsOurOldMaskFromIt() {
        val root = JSONObject(XrayConfigBuilder.build(cfg(REALITY_VISION)))
        assertEquals(0, XrayConfigBuilder.applyTlsFragment(root, true))
        assertTrue(fragmentMasks(outbound(root, "proxy")).isEmpty())
        // A REALITY outbound fragmented by an older build loses our mask on re-prepare.
        outbound(root, "proxy").getJSONObject("streamSettings").put("finalmask", JSONObject(
            """{"tcp":[{"type":"fragment","settings":{"packets":"tlshello","length":"200-100","delay":"20-10"}}]}"""))
        assertEquals(0, XrayConfigBuilder.applyTlsFragment(root, true))
        assertFalse(outbound(root, "proxy").getJSONObject("streamSettings").has("finalmask"))
    }

    @Test
    fun fragment_isIdempotent_andOffRemovesIt() {
        val root = JSONObject(XrayConfigBuilder.build(cfg(TLS_WS)))
        XrayConfigBuilder.applyTlsFragment(root, true)
        XrayConfigBuilder.applyTlsFragment(root, true)
        assertEquals(1, fragmentMasks(outbound(root, "proxy")).size)
        assertEquals(0, XrayConfigBuilder.applyTlsFragment(root, false))
        assertFalse(outbound(root, "proxy").getJSONObject("streamSettings").has("finalmask"))
    }

    @Test
    fun fragment_keepsHysteriaUntouched_andOtherMasks() {
        val root = JSONObject(XrayConfigBuilder.buildBalancer(listOf(cfg(REALITY_VISION), cfg(HY2_SALAMANDER), cfg(XHTTP_EXTRA_LINK))))
        assertEquals(1, XrayConfigBuilder.applyTlsFragment(root, true))
        assertEquals(0, fragmentMasks(outbound(root, "proxy-0")).size)
        assertEquals(0, fragmentMasks(outbound(root, "proxy-1")).size)
        assertEquals(1, fragmentMasks(outbound(root, "proxy-2")).size)
        val hyFm = outbound(root, "proxy-1").getJSONObject("streamSettings").getJSONObject("finalmask")
        assertTrue(hyFm.has("udp") && hyFm.has("quicParams") && !hyFm.has("tcp"))
        XrayConfigBuilder.applyTlsFragment(root, false)
        // Turning it off leaves the Hysteria2 finalmask intact.
        val hyFm2 = outbound(root, "proxy-1").getJSONObject("streamSettings").getJSONObject("finalmask")
        assertTrue(hyFm2.has("udp") && hyFm2.has("quicParams"))
    }

    @Test
    fun fragment_stripsLegacyFreedomHelperAndDialerProxy() {
        val root = JSONObject(XrayConfigBuilder.build(cfg(REALITY_VISION)))
        val stream = outbound(root, "proxy").getJSONObject("streamSettings")
        stream.put("sockopt", JSONObject().put("dialerProxy", "tls-fragment"))
        root.getJSONArray("outbounds").put(JSONObject("""{"tag":"tls-fragment","protocol":"freedom",
            "settings":{"fragment":{"packets":"tlshello","length":"100-200","interval":"10-20"}}}"""))
        XrayConfigBuilder.applyTlsFragment(root, false)
        assertFalse(stream.has("sockopt"))
        assertTrue(outbounds(root).none { it.optString("tag") == "tls-fragment" })
        assertFalse(stream.has("finalmask"))
    }

    @Test
    fun fragment_neverTouchesOpenFluxSocksChain() {
        val root = JSONObject(XrayConfigBuilder.buildSocksChain(10808, 20000, "u", "p"))
        assertEquals(0, XrayConfigBuilder.applyTlsFragment(root, true))
        assertFalse(outbound(root, "proxy").has("streamSettings"))
    }

    // ── OpenFlux: push notifications (FCM mtalk :5228-5230) → direct, not through the bridge ──

    private fun rules(root: JSONObject) = root.getJSONObject("routing").getJSONArray("rules")
        .let { a -> (0 until a.length()).map { a.getJSONObject(it) } }

    private fun pushTags() = setOf(XrayConfigBuilder.RULE_TAG_OPENFLUX_PUSH_DOMAIN, XrayConfigBuilder.RULE_TAG_OPENFLUX_PUSH_PORT)

    /** Could [r] catch a plain TCP connection to a public IP on :5228 (no domain sniffed)? */
    private fun catchesPublicTcp5228(r: JSONObject): Boolean {
        if (r.has("ip") || r.has("inboundTag") || r.has("domain") || r.has("sourceIP")) return false
        val net = r.optString("network", "tcp,udp")
        if (!net.split(",").contains("tcp")) return false
        val port = r.opt("port") ?: return true
        return port.toString().split(",").any { part ->
            val b = part.trim().split("-").map { it.toInt() }
            5228 >= b.first() && 5228 <= b.last()
        }
    }

    private fun assertPushRulesFirstForTcp5228(root: JSONObject) {
        val rs = rules(root)
        val dIdx = rs.indexOfFirst { it.optString("ruleTag") == XrayConfigBuilder.RULE_TAG_OPENFLUX_PUSH_DOMAIN }
        val pIdx = rs.indexOfFirst { it.optString("ruleTag") == XrayConfigBuilder.RULE_TAG_OPENFLUX_PUSH_PORT }
        assertTrue(dIdx >= 0 && pIdx >= 0)
        for (i in listOf(dIdx, pIdx)) {
            assertEquals("direct", rs[i].getString("outboundTag"))
            assertEquals("tcp", rs[i].getString("network"))
        }
        assertEquals("5228-5230", rs[pIdx].getString("port"))
        val domains = rs[dIdx].getJSONArray("domain").let { a -> (0 until a.length()).map { a.getString(it) } }
        assertEquals(XrayConfigBuilder.PUSH_DIRECT_DOMAINS, domains)
        // Nothing before them (dns-internal, local-block, :53 hijack, geoip:private) can take
        // public :5228 TCP — in particular not the owner/local-block rules or the UDP block.
        val first = minOf(dIdx, pIdx)
        rs.take(first).forEach { assertFalse(it.toString(), catchesPublicTcp5228(it)) }
        val udpBlock = rs.indexOfFirst { it.optString("network") == "udp" && it.optString("outboundTag") == "block" }
        assertTrue(udpBlock > maxOf(dIdx, pIdx))
        // The direct outbound they point to exists (freedom).
        assertEquals("freedom", outbound(root, "direct").getString("protocol"))
    }

    @Test
    fun openFlux_pushRulesDirect_beforeCatchAll() {
        assertPushRulesFirstForTcp5228(JSONObject(XrayConfigBuilder.buildSocksChain(10808, 20000, "u", "p")))
    }

    @Test
    fun openFlux_pushRules_surviveLocalBlockHotspotAndDnsInject() {
        val root = JSONObject(XrayConfigBuilder.buildSocksChain(10808, 20000, "u", "p"))
        XrayConfigBuilder.applyTlsFragment(root, false)
        XrayConfigBuilder.applyRuSitesDirect(root, false)
        XrayConfigBuilder.applyLocalBlockRules(root, listOf("hotspot-http", "hotspot-socks"), "192.168.43.1", 24)
        XrayConfigBuilder.applyLocalBlockRules(root)   // idempotent re-run (restart path)
        val dns = com.myappvpn.data.model.EffectiveDns(emptyList(), emptyMap(), DnsConfigInjector.STRATEGY_IPV4)
        val injected = JSONObject(DnsConfigInjector.inject(root.toString(), DnsConfigInjector.restrictToDoh443(dns)))
        assertPushRulesFirstForTcp5228(injected)
        // Exactly one copy each.
        assertEquals(2, rules(injected).count { it.optString("ruleTag") in pushTags() })
    }

    @Test
    fun pushRules_onlyInOpenFlux() {
        val normal = listOf(
            XrayConfigBuilder.build(cfg(REALITY_VISION)),
            XrayConfigBuilder.buildBalancer(listOf(cfg(REALITY_VISION), cfg(TLS_WS))),
            XrayConfigBuilder.buildBlackhole(10808),
        )
        for (json in normal) {
            val root = JSONObject(json)
            XrayConfigBuilder.applyLocalBlockRules(root)
            XrayConfigBuilder.applyRuSitesDirect(root, true)
            assertTrue(rules(root).none { it.optString("ruleTag") in pushTags() })
            assertFalse(root.toString().contains("mtalk"))
            assertFalse(root.toString().contains("5228"))
        }
        // Kill-switch config stays a single "everything → block" rule.
        val bh = rules(JSONObject(XrayConfigBuilder.buildBlackhole(10808)))
        assertEquals(1, bh.size)
        assertEquals("block", bh[0].getString("outboundTag"))
    }

    @Test
    fun pushDomains_matchFcmHostsOnly() {
        val regex = Regex(XrayConfigBuilder.PUSH_DIRECT_DOMAINS.first { it.startsWith("regexp:") }.removePrefix("regexp:"))
        for (n in 1..8) assertTrue(regex.containsMatchIn("alt$n-mtalk.google.com"))
        assertFalse(regex.containsMatchIn("mtalk.google.com"))
        assertFalse(regex.containsMatchIn("alt1-mtalk.google.com.evil.net"))
        assertFalse(regex.containsMatchIn("xalt1-mtalk.google.com"))
        assertTrue("domain:mtalk.google.com" in XrayConfigBuilder.PUSH_DIRECT_DOMAINS)
        assertTrue("domain:mtalk4.google.com" in XrayConfigBuilder.PUSH_DIRECT_DOMAINS)
    }

    // ── VLESS without TLS/REALITY to a public address (Xray #6303) ──

    @Test
    fun plaintextVless_publicAddress_isRejectedByBuilder() {
        val plain = VlessConfig(uuid = XrayTestFixtures.UUID, address = "8.8.4.4", port = 80, security = "none")
        assertTrue(XrayConfigBuilder.isRejectedPlaintextVless(plain))
        try {
            XrayConfigBuilder.build(plain)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.startsWith(XrayConfigBuilder.PLAINTEXT_VLESS_ERROR))
        }
        // In a balancer it must not take the pool down: a same-tag blackhole stands in for it.
        val pool = JSONObject(XrayConfigBuilder.buildBalancer(listOf(cfg(REALITY_VISION), plain)))
        assertEquals("vless", outbound(pool, "proxy-0").getString("protocol"))
        assertEquals("blackhole", outbound(pool, "proxy-1").getString("protocol"))
    }

    @Test
    fun plaintextVless_localAddresses_allowed() {
        for (a in listOf("10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.1.1", "127.0.0.1", "169.254.1.1",
            "fd00::1", "[fe80::1]", "::1")) {
            assertFalse(a, XrayConfigBuilder.isRejectedPlaintextVless(VlessConfig(uuid = "u", address = a, port = 1)))
        }
        for (a in listOf("172.32.0.1", "100.64.0.1", "8.8.8.8", "example.com", "localhost", "2001:4860::1", "::ffff:10.0.0.1")) {
            assertTrue(a, XrayConfigBuilder.isRejectedPlaintextVless(VlessConfig(uuid = "u", address = a, port = 1)))
        }
        val root = JSONObject(XrayConfigBuilder.build(VlessConfig(uuid = "u", address = "192.168.1.10", port = 1)))
        assertEquals("none", outbound(root, "proxy").getJSONObject("streamSettings").getString("security"))
    }

    @Test
    fun hysteria2_neverCountsAsPlaintext() {
        assertFalse(XrayConfigBuilder.isRejectedPlaintextVless(cfg(HY2_PLAIN)))
    }

    @Test
    fun vlessReality_shape() {
        val o = outbound(JSONObject(XrayConfigBuilder.build(cfg(REALITY_VISION))), "proxy")
        val user = o.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)
        assertEquals("none", user.getString("encryption"))
        assertEquals("xtls-rprx-vision", user.getString("flow"))
        val s = o.getJSONObject("streamSettings")
        assertEquals("reality", s.getString("security"))
        assertNull(s.optJSONObject("finalmask"))
    }
}
