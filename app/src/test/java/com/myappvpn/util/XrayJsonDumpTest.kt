package com.myappvpn.util

import com.myappvpn.data.model.EffectiveDns
import com.myappvpn.data.model.XrayDnsEntry
import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.util.XrayJsonFixtures.SS2022_KEY
import com.myappvpn.util.XrayJsonFixtures.fragmentFreedom
import com.myappvpn.util.XrayJsonFixtures.fullConfig
import com.myappvpn.util.XrayJsonFixtures.hysteriaOutbound
import com.myappvpn.util.XrayJsonFixtures.plainTcpStream
import com.myappvpn.util.XrayJsonFixtures.realityStream
import com.myappvpn.util.XrayJsonFixtures.ssOutbound
import com.myappvpn.util.XrayJsonFixtures.tlsWsStream
import com.myappvpn.util.XrayJsonFixtures.trojanOutbound
import com.myappvpn.util.XrayJsonFixtures.vlessOutbound
import com.myappvpn.util.XrayJsonFixtures.vmessOutbound
import com.myappvpn.util.XrayJsonFixtures.xhttpRealityStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Configs with servers imported from an Xray-JSON subscription (alone and mixed with link-based
 * servers in one Auto balancer) → app/build/xray-configs/4nn_*.json / 6x_*.json for `xray run -test`.
 * Mirrors MyVpnService.prepareConfig's JSON steps like XrayConfigDumpTest.
 */
class XrayJsonDumpTest {

    private val outDir = File("build/xray-configs").apply { mkdirs() }

    private fun prepare(json: String, fragment: Boolean, withDns: Boolean): String {
        val root = JSONObject(json)
        XrayConfigBuilder.applyTlsFragment(root, fragment)
        XrayConfigBuilder.applyLocalBlockRules(root)
        val rendered = root.toString(2)
        if (!withDns) return rendered
        val dns = EffectiveDns(
            listOf(XrayDnsEntry("https://1.1.1.1/dns-query"), XrayDnsEntry("9.9.9.9")),
            emptyMap(), DnsConfigInjector.STRATEGY_IP,
        )
        return DnsConfigInjector.inject(rendered, dns)
    }

    private fun dump(name: String, json: String) = File(outDir, "$name.json").writeText(json)

    @Test
    fun dumpJsonImportConfigs() {
        // A Remnawave-style subscription body: every protocol the importer takes, plus entries that
        // must be rejected (plaintext VLESS to a public host = the real provider's shape).
        val body = JSONArray()
            .put(fullConfig("NL reality vision", vlessOutbound("203.0.113.7", realityStream(), flow = "xtls-rprx-vision")))
            .put(fullConfig("DE ws tls", vlessOutbound("ws.example.com", tlsWsStream())))
            .put(fullConfig("FI xhttp reality", vlessOutbound("198.51.100.20", xhttpRealityStream())))
            .put(fullConfig("SE frag", vlessOutbound("203.0.113.9",
                realityStream().put("sockopt", JSONObject().put("dialerProxy", "fragment"))), fragmentFreedom()))
            .put(fullConfig("trojan", trojanOutbound("t.example.com", tlsWsStream("t.example.com"))))
            .put(fullConfig("ss2022", ssOutbound("203.0.113.8", "2022-blake3-aes-256-gcm", SS2022_KEY)))
            .put(fullConfig("ss aead", ssOutbound("203.0.113.10", "aes-128-gcm", "pw")))
            .put(fullConfig("vmess", vmessOutbound("v.example.com", tlsWsStream("v.example.com"))))
            .put(fullConfig("vmess plain", vmessOutbound("203.0.113.11", plainTcpStream())))
            .put(fullConfig("hy2", hysteriaOutbound("hy.example.com")))
            .put(fullConfig("lan plain", vlessOutbound("192.168.1.10", plainTcpStream())))
            .put(fullConfig("enc plain", vlessOutbound("nl.example.com", plainTcpStream(), encryption = XrayTestFixtures.ENC_X25519)))
            .put(fullConfig("REJECT plain public", vlessOutbound("nl.example.com", plainTcpStream())))
            .put(fullConfig("REJECT trojan plain", trojanOutbound("t2.example.com", plainTcpStream())))
        val imported = VlessUriParser.parseSubscription(body.toString())
        assertEquals(12, imported.size)

        // Through the DB round trip (vlessUri = stored outbound JSON) exactly like the app does.
        val json = imported.map { (c, raw) ->
            VlessUriParser.parse(VlessUriParser.toServerProfile(c, raw).vlessUri) ?: error("unparseable stored ${c.name}")
        }
        json.forEachIndexed { i, c ->
            dump("4%02d_json_single_${c.protocol}_${c.transport}".format(i),
                prepare(XrayConfigBuilder.build(c), fragment = true, withDns = false))
        }

        val x = XrayTestFixtures
        val links = listOf(
            x.REALITY_VISION, x.TLS_WS, x.XHTTP_EXTRA_LINK, x.GRPC_TLS, x.HY2_SALAMANDER, x.TLS_FM,
            x.TROJAN_WS, x.TROJAN_REALITY, x.SS_AEAD, x.SS_2022_MULTI,   // T9 links next to the JSON servers
        )
            .map { VlessUriParser.parse(it) ?: error("link") }
        val mixed = XrayConfigBuilder.buildBalancer(links + json)
        dump("60_balancer_links_and_json", prepare(mixed, fragment = false, withDns = false))
        dump("61_balancer_links_and_json_fragment_dns", prepare(mixed, fragment = true, withDns = true))
    }
}
