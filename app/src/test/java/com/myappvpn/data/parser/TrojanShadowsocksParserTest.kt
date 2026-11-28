package com.myappvpn.data.parser

import com.myappvpn.data.model.VlessConfig
import com.myappvpn.util.ShadowsocksMethods
import com.myappvpn.util.XrayConfigBuilder
import com.myappvpn.util.XrayTestFixtures
import com.myappvpn.util.XrayTestFixtures.PBK
import com.myappvpn.util.XrayTestFixtures.PIN_A
import com.myappvpn.util.XrayTestFixtures.SS2022_KEY16
import com.myappvpn.util.XrayTestFixtures.SS2022_KEY32
import com.myappvpn.util.XrayTestFixtures.SS2022_KEY32B
import com.myappvpn.util.XrayTestFixtures.enc
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** trojan:// and ss:// share links → VlessConfig → Xray 26.11.9 outbounds (T9). */
class TrojanShadowsocksParserTest {

    private val x = XrayTestFixtures
    private fun p(uri: String) = VlessUriParser.parse(uri) ?: error("unparseable: $uri")
    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())
    private fun proxy(c: VlessConfig) = x.outbound(JSONObject(XrayConfigBuilder.build(c)), "proxy")

    // ── Trojan parsing ──

    @Test
    fun trojanDefaultsToTlsAndHostBecomesSni() {
        val c = p(x.TROJAN_WS)
        assertEquals(VlessConfig.PROTOCOL_TROJAN, c.protocol)
        assertEquals("p@ss", c.password)
        assertEquals("104.19.45.195", c.address)
        assertEquals(443, c.port)
        assertEquals("tls", c.security)
        assertEquals("ws", c.transport)
        assertEquals("cdn.example.com", c.host)            // `Host=` matched case-insensitively
        assertEquals("cdn.example.com", c.sni)             // no sni → first host
        assertEquals("ios", c.fingerprint)
        assertEquals("/?ed=2560", c.wsPath)
        assertEquals(listOf("http/1.1"), c.alpn)
        assertEquals("DE trojan", c.name)
    }

    @Test
    fun trojanPeerIsLegacySni() {
        assertEquals("real.example.com", p("trojan://pw@1.2.3.4:443?peer=real.example.com").sni)
        assertEquals("s.example.com", p("trojan://pw@1.2.3.4:443?sni=s.example.com&host=h.example.com&type=ws").sni)
    }

    @Test
    fun trojanUnencodedAtInPasswordSplitsAtLastAt() {
        val c = p("trojan://a@b@host.example.com:443#n")
        assertEquals("a@b", c.password)
        assertEquals("host.example.com", c.address)
    }

    @Test
    fun trojanRejectsMalformed() {
        assertNull(VlessUriParser.parse("trojan://@host.example.com:443"))          // empty password
        assertNull(VlessUriParser.parse("trojan://host.example.com:443"))           // no userinfo
        assertNull(VlessUriParser.parse("trojan://pw@host.example.com:99999"))      // bad port
        assertNull(VlessUriParser.parse("trojan://pw@host.example.com:443?type=quic"))      // removed transport
        assertNull(VlessUriParser.parse("trojan://pw@host.example.com:443?security=xtls"))  // unknown security
        assertNull(VlessUriParser.parse("trojan://pw@h.example.com:443?security=reality&type=ws&pbk=$PBK"))
        assertNull(VlessUriParser.parse("trojan://pw@h.example.com:443?security=reality&sid=ab")) // no pbk
    }

    @Test
    fun trojanPlaintextFollowsXrayRule() {
        // Xray 26.11.9: "trojan without TLS is prohibited unless the server address is a private IP".
        assertNull(VlessUriParser.parse(x.TROJAN_PLAIN_PUBLIC))
        assertEquals(XrayConfigBuilder.PLAINTEXT_TROJAN_ERROR, VlessUriParser.unsupportedReason(x.TROJAN_PLAIN_PUBLIC))
        val lan = p(x.TROJAN_PLAIN_PRIVATE)
        assertEquals("none", lan.security)
        assertEquals("none", proxy(lan).getJSONObject("streamSettings").getString("security"))
    }

    @Test
    fun trojanFlowIsDropped() {
        val c = p(x.TROJAN_REALITY)
        assertEquals("", c.flow)
        val o = proxy(c)
        val server = o.getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertFalse(server.has("flow"))
        assertEquals("reality", o.getJSONObject("streamSettings").getString("security"))
        assertEquals(PBK, o.getJSONObject("streamSettings").getJSONObject("realitySettings").getString("publicKey"))
    }

    @Test
    fun trojanSchemeIsCaseInsensitive() {
        assertTrue(VlessUriParser.isSupportedLink("TROJAN://pw@h.example.com:443"))
        assertNotNull(VlessUriParser.parse("Trojan://pw@h.example.com:443"))
    }

    // ── Trojan outbound ──

    @Test
    fun trojanOutboundShape() {
        val o = proxy(p(x.TROJAN_WS))
        assertEquals("trojan", o.getString("protocol"))
        val server = o.getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals("104.19.45.195", server.getString("address"))
        assertEquals(443, server.getInt("port"))
        assertEquals("p@ss", server.getString("password"))
        val ss = o.getJSONObject("streamSettings")
        assertEquals("ws", ss.getString("network"))
        assertEquals("tls", ss.getString("security"))
        assertEquals("cdn.example.com", ss.getJSONObject("tlsSettings").getString("serverName"))
        assertEquals("ios", ss.getJSONObject("tlsSettings").getString("fingerprint"))
        assertFalse(ss.getJSONObject("tlsSettings").has("allowInsecure"))
        assertEquals("cdn.example.com", ss.getJSONObject("wsSettings").getString("host"))
        assertEquals("/?ed=2560", ss.getJSONObject("wsSettings").getString("path"))
    }

    @Test
    fun trojanGrpcGetsVlessTransportParams() {
        val ss = proxy(p(x.TROJAN_GRPC)).getJSONObject("streamSettings")
        val g = ss.getJSONObject("grpcSettings")
        assertEquals("tsvc", g.getString("serviceName"))
        assertTrue(g.getBoolean("multiMode"))
        assertEquals("auth.example.org", g.getString("authority"))
        assertEquals(PIN_A, ss.getJSONObject("tlsSettings").getString("pinnedPeerCertSha256"))
    }

    @Test
    fun trojanGetsTlsFragmentButShadowsocksDoesNot() {
        val root = JSONObject(XrayConfigBuilder.buildBalancer(listOf(p(x.TROJAN_TCP), p(x.SS_AES))))
        assertEquals(1, XrayConfigBuilder.applyTlsFragment(root, true))
        assertEquals(1, x.fragmentMasks(x.outbound(root, "proxy-0")).size)
        assertFalse(x.outbound(root, "proxy-1").has("streamSettings"))
    }

    // ── Shadowsocks parsing ──

    @Test
    fun ssSip002Base64Url() {
        val c = p(x.SS_AEAD)
        assertEquals(VlessConfig.PROTOCOL_SHADOWSOCKS, c.protocol)
        assertEquals("chacha20-ietf-poly1305", c.ssMethod)
        assertEquals("s3cret", c.password)
        assertEquals("ss.example.com", c.address)
        assertEquals(8388, c.port)
        assertEquals("none", c.security)
        assertEquals("FR ss", c.name)
    }

    @Test
    fun ssPaddedAndLegacyFormsParseToSameServerAndIdentity() {
        val a = p(x.SS_AEAD)
        val b = p(x.SS_AEAD_PADDED)
        val legacy = p(x.SS_LEGACY)
        for (c in listOf(b, legacy)) {
            assertEquals(a.address, c.address)
            assertEquals(a.port, c.port)
            assertEquals(a.ssMethod, c.ssMethod)
            assertEquals(a.password, c.password)
        }
        val id = VlessUriParser.stableId(x.SS_AEAD)
        assertEquals(id, VlessUriParser.stableId(x.SS_AEAD_PADDED))
        assertEquals(id, VlessUriParser.stableId(x.SS_LEGACY))
        assertNotEquals(id, VlessUriParser.stableId(x.SS_AES))
    }

    @Test
    fun ssPasswordWithColonKeptWhole() {
        val c = p("ss://${b64("aes-128-gcm:pa:ss")}@h.example.com:1234")
        assertEquals("pa:ss", c.password)
    }

    @Test
    fun ssMethodsPerXray() {
        for (m in listOf("aes-128-gcm", "AES-256-GCM", "chacha20-poly1305", "chacha20-ietf-poly1305",
            "xchacha20-ietf-poly1305", "aead_aes_128_gcm")) {
            val c = VlessUriParser.parse("ss://${b64("$m:pw")}@h.example.com:1234")
            assertNotNull(m, c)
            assertEquals(m.lowercase(), c!!.ssMethod)
        }
        // Stream ciphers / none / plain: Xray "unknown cipher method" → whole config refused.
        for (m in listOf("aes-256-cfb", "rc4-md5", "none", "plain", "chacha20", "salsa20", "aes-128-ctr")) {
            assertNull(m, VlessUriParser.parse("ss://${b64("$m:pw")}@h.example.com:1234"))
        }
        assertNull(VlessUriParser.parse("ss://${b64("aes-128-gcm:")}@h.example.com:1234"))   // empty password
    }

    @Test
    fun ss2022KeysValidated() {
        assertEquals(SS2022_KEY16, p(x.SS_2022).password)
        assertEquals("2022-blake3-aes-128-gcm", p(x.SS_2022).ssMethod)
        assertEquals("$SS2022_KEY32:$SS2022_KEY32B", p(x.SS_2022_MULTI).password)
        assertEquals(SS2022_KEY32, p(x.SS_2022_CHACHA).password)
        // Wrong key length for the method (32-byte key on aes-128).
        assertNull(VlessUriParser.parse("ss://2022-blake3-aes-128-gcm:${enc(SS2022_KEY32)}@h.example.com:443"))
        // Not base64 and not 16 raw bytes.
        assertNull(VlessUriParser.parse("ss://2022-blake3-aes-128-gcm:short@h.example.com:443"))
        // chacha20 has no multi-user mode.
        assertNull(VlessUriParser.parse("ss://2022-blake3-chacha20-poly1305:${enc("$SS2022_KEY32:$SS2022_KEY32B")}@h.example.com:443"))
        // One bad key in the multi-user list → whole server dropped.
        assertNull(VlessUriParser.parse("ss://2022-blake3-aes-256-gcm:${enc("$SS2022_KEY32:bad")}@h.example.com:443"))
    }

    @Test
    fun ss2022LenientKeySpellingsNormalised() {
        val urlNoPad = SS2022_KEY32.replace('+', '-').replace('/', '_').trimEnd('=')
        assertEquals(SS2022_KEY32, ShadowsocksMethods.password("2022-blake3-aes-256-gcm", urlNoPad))
        // 16 raw bytes (Xray's raw-key fallback) stays as is.
        assertEquals("0123456789abcde!", ShadowsocksMethods.password("2022-blake3-aes-128-gcm", "0123456789abcde!"))
    }

    @Test
    fun ssPluginSkippedUnlessNone() {
        assertNull(VlessUriParser.parse(x.SS_PLUGIN))
        assertEquals(VlessUriParser.SS_PLUGIN_ERROR, VlessUriParser.unsupportedReason(x.SS_PLUGIN))
        assertNotNull(VlessUriParser.parse("ss://${b64("aes-128-gcm:pw")}@h.example.com:1234/?plugin=none#n"))
        assertNotNull(VlessUriParser.parse("ss://${b64("aes-128-gcm:pw")}@h.example.com:1234/?plugin=#n"))
        assertNull(VlessUriParser.parse("ss://${b64("aes-128-gcm:pw")}@h.example.com:1234/?plugin=obfs-local%3Bobfs%3Dhttp"))
    }

    @Test
    fun ssRejectsMalformed() {
        assertNull(VlessUriParser.parse("ss://!!!@h.example.com:1234"))           // userinfo not base64
        assertNull(VlessUriParser.parse("ss://${b64("aes-128-gcmpw")}@h.example.com:1234")) // no ':'
        assertNull(VlessUriParser.parse("ss://${b64("aes-128-gcm:pw")}@h.example.com:0"))
        assertNull(VlessUriParser.parse("ss://${b64("aes-128-gcm:pw")}"))         // legacy without host
        assertNull(VlessUriParser.parse("ss://"))
    }

    @Test
    fun ssIpv6Host() {
        val c = p("ss://${b64("aes-128-gcm:pw")}@[2001:db8::1]:8388#v6")
        assertEquals("2001:db8::1", c.address)
        assertEquals(8388, c.port)
    }

    // ── Shadowsocks outbound ──

    @Test
    fun ssOutboundShape() {
        val o = proxy(p(x.SS_2022_MULTI))
        assertEquals("shadowsocks", o.getString("protocol"))
        val s = o.getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals("ss22m.example.com", s.getString("address"))
        assertEquals(443, s.getInt("port"))
        assertEquals("2022-blake3-aes-256-gcm", s.getString("method"))
        assertEquals("$SS2022_KEY32:$SS2022_KEY32B", s.getString("password"))
        assertFalse(o.has("streamSettings"))
    }

    // ── Subscription / identity ──

    @Test
    fun subscriptionPicksUpTrojanAndSs() {
        val text = listOf(x.REALITY_VISION, x.TROJAN_WS, x.SS_AEAD, x.SS_PLUGIN, x.TROJAN_PLAIN_PUBLIC,
            "vmess://eyJ2IjoiMiJ9").joinToString("\n")
        val parsed = VlessUriParser.parseSubscription(text).map { it.first.protocol }
        assertEquals(listOf("vless", "trojan", "shadowsocks"), parsed)
        // A list with no vless:// at all is still recognised as literal links (no base64 attempt).
        // (Base64 bodies go through android.util.Base64 — stubbed in JVM tests.)
        val onlyNew = listOf(x.TROJAN_TCP, x.SS_AES).joinToString("\r\n")
        assertEquals(listOf("trojan", "shadowsocks"), VlessUriParser.parseSubscription(onlyNew).map { it.first.protocol })
    }

    @Test
    fun trojanIdentityIgnoresNameAndParamOrder() {
        val a = "trojan://pw@Host.Example.com:443?security=tls&type=ws&sni=s.example.com#one"
        val b = "trojan://pw@host.example.com:443?sni=s.example.com&type=ws&security=tls#two"
        assertEquals(VlessUriParser.stableId(a), VlessUriParser.stableId(b))
        assertNotEquals(VlessUriParser.stableId(a), VlessUriParser.stableId(a.replace("pw@", "pw2@")))
        // Never collides with a VLESS link of the same userinfo / host.
        assertNotEquals(VlessUriParser.stableId(a), VlessUriParser.stableId(a.replace("trojan://", "vless://")))
    }

    @Test
    fun serverProfileCarriesProtocol() {
        val sp = VlessUriParser.toServerProfile(p(x.TROJAN_WS), x.TROJAN_WS)
        assertEquals("trojan", sp.protocol)
        assertEquals("Trojan", sp.protocolLabel)
        assertEquals("tls", sp.security)
        assertFalse(sp.isHysteria2)                   // TCP-pinged like VLESS
        val ss = VlessUriParser.toServerProfile(p(x.SS_AEAD), x.SS_AEAD)
        assertEquals("SS", ss.protocolLabel)
        assertEquals("France", ss.country)
    }
}
