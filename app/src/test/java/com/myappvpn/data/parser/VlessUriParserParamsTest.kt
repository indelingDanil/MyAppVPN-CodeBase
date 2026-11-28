package com.myappvpn.data.parser

import com.myappvpn.util.XrayTestFixtures
import com.myappvpn.util.XrayTestFixtures.ENC_MLKEM
import com.myappvpn.util.XrayTestFixtures.ENC_X25519
import com.myappvpn.util.XrayTestFixtures.MLKEM_KEY
import com.myappvpn.util.XrayTestFixtures.PBK
import com.myappvpn.util.XrayTestFixtures.PIN_A
import com.myappvpn.util.XrayTestFixtures.PQV
import com.myappvpn.util.XrayTestFixtures.UUID
import com.myappvpn.util.XrayTestFixtures.X25519_KEY
import com.myappvpn.util.XrayTestFixtures.enc
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Share-link params of the XTLS standard (discussion #716) → validated VlessConfig fields. */
class VlessUriParserParamsTest {

    private fun tls(extra: String) =
        "vless://$UUID@t.example.com:443?security=tls&sni=t.example.com&type=tcp$extra#t"
    private fun reality(extra: String, type: String = "tcp") =
        "vless://$UUID@203.0.113.9:443?security=reality&sni=www.apple.com&pbk=$PBK&sid=ab&type=$type$extra#r"
    private fun p(uri: String) = VlessUriParser.parse(uri)

    // ── encryption ──

    @Test
    fun encryption_absentOrNone() {
        assertEquals("none", p(tls(""))!!.encryption)
        assertEquals("none", p(tls("&encryption=none"))!!.encryption)
        assertEquals("none", p(tls("&encryption="))!!.encryption)
    }

    @Test
    fun encryption_validMlkemValuesPassUnchanged() {
        assertEquals(ENC_X25519, p(tls("&encryption=${enc(ENC_X25519)}"))!!.encryption)
        assertEquals(ENC_MLKEM, p(tls("&encryption=${enc(ENC_MLKEM)}"))!!.encryption)
        val random1rtt = "mlkem768x25519plus.random.1rtt.$X25519_KEY.$MLKEM_KEY"
        assertEquals(random1rtt, p(tls("&encryption=$random1rtt"))!!.encryption)
    }

    @Test
    fun encryption_invalid_dropsServer() {
        val bad = listOf(
            "aes-128-gcm", "auto", "zero",
            "mlkem768x25519plus.native.0rtt",                       // no key
            "mlkem768x25519plus.native.2rtt.$X25519_KEY",           // bad rtt
            "mlkem768x25519plus.plain.0rtt.$X25519_KEY",            // bad xor mode
            "mlkem768.native.0rtt.$X25519_KEY",                     // bad prefix
            "mlkem768x25519plus.native.0rtt.${X25519_KEY}AAAA",     // 35 bytes
            "mlkem768x25519plus.native.0rtt.$X25519_KEY=",          // padded base64
            "mlkem768x25519plus.native.0rtt.$X25519_KEY.1-2-3",     // padding after the key
            "mlkem768x25519plus.native.0rtt.10-20-30.$X25519_KEY",  // first padding < 100-35-35
            "mlkem768x25519plus.native.0rtt.100-x-40.$X25519_KEY",  // non-numeric padding
        )
        for (v in bad) assertNull(v, p(tls("&encryption=${enc(v)}")))
    }

    @Test
    fun encryption_mlkemKeyWithCoefficientOutOfRange_dropsServer() {
        val raw = java.util.Base64.getUrlDecoder().decode(MLKEM_KEY)
        raw[0] = 0xff.toByte(); raw[1] = 0x0f   // d1 = 0xfff ≥ 3329
        val badKey = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        assertNull(p(tls("&encryption=mlkem768x25519plus.native.0rtt.$badKey")))
    }

    @Test
    fun encryption_makesPlaintextVlessToPublicAddressLegal() {
        val c = p(XrayTestFixtures.VLESS_ENC_PLAIN)
        assertNotNull(c)
        assertEquals("none", c!!.security)
        assertEquals(ENC_MLKEM, c.encryption)
        // …but "none" + public address is still dropped.
        assertNull(p(XrayTestFixtures.PLAINTEXT_PUBLIC))
        assertNull(VlessUriParser.unsupportedReason(XrayTestFixtures.VLESS_ENC_PLAIN))
    }

    // ── TLS: pcs / vcn / ech / allowInsecure ──

    @Test
    fun pcs_normalisedAndInvalidEntriesDropped() {
        val c = p(XrayTestFixtures.TLS_PCS_VCN_ECH)!!
        assertEquals("$PIN_A,${"cd".repeat(32)}", c.pinnedPeerCertSha256)
        assertEquals("", p(tls("&pcs="))!!.pinnedPeerCertSha256)
        assertEquals("", p(tls("&pcs=zz"))!!.pinnedPeerCertSha256)
        // REALITY ignores pcs (no tlsSettings).
        assertEquals("", p(reality("&pcs=$PIN_A"))!!.pinnedPeerCertSha256)
    }

    @Test
    fun vcn_commaListOfNames() {
        assertEquals("tls.example.com,*.example.net", p(XrayTestFixtures.TLS_PCS_VCN_ECH)!!.verifyPeerCertByName)
        assertEquals("a.example", p(tls("&vcn=a.example,${enc("bad name")},${enc("x/y")}"))!!.verifyPeerCertByName)
    }

    @Test
    fun ech_base64RepaddedOrDnsForm_elseIgnored() {
        val c = p(XrayTestFixtures.TLS_PCS_VCN_ECH)!!
        assertTrue(c.echConfigList.startsWith("AGL+DQ") && c.echConfigList.endsWith("=="))
        // unpadded / URL-alphabet base64 → canonical StdEncoding with padding
        val unpadded = c.echConfigList.trimEnd('=').replace('+', '-')
        assertEquals(c.echConfigList, p(tls("&ech=$unpadded"))!!.echConfigList)
        assertEquals("cloudflare-ech.com+https://1.1.1.1/dns-query",
            p(tls("&ech=${enc("cloudflare-ech.com+https://1.1.1.1/dns-query")}"))!!.echConfigList)
        assertEquals("udp://8.8.8.8", p(tls("&ech=${enc("udp://8.8.8.8")}"))!!.echConfigList)
        assertEquals("", p(tls("&ech=${enc("tls://8.8.8.8")}"))!!.echConfigList)
        assertEquals("", p(tls("&ech=not-base64!"))!!.echConfigList)
        // no ech → never set (ECH is forced once set)
        assertEquals("", p(tls(""))!!.echConfigList)
    }

    @Test
    fun allowInsecure_isIgnored_serverStillParses() {
        val c = p(tls("&allowInsecure=1&insecure=1"))
        assertNotNull(c)
        assertEquals("", c!!.pinnedPeerCertSha256)
    }

    // ── REALITY ──

    @Test
    fun pqv_validLengthOnly() {
        assertEquals(PQV, p(reality("&pqv=$PQV"))!!.mldsa65Verify)
        assertEquals("", p(reality("&pqv=${PQV.dropLast(4)}"))!!.mldsa65Verify)
        // TLS ignores pqv
        assertEquals("", p(tls("&pqv=$PQV"))!!.mldsa65Verify)
    }

    @Test
    fun reality_invalidValuesThatXrayRefuses_dropServer() {
        assertNull(p(reality("", type = "ws")))                       // REALITY only raw/xhttp/grpc
        assertNull(p(reality("", type = "httpupgrade")))
        assertNotNull(p(reality("", type = "grpc")))
        assertNull(p(reality("").replaceAfterPbk("pbk=short")))
        assertNull(p(reality("").replace("sid=ab", "sid=xyz")))       // not hex
        assertNull(p(reality("").replace("sid=ab", "sid=abc")))       // odd length
        assertNull(p(reality("").replace("sid=ab", "sid=" + "a".repeat(18))))
        assertEquals("/", p(reality("&spx=nope"))!!.spiderX)
        assertEquals("/x?p=1", p(reality("&spx=${enc("/x?p=1")}"))!!.spiderX)
    }

    private fun String.replaceAfterPbk(with: String) = replace("pbk=$PBK", with)

    // ── gRPC ──

    @Test
    fun grpc_authorityAndModes() {
        val c = p(XrayTestFixtures.GRPC_AUTHORITY_MULTI)!!
        assertEquals("grpc-auth.example.net", c.grpcAuthority)
        assertEquals("multi", c.xhttpMode)
        assertNull(p(XrayTestFixtures.GRPC_GUNA))
        assertNotNull(p(XrayTestFixtures.GRPC_TLS.replace("#", "&mode=gun#")))
        assertEquals("", p(XrayTestFixtures.GRPC_TLS.replace("#", "&authority=${enc("a b")}#"))!!.grpcAuthority)
    }

    // ── mKCP ──

    @Test
    fun kcp_paramsParsed_unknownHeaderDropped() {
        val c = p(XrayTestFixtures.KCP_SEED_HEADER)!!
        assertEquals(1350, c.kcpMtu)
        assertEquals(20, c.kcpTti)
        assertEquals("kcpseed", c.kcpSeed)
        assertEquals("wechat-video", c.headerType)
        val oob = p(XrayTestFixtures.KCP_SEED_HEADER.replace("mtu=1350", "mtu=20").replace("tti=20", "tti=5"))!!
        assertEquals(0, oob.kcpMtu)
        assertEquals(0, oob.kcpTti)
        assertNull(p(XrayTestFixtures.KCP_SEED_HEADER.replace("wechat-video", "bogus")))
        assertNotNull(p(XrayTestFixtures.KCP_PRIVATE_PLAIN))
    }

    // ── fm (finalmask) ──

    @Test
    fun fm_fragmentsKept_clientOnlyAndQuicDropped() {
        val fm = JSONObject(p(XrayTestFixtures.TLS_FM)!!.finalMask)
        assertFalse(fm.has("udp"))          // ws is TCP: udp masks don't apply
        assertFalse(fm.has("quicParams"))
        val tcp = fm.getJSONArray("tcp")
        assertEquals(2, tcp.length())       // noise dropped
        val s0 = tcp.getJSONObject(0).getJSONObject("settings")
        assertEquals("tlshello", s0.getString("packets"))
        assertEquals(3, s0.getJSONArray("lengths").length())
        assertFalse(tcp.getJSONObject(1).getJSONObject("settings").has("junk"))
    }

    @Test
    fun fm_formEncodedPlusSpaces_stillParsed() {
        val json = "{\n  \"tcp\": [ {\"type\": \"fragment\", \"settings\": {\"packets\": \"tlshello\", \"length\": \"5-9\"}} ]\n}"
        val formEncoded = java.net.URLEncoder.encode(json, "UTF-8")   // spaces → '+'
        val c = p(tls("&fm=$formEncoded"))!!
        assertEquals("5-9", JSONObject(c.finalMask).getJSONArray("tcp").getJSONObject(0)
            .getJSONObject("settings").getString("length"))
    }

    @Test
    fun fm_serverPairedOrUnknownMask_dropsServer_badFragmentOnlyDropsMask() {
        assertNull(p(tls("&fm=${enc("""{"tcp":[{"type":"header-custom","settings":{}}]}""")}")))
        assertNull(p(tls("&fm=${enc("""{"tcp":[{"type":"sudoku","settings":{"password":"x"}}]}""")}")))
        assertNull(p(tls("&fm=${enc("""{"tcp":[{"type":"brand-new","settings":{}}]}""")}")))
        // fragment with length min 0 → Xray refuses ("last lengths entry min can't be 0") → mask dropped only
        val c = p(tls("&fm=${enc("""{"tcp":[{"type":"fragment","settings":{"packets":"tlshello","length":"0-5"}}]}""")}"))
        assertNotNull(c)
        assertEquals("", c!!.finalMask)
        // packets "0-1" → "PacketsFrom can't be 0"
        assertEquals("", p(tls("&fm=${enc("""{"tcp":[{"type":"fragment","settings":{"packets":"0-1","length":"5"}}]}""")}"))!!.finalMask)
        // not JSON → ignored
        assertEquals("", p(tls("&fm=nope"))!!.finalMask)
    }

    @Test
    fun fm_kcpUdpMasks() {
        val fm = """{"udp":[{"type":"mkcp-legacy","settings":{"value":"pw"}},{"type":"mkcp-legacy","settings":{"header":"DNS","value":"a.example"}}],"tcp":[{"type":"header-custom"}]}"""
        val c = p(XrayTestFixtures.KCP_PRIVATE_PLAIN.replace("#", "&fm=${enc(fm)}#"))!!
        val udp = JSONObject(c.finalMask).getJSONArray("udp")
        assertEquals(2, udp.length())
        assertEquals("dns", udp.getJSONObject(1).getJSONObject("settings").getString("header"))
        assertFalse(JSONObject(c.finalMask).has("tcp"))   // tcp masks don't apply to mKCP
        val badHeader = """{"udp":[{"type":"mkcp-legacy","settings":{"header":"nope"}}]}"""
        assertNull(p(XrayTestFixtures.KCP_PRIVATE_PLAIN.replace("#", "&fm=${enc(badHeader)}#")))
    }

    // ── identity ──

    @Test
    fun identity_distinguishesServersByNewParams_ignoresOrderAndName() {
        val base = tls("")
        val ids = listOf(
            base,
            tls("&encryption=${enc(ENC_X25519)}"),
            tls("&pcs=$PIN_A"),
            tls("&vcn=a.example"),
            tls("&ech=udp://8.8.8.8"),
            tls("&fm=${enc("""{"tcp":[]}""")}"),
            XrayTestFixtures.GRPC_TLS,
            XrayTestFixtures.GRPC_TLS.replace("#", "&authority=a.example#"),
        ).map { VlessUriParser.stableId(it) }
        assertEquals(ids.size, ids.toSet().size)
        val reordered = "vless://$UUID@t.example.com:443?pcs=$PIN_A&type=tcp&sni=t.example.com&security=tls#renamed"
        assertEquals(VlessUriParser.stableId(tls("&pcs=$PIN_A")), VlessUriParser.stableId(reordered))
        assertNotEquals(VlessUriParser.stableId(tls("&pcs=$PIN_A")), VlessUriParser.stableId(base))
    }

    // ── Hysteria2 accepts `pcs` as the pin list too ──

    @Test
    fun hysteria2_pcsAlias() {
        val c = p("hysteria2://pw@hy.example.com:443?sni=hy.example.com&pcs=${enc(XrayTestFixtures.PIN_B)}#h")!!
        assertEquals("cd".repeat(32), c.hyPinSha256)
        val both = p("hysteria2://pw@hy.example.com:443?sni=hy.example.com&pinSHA256=$PIN_A&pcs=${enc(XrayTestFixtures.PIN_B)}#h")!!
        assertEquals(PIN_A, both.hyPinSha256)
    }
}
