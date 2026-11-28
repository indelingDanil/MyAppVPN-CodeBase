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

    private fun prepare(json: String, fragment: Boolean, withDns: Boolean, openFlux: Boolean = false): String {
        val root = JSONObject(json)
        XrayConfigBuilder.applyTlsFragment(root, fragment && !openFlux)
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

        // Share-link params (discussion #716): one single config each + all of them in one balancer.
        val params = listOf(
            "14_vless_encryption_plain" to x.VLESS_ENC_PLAIN,
            "15_vless_encryption_reality_pqv" to x.VLESS_ENC_REALITY,
            "16_tls_pcs_vcn_ech" to x.TLS_PCS_VCN_ECH,
            "17_grpc_authority_multi" to x.GRPC_AUTHORITY_MULTI,
            "18_kcp_seed_header" to x.KCP_SEED_HEADER,
            "19_kcp_private_bare" to x.KCP_PRIVATE_PLAIN,
            "20_ws_fm_fragments" to x.TLS_FM,
            "21_xhttp_new_fields_download" to x.XHTTP_NEW_FIELDS,
        )
        for ((name, uri) in params) dump(name, prepare(XrayConfigBuilder.build(p(uri)), fragment = true, withDns = false))
        val all = (pool + params.map { p(it.second) })
        dump("22_balancer_all_params", prepare(XrayConfigBuilder.buildBalancer(all), fragment = false, withDns = false))
        dump("23_balancer_all_params_fragment_dns", prepare(XrayConfigBuilder.buildBalancer(all), fragment = true, withDns = true))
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
