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
        val balancer = XrayConfigBuilder.buildBalancer(pool,
            hints = XrayConfigBuilder.BalancerHints(fallbackIndex = 2, verifiedIndices = setOf(0, 2, 5)))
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

        // Share-link params (discussion #716): one single config each + all of them in one balancer.
        val params = listOf(
            "24_vless_encryption_plain" to x.VLESS_ENC_PLAIN,
            "25_vless_encryption_reality_pqv" to x.VLESS_ENC_REALITY,
            "26_tls_pcs_vcn_ech" to x.TLS_PCS_VCN_ECH,
            "27_grpc_authority_multi" to x.GRPC_AUTHORITY_MULTI,
            "28_kcp_seed_header" to x.KCP_SEED_HEADER,
            "29_kcp_private_bare" to x.KCP_PRIVATE_PLAIN,
            "30_ws_fm_fragments" to x.TLS_FM,
            "31_xhttp_new_fields_download" to x.XHTTP_NEW_FIELDS,
        )
        for ((name, uri) in params) dump(name, prepare(XrayConfigBuilder.build(p(uri)), fragment = true, withDns = false))
        val all = (pool + params.map { p(it.second) })
        dump("32_balancer_all_params", prepare(XrayConfigBuilder.buildBalancer(all), fragment = false, withDns = false))
        dump("33_balancer_all_params_fragment_dns", prepare(XrayConfigBuilder.buildBalancer(all), fragment = true, withDns = true))

        // Trojan / Shadowsocks (T9): singles + everything in one balancer.
        val t9 = listOf(
            "40_trojan_ws_default_tls" to x.TROJAN_WS,
            "41_trojan_tcp" to x.TROJAN_TCP,
            "42_trojan_grpc_pcs" to x.TROJAN_GRPC,
            "43_trojan_reality" to x.TROJAN_REALITY,
            "44_trojan_xhttp_fm" to x.TROJAN_XHTTP_FM,
            "45_trojan_plain_private" to x.TROJAN_PLAIN_PRIVATE,
            "46_ss_aead" to x.SS_AEAD,
            "47_ss_legacy" to x.SS_LEGACY,
            "48_ss_aes" to x.SS_AES,
            "49_ss_2022" to x.SS_2022,
            "50_ss_2022_multi" to x.SS_2022_MULTI,
            "51_ss_2022_chacha" to x.SS_2022_CHACHA,
        )
        for ((name, uri) in t9) dump(name, prepare(XrayConfigBuilder.build(p(uri)), fragment = true, withDns = true))
        val mixed = all + t9.map { p(it.second) }
        dump("52_balancer_all_protocols", prepare(XrayConfigBuilder.buildBalancer(mixed), fragment = false, withDns = false))
        dump("53_balancer_all_protocols_fragment_dns", prepare(XrayConfigBuilder.buildBalancer(mixed), fragment = true, withDns = true))

        // T14: a subscription with links Xray would refuse (malformed id, 31-byte id) and an unknown
        // xhttp mode — the bad ones are filtered / the mode falls back, so the Auto config still starts.
        val dirty = listOf(x.REALITY_VISION, x.BAD_UUID, x.ID_31_BYTES, x.SHORT_TEXT_ID, x.XHTTP_BAD_MODE, x.TLS_WS)
            .joinToString("\n")
        val dirtyPool = VlessUriParser.parseSubscription(dirty).map { it.first }
        assertTrue(dirtyPool.size == 4)
        dump("54_balancer_bad_links_filtered", prepare(XrayConfigBuilder.buildBalancer(dirtyPool), fragment = false, withDns = true))
        dump("55_single_xhttp_bad_mode_auto", prepare(XrayConfigBuilder.build(p(x.XHTTP_BAD_MODE)), fragment = false, withDns = false))
    }

    /**
     * Real-list check (skipped unless MYAPPVPN_SUB_FILE points to a subscription text file, e.g. the
     * published vless.txt): prints how many links parse and dumps ONE balancer config built from all
     * of them (with / without fragment) — `xray run -test` on it catches any single bad outbound.
     */
    @Test
    fun dumpSubscriptionPool() {
        val path = System.getenv("MYAPPVPN_SUB_FILE")?.takeIf { it.isNotBlank() } ?: return
        val text = File(path).readText()
        val links = text.lines().map { it.trim() }.filter { VlessUriParser.isSupportedLink(it) }
        val parsed = VlessUriParser.parseSubscription(text)
        val ids = parsed.map { VlessUriParser.stableId(it.second) }.toSet()
        println("SUBPOOL links=${links.size} parsed=${parsed.size} uniqueIds=${ids.size}")
        File(outDir, "subscription_rejected.txt").writeText(
            (links.toSet() - parsed.map { it.second }.toSet()).joinToString("\n"))
        val balancer = XrayConfigBuilder.buildBalancer(parsed.map { it.first })
        dump("90_subscription_pool", prepare(balancer, fragment = false, withDns = false))
        dump("91_subscription_pool_fragment_dns", prepare(balancer, fragment = true, withDns = true))
    }
}
