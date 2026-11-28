package com.myappvpn.util

import com.myappvpn.data.model.VlessConfig
import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.util.XrayTestFixtures.ENC_MLKEM
import com.myappvpn.util.XrayTestFixtures.ENC_X25519
import com.myappvpn.util.XrayTestFixtures.PIN_A
import com.myappvpn.util.XrayTestFixtures.PQV
import com.myappvpn.util.XrayTestFixtures.fragmentMasks
import com.myappvpn.util.XrayTestFixtures.outbound
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Share-link params (discussion #716) → Xray 26.11.9 JSON. */
class XrayConfigBuilderParamsTest {

    private fun cfg(uri: String): VlessConfig = VlessUriParser.parse(uri) ?: error("unparseable: $uri")
    private fun proxy(uri: String): JSONObject = outbound(JSONObject(XrayConfigBuilder.build(cfg(uri))), "proxy")
    private fun user(o: JSONObject) = o.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
        .getJSONArray("users").getJSONObject(0)
    private fun stream(o: JSONObject) = o.getJSONObject("streamSettings")

    @Test
    fun encryption_goesToUser_andPlaintextWithEncryptionIsBuilt() {
        val o = proxy(XrayTestFixtures.VLESS_ENC_PLAIN)
        assertEquals(ENC_MLKEM, user(o).getString("encryption"))
        assertEquals("none", stream(o).getString("security"))
        assertEquals(ENC_X25519, user(proxy(XrayTestFixtures.VLESS_ENC_REALITY)).getString("encryption"))
        assertEquals("none", user(proxy(XrayTestFixtures.REALITY_VISION)).getString("encryption"))
    }

    @Test
    fun isRejectedPlaintextVless_exemptsEncryption() {
        val c = VlessConfig(uuid = "u", address = "8.8.8.8", port = 80, security = "none")
        assertTrue(XrayConfigBuilder.isRejectedPlaintextVless(c))
        assertFalse(XrayConfigBuilder.isRejectedPlaintextVless(c.copy(encryption = ENC_X25519)))
    }

    @Test
    fun tls_pcsVcnEch_noAllowInsecure() {
        val tls = stream(proxy(XrayTestFixtures.TLS_PCS_VCN_ECH)).getJSONObject("tlsSettings")
        assertEquals("$PIN_A,${"cd".repeat(32)}", tls.getString("pinnedPeerCertSha256"))
        assertEquals("tls.example.com,*.example.net", tls.getString("verifyPeerCertByName"))
        assertTrue(tls.getString("echConfigList").startsWith("AGL+DQ"))
        assertFalse(tls.has("allowInsecure"))
        // nothing set when the link carries nothing
        val plain = stream(proxy(XrayTestFixtures.TLS_WS)).getJSONObject("tlsSettings")
        for (k in listOf("pinnedPeerCertSha256", "verifyPeerCertByName", "echConfigList")) assertFalse(k, plain.has(k))
    }

    @Test
    fun reality_mldsa65Verify() {
        val r = stream(proxy(XrayTestFixtures.VLESS_ENC_REALITY)).getJSONObject("realitySettings")
        assertEquals(PQV, r.getString("mldsa65Verify"))
        assertFalse(stream(proxy(XrayTestFixtures.REALITY_VISION)).getJSONObject("realitySettings").has("mldsa65Verify"))
    }

    @Test
    fun grpc_authorityAndMultiMode() {
        val g = stream(proxy(XrayTestFixtures.GRPC_AUTHORITY_MULTI)).getJSONObject("grpcSettings")
        assertEquals("grpc-auth.example.net", g.getString("authority"))
        assertTrue(g.getBoolean("multiMode"))
        val g2 = stream(proxy(XrayTestFixtures.GRPC_TLS)).getJSONObject("grpcSettings")
        assertFalse(g2.has("authority"))
        assertFalse(g2.getBoolean("multiMode"))
    }

    @Test
    fun kcp_settingsAndLegacyMasks() {
        val s = stream(proxy(XrayTestFixtures.KCP_SEED_HEADER))
        assertEquals("kcp", s.getString("network"))
        assertEquals(1350, s.getJSONObject("kcpSettings").getInt("mtu"))
        assertEquals(20, s.getJSONObject("kcpSettings").getInt("tti"))
        val udp = s.getJSONObject("finalmask").getJSONArray("udp")
        assertEquals(2, udp.length())
        assertEquals("kcpseed", udp.getJSONObject(0).getJSONObject("settings").getString("value"))
        assertEquals("wechat", udp.getJSONObject(1).getJSONObject("settings").getString("header"))
        // no seed / header → one bare mkcp-legacy ("original" obfuscation of pre-finalmask servers)
        val bare = stream(proxy(XrayTestFixtures.KCP_PRIVATE_PLAIN))
        val u2 = bare.getJSONObject("finalmask").getJSONArray("udp")
        assertEquals(1, u2.length())
        assertFalse(u2.getJSONObject(0).has("settings"))
        assertEquals(0, bare.getJSONObject("kcpSettings").length())
    }

    @Test
    fun fm_keptAndMergedWithDpiFragmentWithoutDuplicates() {
        val root = JSONObject(XrayConfigBuilder.build(cfg(XrayTestFixtures.TLS_FM)))
        assertEquals(2, fragmentMasks(outbound(root, "proxy")).size)
        // Link already fragments the ClientHello → ours isn't stacked, but the outbound counts.
        assertEquals(1, XrayConfigBuilder.applyTlsFragment(root, true))
        assertEquals(2, fragmentMasks(outbound(root, "proxy")).size)
        // Off → the link's own masks stay.
        XrayConfigBuilder.applyTlsFragment(root, false)
        assertEquals(2, fragmentMasks(outbound(root, "proxy")).size)
    }

    @Test
    fun fm_withoutHelloFragment_getsOursAppended_andOffRemovesOnlyOurs() {
        val fm = """{"tcp":[{"type":"fragment","settings":{"packets":"1-3","length":"1-5"}}]}"""
        val uri = XrayTestFixtures.TLS_WS.replace("#", "&fm=${XrayTestFixtures.enc(fm)}#")
        val root = JSONObject(XrayConfigBuilder.build(cfg(uri)))
        XrayConfigBuilder.applyTlsFragment(root, true)
        XrayConfigBuilder.applyTlsFragment(root, true)
        val masks = fragmentMasks(outbound(root, "proxy"))
        assertEquals(2, masks.size)
        assertEquals("tlshello", masks[1].getJSONObject("settings").getString("packets"))
        XrayConfigBuilder.applyTlsFragment(root, false)
        val left = fragmentMasks(outbound(root, "proxy"))
        assertEquals(1, left.size)
        assertEquals("1-3", left[0].getJSONObject("settings").getString("packets"))
    }

    @Test
    fun xhttp_newExtraFields_andDownloadSettingsWhitelisted() {
        val x = stream(proxy(XrayTestFixtures.XHTTP_NEW_FIELDS)).getJSONObject("xhttpSettings")
        val e = x.getJSONObject("extra")
        assertTrue(e.getBoolean("xPaddingObfsMode"))
        assertEquals("pad", e.getString("xPaddingKey"))
        assertEquals("X-Pad", e.getString("xPaddingHeader"))
        assertEquals("header", e.getString("xPaddingPlacement"))
        assertEquals("tokenish", e.getString("xPaddingMethod"))
        assertEquals("PUT", e.getString("uplinkHTTPMethod"))
        assertEquals("query", e.getString("sessionIDPlacement"))
        assertEquals("sid", e.getString("sessionIDKey"))
        assertEquals("Base62", e.getString("sessionIDTable"))
        assertEquals("8-12", e.getString("sessionIDLength"))
        assertEquals("header", e.getString("seqPlacement"))
        assertEquals("X-Seq", e.getString("seqKey"))
        assertEquals("header", e.getString("uplinkDataPlacement"))   // packet-up → allowed
        assertEquals("X-Data", e.getString("uplinkDataKey"))
        assertFalse(e.has("bogus"))
        val d = e.getJSONObject("downloadSettings")
        assertEquals("dl.example.com", d.getString("address"))
        assertEquals(443, d.getInt("port"))
        assertEquals("xhttp", d.getString("network"))
        assertFalse(d.has("sockopt"))
        assertFalse(d.getJSONObject("tlsSettings").has("allowInsecure"))
        assertEquals("firefox", d.getJSONObject("tlsSettings").getString("fingerprint"))
        val dx = d.getJSONObject("xhttpSettings")
        assertEquals("/dl", dx.getString("path"))
        assertFalse(dx.has("xPaddingBytes"))       // "0" → cannot be disabled → dropped
        assertFalse(dx.has("downloadSettings"))    // no nesting
    }

    @Test
    fun xhttp_packetUpOnlyOptions_droppedInOtherModes() {
        val e = XrayJsonSanitizer.xhttpExtra(JSONObject(
            """{"uplinkHTTPMethod":"GET","uplinkDataPlacement":"cookie","sessionIDTable":"hex","sessionIDLength":"2",
               "xPaddingPlacement":"nowhere","downloadSettings":{"address":"a.example","port":443,"security":"tls"}}"""),
            mode = "stream-one")
        assertFalse(e.has("uplinkHTTPMethod"))
        assertFalse(e.has("uplinkDataPlacement"))
        assertFalse(e.has("sessionIDTable"))       // 16^2 ids < 2^31
        assertFalse(e.has("xPaddingPlacement"))
        assertFalse(e.has("downloadSettings"))     // not in stream-one
        val e2 = XrayJsonSanitizer.xhttpExtra(JSONObject(
            """{"downloadSettings":{"address":"a.example","port":443,"security":"none"}}"""), mode = "auto")
        assertFalse(e2.has("downloadSettings"))    // plaintext downlink never
        val e3 = XrayJsonSanitizer.xhttpExtra(JSONObject(
            """{"downloadSettings":{"port":443,"security":"tls"}}"""), mode = "auto")
        assertFalse(e3.has("downloadSettings"))    // no address → Xray would panic
    }

    @Test
    fun fragmentSanitizer_rules() {
        fun f(s: String) = XrayJsonSanitizer.fragment(JSONObject(s))
        assertTrue(f("""{"packets":"tlshello","length":"100-200","delay":"10-20"}""") != null)
        assertTrue(f("""{"packets":"tlshello"}""") == null)                       // length missing → min 0
        assertTrue(f("""{"packets":"tlshello","lengths":["5","0"]}""") == null)   // last min 0
        assertTrue(f("""{"packets":"tlshello","lengths":["0","5"]}""") != null)
        assertTrue(f("""{"packets":"x","length":"5"}""") == null)
        assertTrue(f("""{"packets":"1-3","length":"5","maxSplit":"a"}""") == null)
    }
}
