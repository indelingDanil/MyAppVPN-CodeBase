package com.myappvpn.data.parser

import com.myappvpn.util.XrayConfigBuilder
import com.myappvpn.util.XrayTestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VlessUriParserXrayTest {

    @Test
    fun plaintextVlessToPublicAddress_isDropped() {
        assertNull(VlessUriParser.parse(XrayTestFixtures.PLAINTEXT_PUBLIC))
        // no `security` param = "none"
        assertNull(VlessUriParser.parse(XrayTestFixtures.PLAINTEXT_NO_SECURITY_PARAM))
    }

    @Test
    fun plaintextVless_hasUserFacingReason() {
        assertEquals(XrayConfigBuilder.PLAINTEXT_VLESS_ERROR, VlessUriParser.unsupportedReason(XrayTestFixtures.PLAINTEXT_PUBLIC))
        assertNull(VlessUriParser.unsupportedReason(XrayTestFixtures.REALITY_VISION))
        assertNull(VlessUriParser.unsupportedReason("vless://broken"))
    }

    @Test
    fun plaintextVlessToPrivateIp_isKept() {
        assertNotNull(VlessUriParser.parse(XrayTestFixtures.PLAINTEXT_PRIVATE))
        assertEquals("none", VlessUriParser.parse(XrayTestFixtures.PLAINTEXT_PRIVATE)!!.security)
    }

    @Test
    fun vlessId_sameRuleAsJsonImporter() {
        assertNull(VlessUriParser.parse(XrayTestFixtures.BAD_UUID))       // malformed UUID-length id
        assertNull(VlessUriParser.parse(XrayTestFixtures.ID_31_BYTES))    // 31 bytes: neither UUID nor ≤ 30
        assertEquals("my-secret-id", VlessUriParser.parse(XrayTestFixtures.SHORT_TEXT_ID)!!.uuid)
        assertEquals("00000000000000000000000000000000",
            VlessUriParser.parse(XrayTestFixtures.REALITY_VISION.replace(XrayTestFixtures.UUID, "0".repeat(32)))!!.uuid)
    }

    @Test
    fun xhttpMode_unknownFallsBackToAuto() {
        val c = VlessUriParser.parse(XrayTestFixtures.XHTTP_BAD_MODE)!!
        assertEquals("", c.xhttpMode)
        val x = XrayConfigBuilder.buildProxyOutbound(c)
            .getJSONObject("streamSettings").getJSONObject("xhttpSettings")
        assertEquals("auto", x.getString("mode"))
        assertEquals("packet-up", VlessUriParser.parse(XrayTestFixtures.XHTTP_EXTRA_LINK)!!.xhttpMode)
        // gRPC keeps its own `mode` (gun / multi) in the same field.
        assertEquals("multi", VlessUriParser.parse(XrayTestFixtures.GRPC_AUTHORITY_MULTI)!!.xhttpMode)
    }

    @Test
    fun badLinkInSubscription_isFilteredNotFatal() {
        val body = listOf(XrayTestFixtures.REALITY_VISION, XrayTestFixtures.BAD_UUID, XrayTestFixtures.XHTTP_BAD_MODE)
            .joinToString("\n")
        val parsed = VlessUriParser.parseSubscription(body)
        assertEquals(2, parsed.size)
    }

    @Test
    fun tlsAndRealityStillParse() {
        assertNotNull(VlessUriParser.parse(XrayTestFixtures.REALITY_VISION))
        assertNotNull(VlessUriParser.parse(XrayTestFixtures.TLS_WS))
        assertNotNull(VlessUriParser.parse(XrayTestFixtures.XHTTP_EXTRA_LINK))
    }

    @Test
    fun hysteria2_fmQuicParamsParsed() {
        val c = VlessUriParser.parse(XrayTestFixtures.HY2_SALAMANDER)!!
        assertEquals("bbr", c.hyCongestion)
        assertEquals(30, c.hyMaxIdleTimeout)
        assertEquals(10, c.hyKeepAlivePeriod)
        assertEquals("obfspw", c.hyObfsPassword)
    }
}
