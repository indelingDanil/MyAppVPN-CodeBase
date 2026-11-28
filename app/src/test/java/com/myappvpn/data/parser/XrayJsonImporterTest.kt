package com.myappvpn.data.parser

import com.myappvpn.data.model.VlessConfig
import com.myappvpn.domain.devreport.ShareLinkSecrets
import com.myappvpn.util.XrayConfigBuilder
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
import com.myappvpn.util.XrayTestFixtures
import com.myappvpn.util.XrayTestFixtures.PBK
import com.myappvpn.util.XrayTestFixtures.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayJsonImporterTest {

    private fun import(body: Any): List<Pair<VlessConfig, String>> = VlessUriParser.parseSubscription(body.toString())
    private fun one(body: Any): Pair<VlessConfig, String> = import(body).single()
    private fun outbound(body: Any): JSONObject = JSONObject(one(body).second)

    // ── real-world shape ──

    @Test
    fun realProviderShape_plaintextVlessToPublicHost_isRejected() {
        // 3 configs (remarks/dns/routing/inbounds/outbounds), proxy = VLESS tcp security "none".
        val body = JSONArray()
            .put(fullConfig("🇳🇱 Netherlands", vlessOutbound("nl.example.com", plainTcpStream())))
            .put(fullConfig("🇩🇪 Germany", vlessOutbound("de.example.com", plainTcpStream())))
            .put(fullConfig("🇫🇮 Finland", vlessOutbound("203.0.113.40", plainTcpStream())))
        // Xray 26.11.9 refuses such an outbound (validateOutboundTransportSecurity) → 0 servers,
        // so hasSupportedServers stays false and the UA chain moves on / the source reports nothing.
        assertTrue(import(body).isEmpty())
    }

    @Test
    fun realProviderShape_withVlessEncryption_orPrivateIp_isAccepted() {
        val enc = XrayTestFixtures.ENC_X25519
        val body = JSONArray()
            .put(fullConfig("enc", vlessOutbound("nl.example.com", plainTcpStream(), encryption = enc)))
            .put(fullConfig("lan", vlessOutbound("192.168.1.10", plainTcpStream())))
        val r = import(body)
        assertEquals(listOf("enc", "lan"), r.map { it.first.name })
        assertEquals(enc, r[0].first.encryption)
        assertEquals("none", r[0].first.security)
    }

    @Test
    fun arrayOfConfigs_takesProxyOutbound_nameFromRemarks_ignoresProviderDnsRouting() {
        val body = JSONArray()
            .put(fullConfig("🇳🇱 NL reality", vlessOutbound("203.0.113.7", realityStream(), flow = "xtls-rprx-vision")))
            .put(fullConfig("🇩🇪 DE ws", vlessOutbound("ws.example.com", tlsWsStream())))
            .put(fullConfig("FI xhttp", vlessOutbound("198.51.100.20", xhttpRealityStream())))
        val r = import(body)
        assertEquals(3, r.size)
        val (c, json) = r[0]
        assertEquals("🇳🇱 NL reality", c.name)
        assertEquals("vless", c.protocol)
        assertEquals("203.0.113.7", c.address)
        assertEquals(443, c.port)
        assertEquals("tcp", c.transport)
        assertEquals("reality", c.security)
        assertEquals("xtls-rprx-vision", c.flow)
        assertEquals(json, c.rawOutbound)

        val o = JSONObject(json)
        assertFalse(o.has("tag"))
        assertFalse(o.has("mux"))                                 // whitelist: mux dropped
        val s = o.getJSONObject("streamSettings")
        assertFalse(s.has("sockopt"))                             // whitelist: sockopt dropped
        assertFalse(s.getJSONObject("realitySettings").has("show"))
        assertEquals(PBK, s.getJSONObject("realitySettings").getString("publicKey"))
        val user = o.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getJSONArray("users").getJSONObject(0)
        assertEquals(setOf("id", "encryption", "flow"), user.keys().asSequence().toSet())   // level / security dropped

        // ws: headers.Host → host; allowInsecure dropped; alpn kept.
        val ws = JSONObject(r[1].second).getJSONObject("streamSettings")
        assertEquals("cdn.example.com", ws.getJSONObject("wsSettings").getString("host"))
        assertEquals("/ws?ed=2048", ws.getJSONObject("wsSettings").getString("path"))
        assertFalse(ws.getJSONObject("tlsSettings").has("allowInsecure"))
        assertEquals("http/1.1", ws.getJSONObject("tlsSettings").getJSONArray("alpn").getString(0))

        // xhttp: top-level extra fields + nested extra merged and sanitized like the link `extra`.
        val xh = JSONObject(r[2].second).getJSONObject("streamSettings").getJSONObject("xhttpSettings")
        assertEquals("packet-up", xh.getString("mode"))
        val extra = xh.getJSONObject("extra")
        assertEquals("500000-1000000", extra.getString("scMaxEachPostBytes"))
        assertTrue(extra.getBoolean("noGRPCHeader"))
        assertFalse(extra.has("xPaddingBytes"))
        assertFalse(extra.getJSONObject("headers").has("Host"))
    }

    @Test
    fun proxyTag_preferred_elseFirstSupportedOutbound() {
        val cfg = fullConfig("x", JSONObject().put("tag", "direct-first").put("protocol", "freedom"),
            vlessOutbound("a.example.com", tlsWsStream("a.example.com"), tag = "other"),
            vlessOutbound("b.example.com", tlsWsStream("b.example.com"), tag = "proxy"))
        assertEquals("b.example.com", one(cfg).first.address)
        val noProxyTag = fullConfig("x", vlessOutbound("a.example.com", tlsWsStream("a.example.com"), tag = "out"))
        assertEquals("a.example.com", one(noProxyTag).first.address)
        // sing-box style ("type" instead of "protocol") → nothing usable
        val singBox = JSONObject().put("outbounds", JSONArray().put(JSONObject().put("type", "vless").put("server", "a")))
        assertTrue(import(singBox).isEmpty())
    }

    @Test
    fun singleConfigObject_singleOutbound_andArrayOfOutbounds() {
        val ob = vlessOutbound("203.0.113.7", realityStream())
        assertEquals("203.0.113.7", one(fullConfig("one", ob)).first.address)
        assertEquals("203.0.113.7", one(ob).first.address)
        val arr = JSONArray().put(ob).put(trojanOutbound("t.example.com", tlsWsStream("t.example.com")))
        assertEquals(listOf("vless", "trojan"), import(arr).map { it.first.protocol })
        // BOM + whitespace tolerated
        assertEquals(1, VlessUriParser.parseSubscription("﻿\n  " + ob.toString()).size)
    }

    @Test
    fun flatVlessSettings_supported() {
        val ob = JSONObject().put("protocol", "vless")
            .put("settings", JSONObject().put("address", "203.0.113.7").put("port", 443)
                .put("id", UUID).put("encryption", "none").put("flow", "xtls-rprx-vision"))
            .put("streamSettings", realityStream())
        val c = one(ob).first
        assertEquals("xtls-rprx-vision", c.flow)
        assertEquals(UUID, c.uuid)
    }

    // ── dialerProxy ──

    @Test
    fun dialerProxy_toFreedomFragment_becomesFinalmaskFragment() {
        val stream = realityStream().put("sockopt", JSONObject().put("dialerProxy", "fragment"))
        val cfg = fullConfig("frag", vlessOutbound("203.0.113.7", stream), fragmentFreedom())
        val s = outbound(cfg).getJSONObject("streamSettings")
        assertFalse(s.has("sockopt"))
        val mask = s.getJSONObject("finalmask").getJSONArray("tcp").getJSONObject(0)
        assertEquals("fragment", mask.getString("type"))
        val st = mask.getJSONObject("settings")
        assertEquals("tlshello", st.getString("packets"))
        assertEquals("100-200", st.getString("length"))
        assertEquals("10-20", st.getString("delay"))   // freedom `interval` → mask `delay`
        assertFalse(st.has("interval"))
    }

    @Test
    fun dialerProxy_toProxyChain_isDropped_serverDialedDirectly() {
        val chained = vlessOutbound("hop.example.com", tlsWsStream("hop.example.com"), tag = "chain-hop")
        val stream = tlsWsStream().put("sockopt", JSONObject().put("dialerProxy", "chain-hop"))
        val o = outbound(fullConfig("chain", vlessOutbound("ws.example.com", stream), chained))
        val s = o.getJSONObject("streamSettings")
        assertFalse(s.has("sockopt"))
        assertFalse(s.has("finalmask"))
        assertEquals("ws.example.com",
            o.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getString("address"))
        // dangling dialerProxy (no such outbound) → simply dropped
        val dangling = tlsWsStream().put("sockopt", JSONObject().put("dialerProxy", "missing"))
        assertFalse(outbound(fullConfig("d", vlessOutbound("ws.example.com", dangling)))
            .getJSONObject("streamSettings").has("sockopt"))
    }

    @Test
    fun dialerProxy_invalidFragment_dropped_notFatal() {
        val bad = JSONObject().put("tag", "fragment").put("protocol", "freedom")
            .put("settings", JSONObject().put("fragment", JSONObject().put("packets", "tlshello").put("length", "0-10")))
        val stream = realityStream().put("sockopt", JSONObject().put("dialerProxy", "fragment"))
        val s = outbound(fullConfig("f", vlessOutbound("203.0.113.7", stream), bad)).getJSONObject("streamSettings")
        assertFalse(s.has("finalmask"))
    }

    // ── other protocols ──

    @Test
    fun trojan_tlsAccepted_plaintextPublicRejected_flowRejected() {
        val ok = one(trojanOutbound("t.example.com", tlsWsStream("t.example.com")))
        assertEquals("trojan", ok.first.protocol)
        val srv = JSONObject(ok.second).getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals(setOf("address", "port", "password"), srv.keys().asSequence().toSet())
        assertTrue(import(trojanOutbound("t.example.com", plainTcpStream())).isEmpty())
        assertEquals(1, import(trojanOutbound("10.0.0.5", plainTcpStream())).size)   // private IP: Xray allows
        val withFlow = trojanOutbound("t.example.com", tlsWsStream("t.example.com"))
        withFlow.getJSONObject("settings").getJSONArray("servers").getJSONObject(0).put("flow", "xtls-rprx-direct")
        assertTrue(import(withFlow).isEmpty())
        assertTrue(import(trojanOutbound("t.example.com", tlsWsStream("t.example.com"), password = "")).isEmpty())
    }

    @Test
    fun shadowsocks_methods() {
        val ok = one(ssOutbound("203.0.113.8", "chacha20-ietf-poly1305", "pw"))
        assertEquals("shadowsocks", ok.first.protocol)
        assertEquals("none", ok.first.security)   // plaintext stream is fine for SS (own AEAD)
        val srv = JSONObject(ok.second).getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertFalse(srv.has("uot"))
        assertEquals(1, import(ssOutbound("203.0.113.8", "2022-blake3-aes-256-gcm", SS2022_KEY)).size)
        assertTrue(import(ssOutbound("203.0.113.8", "2022-blake3-aes-256-gcm", "short")).isEmpty())
        assertTrue(import(ssOutbound("203.0.113.8", "2022-blake3-chacha20-poly1305", "$SS2022_KEY:$SS2022_KEY")).isEmpty())
        assertTrue(import(ssOutbound("203.0.113.8", "none", "pw")).isEmpty())
        assertTrue(import(ssOutbound("203.0.113.8", "aes-256-cfb", "pw")).isEmpty())
        assertTrue(import(ssOutbound("203.0.113.8", "aes-128-gcm", "")).isEmpty())
    }

    @Test
    fun vmess_securityNormalised_alterIdDropped() {
        val o = outbound(vmessOutbound("v.example.com", tlsWsStream("v.example.com"), security = "none"))
        val user = o.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getJSONArray("users").getJSONObject(0)
        assertEquals("auto", user.getString("security"))
        assertFalse(user.has("alterId"))
        // VMess without TLS is allowed by Xray (own encryption)
        assertEquals(1, import(vmessOutbound("203.0.113.9", plainTcpStream())).size)
    }

    @Test
    fun hysteria2_viaLinkParser() {
        val (c, json) = one(hysteriaOutbound("hy.example.com"))
        assertTrue(c.isHysteria2)
        assertEquals("hy-auth-secret", c.hyAuth)
        assertEquals("obfs-pw", c.hyObfsPassword)
        assertEquals("bbr", c.hyCongestion)
        val s = JSONObject(json).getJSONObject("streamSettings")
        assertEquals("hysteria", s.getString("network"))
        assertEquals("salamander", s.getJSONObject("finalmask").getJSONArray("udp").getJSONObject(0).getString("type"))
        assertTrue(import(hysteriaOutbound("hy.example.com", version = 1)).isEmpty())
        val paired = hysteriaOutbound("hy.example.com")
        paired.getJSONObject("streamSettings").getJSONObject("finalmask").getJSONArray("udp")
            .put(JSONObject().put("type", "xdns").put("settings", JSONObject()))
        assertTrue(import(paired).isEmpty())   // server-paired mask we can't pass → unusable
    }

    // ── rejects (same rules as links) ──

    @Test
    fun rejects() {
        // REALITY with a bad public key / bad shortId
        assertTrue(import(vlessOutbound("203.0.113.7", realityStream(pbk = "short"))).isEmpty())
        val badSid = realityStream().also { it.getJSONObject("realitySettings").put("shortId", "xyz") }
        assertTrue(import(vlessOutbound("203.0.113.7", badSid)).isEmpty())
        // REALITY on ws (Xray: only raw / xhttp / gRPC)
        val realityWs = realityStream().put("network", "ws")
        assertTrue(import(vlessOutbound("203.0.113.7", realityWs)).isEmpty())
        // removed transports
        for (net in listOf("quic", "h2", "http", "domainsocket")) {
            assertTrue(net, import(vlessOutbound("203.0.113.7", tlsWsStream().put("network", net))).isEmpty())
        }
        // ids Xray's uuid.ParseString refuses (31 chars / > 36 chars)
        assertTrue(import(vlessOutbound("203.0.113.7", realityStream(), id = "a".repeat(31))).isEmpty())
        assertTrue(import(vlessOutbound("203.0.113.7", realityStream(), id = "a".repeat(40))).isEmpty())
        assertEquals(1, import(vlessOutbound("203.0.113.7", realityStream(), id = "short-id")).size)
        // unknown flow / bad encryption
        assertTrue(import(vlessOutbound("203.0.113.7", realityStream(), flow = "xtls-rprx-direct")).isEmpty())
        assertTrue(import(vlessOutbound("203.0.113.7", plainTcpStream(), encryption = "mlkem768x25519plus.bad")).isEmpty())
        // bad address / port
        assertTrue(import(vlessOutbound("bad host", realityStream())).isEmpty())
        val badPort = vlessOutbound("203.0.113.7", realityStream())
        badPort.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).put("port", 70000)
        assertTrue(import(badPort).isEmpty())
        // unsupported finalmask (server-paired) → rejected, like a link `fm`
        val paired = realityStream().put("finalmask", JSONObject().put("tcp",
            JSONArray().put(JSONObject().put("type", "sudoku").put("settings", JSONObject()))))
        assertTrue(import(vlessOutbound("203.0.113.7", paired)).isEmpty())
        // tcp header other than http/none
        val weird = plainTcpStream().put("security", "tls").put("tlsSettings", JSONObject().put("serverName", "a.b"))
        weird.getJSONObject("tcpSettings").getJSONObject("header").put("type", "srtp")
        assertTrue(import(vlessOutbound("203.0.113.7", weird)).isEmpty())
        // garbage / not JSON
        assertTrue(XrayJsonImporter.parseSubscription("[1, \"x\", null]").isEmpty())
        assertTrue(XrayJsonImporter.parseSubscription("{broken").isEmpty())
    }

    @Test
    fun oneBadEntry_doesNotKillOthers() {
        val body = JSONArray()
            .put(fullConfig("bad", vlessOutbound("nl.example.com", plainTcpStream())))
            .put(fullConfig("good", vlessOutbound("203.0.113.7", realityStream())))
            .put("not an object")
        assertEquals(listOf("good"), import(body).map { it.first.name })
    }

    // ── storage / identity ──

    @Test
    fun stored_reparses_toSameOutbound_andProfileFields() {
        val bodies = listOf(
            vlessOutbound("203.0.113.7", realityStream(), flow = "xtls-rprx-vision"),
            vlessOutbound("ws.example.com", tlsWsStream()),
            vlessOutbound("198.51.100.20", xhttpRealityStream()),
            trojanOutbound("t.example.com", tlsWsStream("t.example.com")),
            ssOutbound("203.0.113.8", "2022-blake3-aes-256-gcm", SS2022_KEY),
            vmessOutbound("v.example.com", tlsWsStream("v.example.com")),
            hysteriaOutbound("hy.example.com"),
            fullConfig("frag", vlessOutbound("203.0.113.7",
                realityStream().put("sockopt", JSONObject().put("dialerProxy", "fragment"))), fragmentFreedom()),
        )
        for (b in bodies) {
            val (c, stored) = one(b)
            val again = VlessUriParser.parse(stored)
            assertNotNull(stored, again)
            assertEquals("idempotent: $stored", stored, again!!.rawOutbound)
            val p = VlessUriParser.toServerProfile(c, stored)
            assertEquals(stored, p.vlessUri)
            assertEquals(c.address, p.address)
            assertEquals(c.port, p.port)
            assertEquals(c.protocol, p.protocol)
            assertEquals(c.transport, p.transport)
            assertEquals(c.security, p.security)
            assertEquals(VlessUriParser.stableId(stored), p.id)
        }
        assertEquals("hysteria2", VlessUriParser.toServerProfile(one(bodies[6]).first, one(bodies[6]).second).protocol)
    }

    @Test
    fun identity_ignoresRemarksAndKeyOrder_differsFromOtherServers() {
        val a = one(fullConfig("name A", vlessOutbound("203.0.113.7", realityStream())))
        val b = one(fullConfig("name B", vlessOutbound("203.0.113.7", realityStream())))
        assertEquals(VlessUriParser.stableId(a.second), VlessUriParser.stableId(b.second))
        val reordered = JSONObject(a.second).toString(4)   // whitespace / order differ
        assertEquals(VlessUriParser.stableId(a.second), VlessUriParser.stableId(reordered))
        val other = one(vlessOutbound("203.0.113.8", realityStream()))
        assertNotEquals(VlessUriParser.stableId(a.second), VlessUriParser.stableId(other.second))
        // Duplicate outbounds inside one body → one server after the repository's distinctBy(id).
        val dup = import(JSONArray().put(fullConfig("1", vlessOutbound("203.0.113.7", realityStream())))
            .put(fullConfig("2", vlessOutbound("203.0.113.7", realityStream()))))
        assertEquals(1, dup.map { VlessUriParser.toServerProfile(it.first, it.second) }.distinctBy { it.id }.size)
    }

    @Test
    fun storedOutbound_tamperedInDb_isRevalidated() {
        val (_, stored) = one(vlessOutbound("203.0.113.7", realityStream()))
        val tampered = JSONObject(stored)
        tampered.getJSONObject("streamSettings").put("security", "none")
        assertNull(VlessUriParser.parse(tampered.toString()))   // now plaintext to a public IP
    }

    @Test
    fun linksStillParse_andMixedBodiesNotMistakenForJson() {
        assertEquals(1, VlessUriParser.parseSubscription(XrayTestFixtures.REALITY_VISION).size)
        assertTrue(XrayJsonImporter.looksLikeJson("  [{}]"))
        assertFalse(XrayJsonImporter.looksLikeJson("vless://x"))
    }

    // ── builder passthrough ──

    @Test
    fun builder_usesRawOutbound_retagged_andDpiFragmentApplies() {
        val json = one(vlessOutbound("ws.example.com", tlsWsStream())).first
        val link = VlessUriParser.parse(XrayTestFixtures.REALITY_VISION)!!
        val root = JSONObject(XrayConfigBuilder.buildBalancer(listOf(link, json)))
        val outs = root.getJSONArray("outbounds")
        assertEquals("proxy-0", outs.getJSONObject(0).getString("tag"))
        val raw = outs.getJSONObject(1)
        assertEquals("proxy-1", raw.getString("tag"))
        assertEquals(JSONObject(json.rawOutbound).put("tag", "proxy-1").toString(), raw.toString())

        assertEquals(2, XrayConfigBuilder.applyTlsFragment(root, true))
        assertEquals("fragment", root.getJSONArray("outbounds").getJSONObject(1).getJSONObject("streamSettings")
            .getJSONObject("finalmask").getJSONArray("tcp").getJSONObject(0).getString("type"))
        XrayConfigBuilder.applyTlsFragment(root, false)
        assertFalse(root.getJSONArray("outbounds").getJSONObject(1).getJSONObject("streamSettings").has("finalmask"))
    }

    @Test
    fun builder_providerFragmentNotStackedWithOurs() {
        val stream = realityStream().put("sockopt", JSONObject().put("dialerProxy", "fragment"))
        val c = one(fullConfig("f", vlessOutbound("203.0.113.7", stream), fragmentFreedom(length = "50-100"))).first   // ≠ our 100-200 mask
        val root = JSONObject(XrayConfigBuilder.build(c))
        XrayConfigBuilder.applyTlsFragment(root, true)
        val tcp = root.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
            .getJSONObject("finalmask").getJSONArray("tcp")
        assertEquals(1, tcp.length())
        XrayConfigBuilder.applyTlsFragment(root, false)   // provider's own mask survives "off"
        assertEquals(1, root.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
            .getJSONObject("finalmask").getJSONArray("tcp").length())
    }

    @Test(expected = IllegalArgumentException::class)
    fun builder_lastGuard_plaintextRawOutbound() {
        val c = one(vlessOutbound("192.168.1.10", plainTcpStream())).first
        XrayConfigBuilder.build(c.copy(address = "8.8.8.8"))
    }

    // ── dev report redaction ──

    @Test
    fun devReportSecrets_fromStoredJson() {
        val (_, stored) = one(trojanOutbound("t.example.com", tlsWsStream("cdn.t.example.com"), password = "tr-pass-123"))
        val ex = ShareLinkSecrets.extract(stored)
        assertTrue(ex.hosts.containsAll(setOf("t.example.com", "cdn.t.example.com")))
        assertTrue("tr-pass-123" in ex.secrets)
        val (_, v) = one(vlessOutbound("203.0.113.7", realityStream()))
        val ev = ShareLinkSecrets.extract(v)
        assertTrue(UUID in ev.secrets)
        assertTrue(PBK in ev.secrets)
        assertTrue("6ba85179e30d4fc2" in ev.secrets)
    }

    // ── unified with the trojan:// / ss:// links (T9) ──

    @Test
    fun jsonServers_shareLinkProtocolConstants_labels_andRawOutboundWins() {
        val body = JSONArray()
            .put(fullConfig("t", trojanOutbound("t.example.com", tlsWsStream("t.example.com"))))
            .put(fullConfig("s", ssOutbound("203.0.113.10", "AES-128-GCM", "pw")))
            .put(fullConfig("v", vmessOutbound("v.example.com", tlsWsStream("v.example.com"))))
            .put(fullConfig("h", hysteriaOutbound("hy.example.com")))
        val r = import(body)
        assertEquals(
            listOf(VlessConfig.PROTOCOL_TROJAN, VlessConfig.PROTOCOL_SHADOWSOCKS, VlessConfig.PROTOCOL_VMESS, VlessConfig.PROTOCOL_HYSTERIA2),
            r.map { it.first.protocol },
        )
        val profiles = r.map { (c, raw) -> VlessUriParser.toServerProfile(c, raw) }
        assertEquals(listOf("Trojan", "SS", "VMess", "Hysteria2"), profiles.map { it.protocolLabel })

        val trojan = VlessUriParser.parse(profiles[0].vlessUri)!!
        assertTrue(trojan.isTrojan && trojan.rawOutbound.isNotEmpty())
        assertEquals("tr-pass-123", trojan.password)
        val ss = VlessUriParser.parse(profiles[1].vlessUri)!!
        assertTrue(ss.isShadowsocks)
        assertEquals("aes-128-gcm", ss.ssMethod)   // lowercased like ss:// links
        assertEquals("pw", ss.password)
        // rawOutbound takes precedence over the per-protocol builders: emitted as is, retagged.
        for (c in listOf(trojan, ss)) {
            val out = XrayConfigBuilder.buildProxyOutbound(c, "proxy-7")
            val expected = JSONObject(c.rawOutbound).put("tag", "proxy-7")
            assertEquals(expected.toString(), out.toString())
        }
        // One plaintext rule for links and JSON: trojan rejected, SS / VMess never.
        assertTrue(import(trojanOutbound("t2.example.com", plainTcpStream())).isEmpty())
        assertTrue(XrayConfigBuilder.isRejectedPlaintextVless(VlessUriParser.parse("trojan://pw@192.168.1.20:80?security=none")!!.copy(address = "8.8.8.8")))
        assertFalse(XrayConfigBuilder.isRejectedPlaintextVless(ss))
    }
}
