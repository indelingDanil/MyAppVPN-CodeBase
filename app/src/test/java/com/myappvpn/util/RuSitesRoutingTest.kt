package com.myappvpn.util

import com.myappvpn.data.model.EffectiveDns
import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.util.XrayConfigBuilder.RULE_TAG_RU_BLOCKED_PROXY
import com.myappvpn.util.XrayConfigBuilder.RULE_TAG_RU_DIRECT_DOMAIN
import com.myappvpn.util.XrayConfigBuilder.RULE_TAG_RU_DIRECT_IP
import com.myappvpn.util.XrayTestFixtures.REALITY_VISION
import com.myappvpn.util.XrayTestFixtures.TLS_WS
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Российские приложения без VPN" → Russian sites direct (XrayConfigBuilder.applyRuSitesDirect). */
class RuSitesRoutingTest {

    private val ruTags = listOf(RULE_TAG_RU_BLOCKED_PROXY, RULE_TAG_RU_DIRECT_DOMAIN, RULE_TAG_RU_DIRECT_IP)

    private fun p(uri: String) = VlessUriParser.parse(uri) ?: error("unparseable: $uri")
    private fun single() = JSONObject(XrayConfigBuilder.build(p(REALITY_VISION)))
    private fun balancer() = JSONObject(XrayConfigBuilder.buildBalancer(listOf(p(REALITY_VISION), p(TLS_WS))))

    private fun rules(root: JSONObject): List<JSONObject> {
        val arr = root.getJSONObject("routing").getJSONArray("rules")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    private fun idx(root: JSONObject, tag: String) = rules(root).indexOfFirst { it.optString("ruleTag") == tag }

    private fun idxWhere(root: JSONObject, pred: (JSONObject) -> Boolean) = rules(root).indexOfFirst(pred)

    private fun strings(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { a.getString(it) }

    /** Key-order-independent form of a JSON value (for equality checks). */
    private fun canon(v: Any?): Any? = when (v) {
        is JSONObject -> v.keys().asSequence().sorted().associateWith { canon(v.get(it)) }.toList()
        is JSONArray -> (0 until v.length()).map { canon(v.get(it)) }
        else -> v
    }

    private fun isPrivateDirect(r: JSONObject) =
        r.optString("outboundTag") == "direct" && "geoip:private" in strings(r.optJSONArray("ip"))

    @Test
    fun off_noRuRules() {
        for (root in listOf(single(), balancer())) {
            XrayConfigBuilder.applyRuSitesDirect(root, false)
            ruTags.forEach { assertEquals(-1, idx(root, it)) }
            assertFalse(root.toString().contains("geosite:category-ru"))
            assertFalse(root.toString().contains("geoip:ru"))
        }
    }

    @Test
    fun balancer_on_orderAfterInfrastructureBeforeCatchAll() {
        val root = balancer()
        XrayConfigBuilder.applyRuSitesDirect(root, true)
        val r = rules(root)
        val blocked = idx(root, RULE_TAG_RU_BLOCKED_PROXY)
        val dom = idx(root, RULE_TAG_RU_DIRECT_DOMAIN)
        val ip = idx(root, RULE_TAG_RU_DIRECT_IP)
        assertTrue(blocked >= 0 && dom == blocked + 1 && ip == dom + 1)

        // Infrastructure first: dns-internal, api, local blocks, :53 hijack, private → direct.
        assertEquals(DnsConfigInjector.DNS_TAG, strings(r[0].optJSONArray("inboundTag")).single())
        val api = idxWhere(root) { it.optString("outboundTag") == "api" }
        val localBlock = idx(root, XrayConfigBuilder.RULE_TAG_LOCAL_BLOCK)
        val dns53 = idxWhere(root) { it.optString("outboundTag") == "dns-out" }
        val priv = idxWhere(root, ::isPrivateDirect)
        listOf(api, localBlock, dns53, priv).forEach { assertTrue("infra rule $it must precede $blocked", it in 0 until blocked) }

        // The balancer catch-all comes after, and it is the last rule.
        val catchAll = idxWhere(root) { it.has("balancerTag") && !it.has("inboundTag") && !it.has("domain") }
        assertEquals(r.size - 1, catchAll)
        assertTrue(catchAll > ip)

        // Blocked-in-RU → the balancer; Russian sites / IPs → direct.
        assertEquals("balancer", r[blocked].getString("balancerTag"))
        assertFalse(r[blocked].has("outboundTag"))
        assertEquals(XrayConfigBuilder.RU_PROXY_SITES, strings(r[blocked].getJSONArray("domain")))
        assertEquals("direct", r[dom].getString("outboundTag"))
        assertEquals(XrayConfigBuilder.RU_DIRECT_SITES, strings(r[dom].getJSONArray("domain")))
        assertEquals("direct", r[ip].getString("outboundTag"))
        assertEquals(listOf("geoip:ru"), strings(r[ip].getJSONArray("ip")))
    }

    @Test
    fun single_on_appendedAfterPrivateDirect_blockedGoesToProxy() {
        val root = single()
        XrayConfigBuilder.applyRuSitesDirect(root, true)
        val r = rules(root)
        val blocked = idx(root, RULE_TAG_RU_BLOCKED_PROXY)
        assertTrue(idxWhere(root, ::isPrivateDirect) < blocked)
        assertEquals(r.size - 1, idx(root, RULE_TAG_RU_DIRECT_IP))   // default outbound = proxy after it
        assertEquals("proxy", r[blocked].getString("outboundTag"))
        assertFalse(r[blocked].has("balancerTag"))
        // "direct" outbound exists (freedom).
        val outs = root.getJSONArray("outbounds")
        assertTrue((0 until outs.length()).any {
            outs.getJSONObject(it).optString("tag") == "direct" && outs.getJSONObject(it).optString("protocol") == "freedom"
        })
    }

    @Test
    fun idempotent_andToggleOffRemoves() {
        val root = balancer()
        XrayConfigBuilder.applyRuSitesDirect(root, true)
        val once = canon(root)
        XrayConfigBuilder.applyRuSitesDirect(root, true)
        assertEquals(once, canon(root))
        ruTags.forEach { t -> assertEquals(1, rules(root).count { it.optString("ruleTag") == t }) }

        XrayConfigBuilder.applyRuSitesDirect(root, false)
        assertEquals(canon(balancer()), canon(root))
    }

    @Test
    fun survivesPrepareSteps_hotspotBlocksAndDnsInjectStayFirst() {
        // Mirrors MyVpnService.prepareConfig: fragment → local/hotspot blocks → ru → DNS inject,
        // run twice (restartXray re-prepares the last config).
        var json = XrayConfigBuilder.build(p(REALITY_VISION))
        repeat(2) {
            val root = JSONObject(json)
            XrayConfigBuilder.applyTlsFragment(root, true)
            XrayConfigBuilder.applyLocalBlockRules(root, listOf("hotspot-http", "hotspot-socks"), "192.168.43.1", 24)
            XrayConfigBuilder.applyRuSitesDirect(root, true)
            json = DnsConfigInjector.inject(root.toString(), EffectiveDns(emptyList(), emptyMap(), DnsConfigInjector.STRATEGY_IPV4))
        }
        val root = JSONObject(json)
        val r = rules(root)
        assertEquals(DnsConfigInjector.DNS_TAG, strings(r[0].optJSONArray("inboundTag")).single())
        val blocked = idx(root, RULE_TAG_RU_BLOCKED_PROXY)
        listOf(
            XrayConfigBuilder.RULE_TAG_HOTSPOT_SELF_BLOCK, XrayConfigBuilder.RULE_TAG_HOTSPOT_OFFNET_BLOCK,
            XrayConfigBuilder.RULE_TAG_LOCAL_BLOCK, XrayConfigBuilder.RULE_TAG_HOTSPOT_PRIVATE_BLOCK,
        ).forEach { t -> assertTrue(t, idx(root, t) in 0 until blocked) }
        ruTags.forEach { t -> assertEquals(1, r.count { it.optString("ruleTag") == t }) }
    }
}
