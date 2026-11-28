package com.myappvpn.data.geo

import com.myappvpn.data.model.EffectiveDns
import com.myappvpn.data.model.XrayDnsEntry
import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.util.DnsConfigInjector
import com.myappvpn.util.XrayConfigBuilder
import com.myappvpn.util.XrayTestFixtures
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The geo update validates downloaded files against [GeoDataSource.REQUIRED_GEOSITE_TAGS] /
 * [GeoDataSource.REQUIRED_GEOIP_TAGS]. A tag our routing uses but the list lacks would let an
 * update through that makes Xray refuse to start; a listed tag nobody uses could reject a good
 * update. So: collect every `geosite:` / `geoip:` reference from the configs the app really
 * generates (RU toggle on, every config shape) and require the lists to be exactly that set.
 */
class GeoTagsSyncTest {

    private val dns = EffectiveDns(
        servers = listOf(XrayDnsEntry("https://1.1.1.1/dns-query"), XrayDnsEntry("9.9.9.9")),
        hosts = emptyMap(),
        queryStrategy = DnsConfigInjector.STRATEGY_IPV4,
    )

    private fun prepare(json: String, ru: Boolean): String {
        val root = JSONObject(json)
        XrayConfigBuilder.applyTlsFragment(root, true)
        XrayConfigBuilder.applyRuSitesDirect(root, ru)
        XrayConfigBuilder.applyLocalBlockRules(root, listOf("hotspot-http"), "192.168.43.1", 24)
        return DnsConfigInjector.inject(root.toString(), dns)
    }

    private fun collect(v: Any?, geosite: MutableSet<String>, geoip: MutableSet<String>) {
        when (v) {
            is JSONObject -> v.keys().forEach { collect(v.opt(it), geosite, geoip) }
            is JSONArray -> for (i in 0 until v.length()) collect(v.opt(i), geosite, geoip)
            is String -> when {
                v.startsWith("geosite:") -> geosite += v.removePrefix("geosite:").lowercase()
                v.startsWith("geoip:") -> geoip += v.removePrefix("geoip:").removePrefix("!").lowercase()
                v.startsWith("ext:") -> error("ext: geo reference not covered by the validator: $v")
            }
        }
    }

    @Test
    fun requiredTagsEqualTagsUsedByRouting() {
        val x = XrayTestFixtures
        val links = listOf(x.REALITY_VISION, x.TLS_WS, x.XHTTP_EXTRA_LINK, x.GRPC_TLS, x.HY2_SALAMANDER,
            x.TROJAN_WS, x.SS_2022, x.PLAINTEXT_PRIVATE)
        val pool = links.map { VlessUriParser.parse(it) ?: error("unparseable: $it") }
        val configs = buildList {
            pool.forEach { add(XrayConfigBuilder.build(it)) }
            add(XrayConfigBuilder.buildBalancer(pool))
            add(XrayConfigBuilder.buildSocksChain(10808, 20808, "u", "p"))
            add(XrayConfigBuilder.buildBlackhole(10808))
        }
        val geosite = HashSet<String>()
        val geoip = HashSet<String>()
        for (ru in listOf(true, false)) configs.forEach { collect(JSONObject(prepare(it, ru)), geosite, geoip) }

        assertTrue("RU rules must be in the generated configs", "category-ru" in geosite && "ru" in geoip)
        assertEquals(geosite, GeoDataSource.REQUIRED_GEOSITE_TAGS.map { it.lowercase() }.toSet())
        assertEquals(geoip, GeoDataSource.REQUIRED_GEOIP_TAGS.map { it.lowercase() }.toSet())
    }
}
