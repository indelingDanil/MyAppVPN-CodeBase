package com.myappvpn.util

import com.myappvpn.data.model.EffectiveDns
import com.myappvpn.data.model.XrayDnsEntry
import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.util.XrayTestFixtures.outbound
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DnsConfigInjectorTest {

    private val dns = EffectiveDns(
        servers = listOf(XrayDnsEntry("https://1.1.1.1/dns-query"), XrayDnsEntry("9.9.9.9", 5353)),
        hosts = mapOf("dns.example" to listOf("1.2.3.4")),
        queryStrategy = DnsConfigInjector.STRATEGY_IPV4,
    )

    @Test
    fun dnsOut_usesRules_notLegacyNonIPQuery() {
        val base = XrayConfigBuilder.build(VlessUriParser.parse(XrayTestFixtures.REALITY_VISION)!!)
        val root = JSONObject(DnsConfigInjector.inject(base, dns))
        val settings = outbound(root, "dns-out").getJSONObject("settings")
        assertFalse(settings.has("nonIPQuery"))
        assertFalse(settings.has("blockTypes"))
        val rules = settings.getJSONArray("rules")
        assertEquals(2, rules.length())
        assertEquals("hijack", rules.getJSONObject(0).getString("action"))
        assertEquals("1,28", rules.getJSONObject(0).getString("qType"))
        assertEquals("return", rules.getJSONObject(1).getString("action"))
        assertEquals(5, rules.getJSONObject(1).getInt("rCode"))
        assertFalse(rules.getJSONObject(1).has("qType"))
    }

    @Test
    fun legacyNonIPQueryIsReplaced_andInjectIsIdempotent() {
        val base = JSONObject(XrayConfigBuilder.build(VlessUriParser.parse(XrayTestFixtures.TLS_WS)!!))
        outbound(base, "dns-out").put("settings", JSONObject().put("nonIPQuery", "reject"))
        val once = DnsConfigInjector.inject(base.toString(), dns)
        val twice = JSONObject(DnsConfigInjector.inject(once, dns))
        val settings = outbound(twice, "dns-out").getJSONObject("settings")
        assertFalse(settings.has("nonIPQuery"))
        assertEquals(2, settings.getJSONArray("rules").length())
        // dns-internal rule appears exactly once, first.
        val rules = twice.getJSONObject("routing").getJSONArray("rules")
        assertEquals("dns-internal", rules.getJSONObject(0).getJSONArray("inboundTag").getString(0))
        assertEquals(1, (0 until rules.length()).count { rules.getJSONObject(it).has("inboundTag") &&
            rules.getJSONObject(it).getJSONArray("inboundTag").getString(0) == "dns-internal" })
    }
}
