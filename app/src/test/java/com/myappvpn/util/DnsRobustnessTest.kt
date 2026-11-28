package com.myappvpn.util

import com.myappvpn.data.model.DnsPresets
import com.myappvpn.data.model.EffectiveDns
import com.myappvpn.data.model.XrayDnsEntry
import com.myappvpn.data.parser.VlessUriParser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T6: parallel DoH + timeouts + serve-stale + plain-DNS fallback, and inbound sniffing. */
class DnsRobustnessTest {

    private fun single() = XrayConfigBuilder.build(VlessUriParser.parse(XrayTestFixtures.REALITY_VISION)!!)
    private fun balancer() = XrayConfigBuilder.buildBalancer(
        listOf(XrayTestFixtures.REALITY_VISION, XrayTestFixtures.HY2_PLAIN).map { VlessUriParser.parse(it)!! }
    )
    private fun openFlux() = XrayConfigBuilder.buildSocksChain(10808, 20808, "u", "p")

    private fun servers(root: JSONObject): List<JSONObject> {
        val arr = root.getJSONObject("dns").getJSONArray("servers")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    private fun rules(root: JSONObject): List<JSONObject> {
        val arr = root.getJSONObject("routing").getJSONArray("rules")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    private fun strings(arr: JSONArray) = (0 until arr.length()).map { arr.getString(it) }

    private val defaultAddresses = DnsPresets.DEFAULT_SERVERS + DnsConfigInjector.PLAIN_FALLBACK_SERVERS

    /**
     * Every server has the same Xray policy key (infra/conf/dns.go buildPolicyID: clientIp,
     * skipFallback, queryStrategy, tag, domains, expectedIPs, expectIPs, unexpectedIPs) → one group.
     */
    private fun assertMergedGroup(s: List<JSONObject>) {
        val policyKeys = listOf("clientIp", "skipFallback", "queryStrategy", "tag", "domains", "expectedIPs", "expectIPs")
        s.forEach { o ->
            policyKeys.forEach { k -> assertFalse("$k on ${o.getString("address")}", o.has(k)) }
            assertEquals(DnsConfigInjector.BOGUS_ANSWER_IPS, strings(o.getJSONArray("unexpectedIPs")))
            assertEquals(3000, o.getInt("timeoutMs"))
        }
    }

    @Test
    fun defaultList_hasThreeIpDoh_plusPlainFallback_inOneGroup() {
        assertEquals(
            listOf("https://1.1.1.1/dns-query", "https://8.8.8.8/dns-query", "https://9.9.9.9/dns-query"),
            DnsPresets.DEFAULT_SERVERS,
        )
        val root = JSONObject(DnsConfigInjector.inject(single(), emptyList(), emptyMap(), "UseIPv4"))
        val dns = root.getJSONObject("dns")
        val s = servers(root)
        assertEquals(defaultAddresses, s.map { it.getString("address") })
        assertMergedGroup(s)
        s.forEach { assertFalse(it.has("port")) }
        assertTrue(dns.getBoolean("enableParallelQuery"))
        assertTrue(dns.getBoolean("serveStale"))
        assertEquals(86400, dns.getInt("serveExpiredTTL"))
        assertEquals("UseIPv4", dns.getString("queryStrategy"))
        assertEquals("dns-internal", dns.getString("tag"))
        assertFalse(dns.has("disableFallback"))
        assertFalse(dns.has("hosts"))
    }

    @Test
    fun templates_carryTheDefaultDnsBlock() {
        for (cfg in listOf(single(), balancer())) {
            val root = JSONObject(cfg)
            assertEquals(defaultAddresses, servers(root).map { it.getString("address") })
            assertEquals("dns-internal", strings(rules(root)[0].getJSONArray("inboundTag")).single())
        }
        // OpenFlux: DoH only (bridge = TCP CONNECT 80/443), resolver → "proxy".
        val of = JSONObject(openFlux())
        assertEquals(DnsPresets.DEFAULT_SERVERS, servers(of).map { it.getString("address") })
        assertEquals("proxy", rules(of)[0].getString("outboundTag"))
    }

    @Test
    fun userDohOnlyList_getsFallback_mixedListDoesNot() {
        val dohOnly = EffectiveDns(
            listOf(XrayDnsEntry("https://dns.adguard-dns.com/dns-query"), XrayDnsEntry("https://1.1.1.1/dns-query")),
            mapOf("dns.adguard-dns.com" to listOf("94.140.14.14", "94.140.15.15")),
            "UseIP",
        )
        val a = JSONObject(DnsConfigInjector.inject(single(), dohOnly))
        assertEquals(
            listOf("https://dns.adguard-dns.com/dns-query", "https://1.1.1.1/dns-query") +
                DnsConfigInjector.PLAIN_FALLBACK_SERVERS,
            servers(a).map { it.getString("address") },
        )
        assertEquals("UseIP", a.getJSONObject("dns").getString("queryStrategy"))
        assertTrue(a.getJSONObject("dns").getJSONObject("hosts").has("dns.adguard-dns.com"))
        // User's own DoH (AdGuard = filtering): fallback stays a separate LAST group (explicit tag),
        // DoH entries untouched (no tag, no unexpectedIPs, 2000 ms).
        val sa = servers(a)
        sa.forEach { assertEquals(2000, it.getInt("timeoutMs")); assertFalse(it.has("unexpectedIPs")) }
        sa.take(2).forEach { assertFalse(it.has("tag")) }
        sa.drop(2).forEach { assertEquals("dns-internal", it.getString("tag")) }

        // A user list made only of built-in default DoH entries behaves like the default: one group.
        val subset = JSONObject(DnsConfigInjector.inject(single(),
            EffectiveDns(listOf(XrayDnsEntry("https://1.1.1.1/dns-query")), emptyMap(), "UseIPv4")))
        assertEquals(listOf("https://1.1.1.1/dns-query") + DnsConfigInjector.PLAIN_FALLBACK_SERVERS,
            servers(subset).map { it.getString("address") })
        assertMergedGroup(servers(subset))

        val mixed = EffectiveDns(
            listOf(XrayDnsEntry("https://1.1.1.1/dns-query"), XrayDnsEntry("9.9.9.9"), XrayDnsEntry("94.140.14.14", 5353)),
            emptyMap(), "UseIPv4",
        )
        val b = JSONObject(DnsConfigInjector.inject(single(), mixed))
        val s = servers(b)
        assertEquals(listOf("https://1.1.1.1/dns-query", "9.9.9.9", "94.140.14.14"), s.map { it.getString("address") })
        assertEquals(5353, s[2].getInt("port"))
        s.forEach { assertEquals(2000, it.getInt("timeoutMs")); assertFalse(it.has("tag")) }

        // tcp:// is a plain (non-DoH) server the user chose → no fallback.
        val tcp = JSONObject(DnsConfigInjector.inject(single(), listOf("tcp://1.1.1.1"), emptyMap(), "UseIPv4"))
        assertEquals(listOf("tcp://1.1.1.1"), servers(tcp).map { it.getString("address") })
    }

    @Test
    fun openFlux_neverGetsPlainFallback() {
        val userDns = EffectiveDns(listOf(XrayDnsEntry("8.8.8.8"), XrayDnsEntry("https://9.9.9.9/dns-query")), emptyMap(), "UseIPv4")
        val restricted = DnsConfigInjector.restrictToDoh443(userDns)
        val root = JSONObject(DnsConfigInjector.inject(openFlux(), restricted))
        assertEquals(listOf("https://9.9.9.9/dns-query"), servers(root).map { it.getString("address") })
        // Everything dropped → default DoH, still no plain servers.
        val none = DnsConfigInjector.restrictToDoh443(EffectiveDns(listOf(XrayDnsEntry("1.1.1.1")), emptyMap(), "UseIPv4"))
        val root2 = JSONObject(DnsConfigInjector.inject(openFlux(), none))
        assertEquals(DnsPresets.DEFAULT_SERVERS, servers(root2).map { it.getString("address") })
        // No race with plain servers there → plain DoH entries, the usual 2000 ms, no filter.
        servers(root2).forEach { assertEquals(2000, it.getInt("timeoutMs")); assertFalse(it.has("unexpectedIPs")) }
    }

    @Test
    fun balancer_resolverRuleUsesBalancer_andFallbackIsPresent() {
        val root = JSONObject(DnsConfigInjector.inject(balancer(), emptyList(), emptyMap(), "UseIPv4"))
        assertEquals("balancer", rules(root)[0].getString("balancerTag"))
        assertEquals(defaultAddresses, servers(root).map { it.getString("address") })
    }

    @Test
    fun ruleOrder_dnsInternal_thenHijack_thenPrivateDirect() {
        val base = JSONObject(single())
        XrayConfigBuilder.applyLocalBlockRules(base)
        val root = JSONObject(DnsConfigInjector.inject(base.toString(), DnsConfigInjector.run {
            EffectiveDns(emptyList(), emptyMap(), STRATEGY_IPV4)
        }))
        val r = rules(root)
        val iDns = r.indexOfFirst { it.has("inboundTag") && strings(it.getJSONArray("inboundTag")) == listOf("dns-internal") }
        val iHijack = r.indexOfFirst { it.optInt("port", -1) == 53 && it.optString("outboundTag") == "dns-out" }
        val iPrivate = r.indexOfFirst { it.optString("outboundTag") == "direct" &&
            it.has("ip") && strings(it.getJSONArray("ip")) == listOf("geoip:private") }
        assertEquals(0, iDns)
        assertTrue(iHijack in 1 until iPrivate)
        assertEquals(1, r.count { it.has("inboundTag") && strings(it.getJSONArray("inboundTag")).contains("dns-internal") })
        // dns-out still answers A/AAAA only.
        val dnsOut = XrayTestFixtures.outbound(root, "dns-out").getJSONObject("settings").getJSONArray("rules")
        assertEquals("1,28", dnsOut.getJSONObject(0).getString("qType"))
    }

    @Test
    fun inject_isIdempotent_noDuplicatedFallback() {
        val once = DnsConfigInjector.inject(single(), emptyList(), emptyMap(), "UseIPv4")
        val twice = JSONObject(DnsConfigInjector.inject(once, emptyList(), emptyMap(), "UseIPv4"))
        assertEquals(defaultAddresses, servers(twice).map { it.getString("address") })
        assertMergedGroup(servers(twice))
        assertMergedGroup(servers(JSONObject(DnsConfigInjector.inject(balancer(), emptyList(), emptyMap(), "UseIPv4"))))
    }

    @Test
    fun sniffing_onProxyInbounds_overridesDestination_exceptPrivate() {
        for (cfg in listOf(single(), balancer(), openFlux())) {
            val root = JSONObject(cfg)
            val ins = root.getJSONArray("inbounds")
            val socks = (0 until ins.length()).map { ins.getJSONObject(it) }.first { it.getString("tag") == "socks" }
            val sn = socks.getJSONObject("sniffing")
            assertTrue(sn.getBoolean("enabled"))
            assertFalse(sn.getBoolean("routeOnly"))
            assertEquals(listOf("http", "tls", "quic"), strings(sn.getJSONArray("destOverride")))
            val excludedIps = strings(sn.getJSONArray("ipsExcluded"))
            assertTrue("geoip:private" in excludedIps)
            assertTrue(excludedIps.containsAll(XrayConfigBuilder.LOCAL_BLOCK_IPS))
            assertTrue("courier.push.apple.com" in strings(sn.getJSONArray("domainsExcluded")))
            assertFalse(sn.has("metadataOnly"))
            // API inbound (balancer) is never sniffed.
            (0 until ins.length()).map { ins.getJSONObject(it) }.filter { it.getString("tag") == "api" }
                .forEach { assertNull(it.optJSONObject("sniffing")) }
        }
        // Kill-switch blackhole: nothing to route → no sniffing.
        val bh = JSONObject(XrayConfigBuilder.buildBlackhole(10808)).getJSONArray("inbounds").getJSONObject(0)
        assertFalse(bh.has("sniffing"))
    }
}
