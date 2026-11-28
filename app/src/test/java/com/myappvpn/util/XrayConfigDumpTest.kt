package com.myappvpn.util

import com.myappvpn.data.model.EffectiveDns
import com.myappvpn.data.model.XrayDnsEntry
import com.myappvpn.data.parser.VlessUriParser
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Writes the configs the app generates (single / balancer / Hysteria2 / fragment / DNS / OpenFlux)
 * to app/build/xray-configs/, so they can be checked with the real core:
 * `xray run -test -c app/build/xray-configs/<name>.json`. Mirrors MyVpnService.prepareConfig's
 * JSON steps (fragment → local block rules → DNS inject); ports / auth are left as templates.
 */
class XrayConfigDumpTest {

    private val outDir = File("build/xray-configs").apply { mkdirs() }
    private fun p(uri: String) = VlessUriParser.parse(uri) ?: error("unparseable: $uri")

    private val dns = EffectiveDns(
        servers = listOf(
            XrayDnsEntry("https://1.1.1.1/dns-query"),
            XrayDnsEntry("https://dns.google/dns-query"),
            XrayDnsEntry("9.9.9.9"),
            XrayDnsEntry("94.140.14.14", 5353),
        ),
        hosts = mapOf("dns.google" to listOf("8.8.8.8", "8.8.4.4")),
        queryStrategy = DnsConfigInjector.STRATEGY_IP,
    )

    private fun prepare(
        json: String, fragment: Boolean, withDns: Boolean, openFlux: Boolean = false, ruSites: Boolean = false,
    ): String {
        val root = JSONObject(json)
        XrayConfigBuilder.applyTlsFragment(root, fragment && !openFlux)
        XrayConfigBuilder.applyRuSitesDirect(root, ruSites && !openFlux)
        XrayConfigBuilder.applyLocalBlockRules(root)
        val rendered = root.toString(2)
        if (!withDns) return rendered
        val d = if (openFlux) DnsConfigInjector.restrictToDoh443(dns) else dns
        return DnsConfigInjector.inject(rendered, d)
    }

    private fun dump(name: String, json: String) {
        JSONObject(json)   // valid JSON
        File(outDir, "$name.json").writeText(json)
    }

    @Test
    fun dumpConfigs() {
        val x = XrayTestFixtures
        dump("01_single_reality_vision", prepare(XrayConfigBuilder.build(p(x.REALITY_VISION)), fragment = false, withDns = false))
        dump("02_single_tls_ws", prepare(XrayConfigBuilder.build(p(x.TLS_WS)), fragment = false, withDns = false))
        dump("03_single_xhttp_extra", prepare(XrayConfigBuilder.build(p(x.XHTTP_EXTRA_LINK)), fragment = false, withDns = false))
        dump("04_single_hy2_salamander_quic", prepare(XrayConfigBuilder.build(p(x.HY2_SALAMANDER)), fragment = false, withDns = false))
        dump("05_single_hy2_quic_only", prepare(XrayConfigBuilder.build(p(x.HY2_QUIC_ONLY)), fragment = true, withDns = false))
        dump("06_single_reality_fragment", prepare(XrayConfigBuilder.build(p(x.REALITY_VISION)), fragment = true, withDns = false))
        dump("07_single_xhttp_fragment_dns", prepare(XrayConfigBuilder.build(p(x.XHTTP_EXTRA_LINK)), fragment = true, withDns = true))

        val pool = listOf(x.REALITY_VISION, x.TLS_WS, x.XHTTP_EXTRA_LINK, x.XHTTP_REALITY, x.GRPC_TLS,
            x.HY2_SALAMANDER, x.HY2_PLAIN, x.HY2_QUIC_ONLY, x.PLAINTEXT_PRIVATE, x.PLAINTEXT_PUBLIC)
            .mapNotNull { VlessUriParser.parse(it) }
        assertTrue(pool.size == 9)   // the public plaintext server is filtered out
        val balancer = XrayConfigBuilder.buildBalancer(pool)
        dump("08_balancer_mixed", prepare(balancer, fragment = false, withDns = false))
        dump("09_balancer_mixed_fragment", prepare(balancer, fragment = true, withDns = false))
        dump("10_balancer_fragment_dns", prepare(balancer, fragment = true, withDns = true))
        dump("11_single_reality_dns", prepare(XrayConfigBuilder.build(p(x.REALITY_VISION)), fragment = false, withDns = true))

        val of = XrayConfigBuilder.buildSocksChain(10808, 20808, "bridge-user", "bridge-pass")
        dump("12_openflux_fragment_pref_on_dns", prepare(of, fragment = true, withDns = true, openFlux = true))
        dump("13_blackhole", prepare(XrayConfigBuilder.buildBlackhole(10808), fragment = true, withDns = false))

        // Default DNS (parallel DoH ×3 + plain-UDP fallback group) and a DoH-only user list.
        val defaultDns = EffectiveDns(emptyList(), emptyMap(), DnsConfigInjector.STRATEGY_IPV4)
        val dohOnly = EffectiveDns(
            listOf(XrayDnsEntry("https://dns.adguard-dns.com/dns-query"), XrayDnsEntry("https://9.9.9.9/dns-query")),
            mapOf("dns.adguard-dns.com" to listOf("94.140.14.14", "94.140.15.15")),
            DnsConfigInjector.STRATEGY_IP,
        )
        dump("14_single_default_dns", DnsConfigInjector.inject(prepare(XrayConfigBuilder.build(p(x.TLS_WS)), false, false), defaultDns))
        dump("15_balancer_doh_only_dns", DnsConfigInjector.inject(prepare(balancer, false, false), dohOnly))
        dump("16_openflux_default_dns", DnsConfigInjector.inject(
            prepare(of, fragment = false, withDns = false, openFlux = true), DnsConfigInjector.restrictToDoh443(defaultDns)))

        // Hotspot inbounds as MyVpnService.rewriteLocalPorts adds them (sniffing included).
        val hs = JSONObject(XrayConfigBuilder.build(p(x.REALITY_VISION)))
        hs.getJSONArray("inbounds").put(JSONObject()
            .put("tag", "hotspot-http").put("port", 18080).put("listen", "192.168.43.1").put("protocol", "http")
            .put("sniffing", XrayConfigBuilder.sniffing())
            .put("settings", JSONObject().put("allowTransparent", false)))
        hs.getJSONArray("inbounds").put(JSONObject()
            .put("tag", "hotspot-socks").put("port", 11080).put("listen", "192.168.43.1").put("protocol", "socks")
            .put("sniffing", XrayConfigBuilder.sniffing())
            .put("settings", JSONObject().put("auth", "password").put("udp", true).put("ip", "192.168.43.1")
                .put("accounts", org.json.JSONArray().put(JSONObject().put("user", "u").put("pass", "p")))))
        XrayConfigBuilder.applyLocalBlockRules(hs, listOf("hotspot-http", "hotspot-socks"), "192.168.43.1", 24)
        dump("17_single_hotspot_default_dns", DnsConfigInjector.inject(hs.toString(), defaultDns))

        // "Российские приложения без VPN" on: Russian sites / geoip:ru → direct (geosite tags must
        // exist in the bundled geosite.dat, or Xray refuses the config).
        dump("18_single_ru_sites_dns", prepare(XrayConfigBuilder.build(p(x.REALITY_VISION)), fragment = false, withDns = true, ruSites = true))
        dump("19_balancer_ru_sites_fragment_dns", prepare(balancer, fragment = true, withDns = true, ruSites = true))
        val hsRu = JSONObject(hs.toString())
        XrayConfigBuilder.applyRuSitesDirect(hsRu, true)
        dump("20_single_hotspot_ru_sites_default_dns", DnsConfigInjector.inject(hsRu.toString(), defaultDns))
    }
}
