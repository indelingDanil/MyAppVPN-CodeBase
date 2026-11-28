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
