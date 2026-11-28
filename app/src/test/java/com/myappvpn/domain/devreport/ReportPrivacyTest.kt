package com.myappvpn.domain.devreport

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Base64

/** Review R3 #2–#5: domains, IPv6, network section, share-link secrets. */
class ReportPrivacyTest {

    private fun tag(s: String) = "<" + ReportSanitizer.maskHost(s) + ">"
    private fun clean(s: String) = ReportSanitizer.sanitize(s)

    // ── #2 visited domains in Xray log lines ──

    @Test fun xrayWarningLinesMaskVisitedDomains() {
        // Shapes Xray 26.11.9 logs at "warning" (app/dns/dns.go, nameserver_doh.go, dispatcher, freedom finalRules).
        val lines = listOf(
            "2026/11/28 12:00:01.123456 [Warning] app/dns: domain www.youtube.com will use the first DNS: [DOH//1.1.1.1]",
            "2026/11/28 12:00:02 [Error] app/dns: failed to retrieve response for instagram.com. > Post \"https://1.1.1.1/dns-query\": context deadline exceeded",
            "2026/11/28 12:00:03 [Warning] proxy/freedom: target blocked by a finalrule: tcp:rutracker.org:443, blackholing connection for 30s",
            "2026/11/28 12:00:04 [Error] app/dispatcher: failed to pick route for udp:mail.secret-forum.net:443 > x",
            "2026/11/28 12:00:05 [Error] app/dns: failed to build dns query for сайт.рф",
        )
        val out = lines.map(::clean)
        assertFalse(out[0].contains("youtube"))
        assertTrue(out[0].contains("domain ${tag("www.youtube.com")} will use the first DNS: [DOH//1.1.1.1]"))
        assertTrue(out[0].startsWith("2026/11/28 12:00:01.123456 [Warning] app/dns:"))
        assertFalse(out[1].contains("instagram"))
        assertTrue(out[1].contains("for ${tag("instagram.com")}. > Post \"https://1.1.1.1/dns-query\""))
        assertTrue(out[2].contains("tcp:${tag("rutracker.org")}:443"))
        assertTrue(out[3].contains("udp:${tag("mail.secret-forum.net")}:443"))
        assertFalse(out[4].contains("сайт"))
    }

    @Test fun sameDomainSameTag_caseInsensitive() {
        val out = clean("a tcp:Example.ORG:443 b udp:example.org:53")
        assertEquals("a tcp:${tag("example.org")}:443 b udp:${tag("example.org")}:53", out)
    }

    @Test fun safeDomainsAndNonDomainsStayReadable() {
        val keep = listOf(
            "www.google.com", "dns.google", "cloudflare-dns.com", "ya.ru", "t.me", "www.cloudflare.com",
            "c-ab12cd34ef56.google.com", "c-ab12cd34ef56.microsoft.com", "raw.githubusercontent.com",
            "geosite.dat", "config.json", "java.net.SocketTimeoutException", "com.myappvpn",
            "app/proxyman/outbound", "Xray 26.11.9", "v1.8.24", "12:00:01.123", "xtls-rprx-vision",
            "net.OpError",
        )
        keep.forEach { s -> assertEquals(s, clean(s)) }
        // Not part of a probe name: masked.
        assertNotEquals("c-ab12.google.com", clean("c-ab12.google.com"))
        assertNotEquals("mail.google.com", clean("mail.google.com"))
    }

    @Test fun domainMaskingRunsOnTopOfKnownHosts() {
        val out = ReportSanitizer.sanitize(
            "dial tcp:vpn.example.org:443 then tcp:site.example.net:443",
            knownHosts = listOf("vpn.example.org"),
        )
        assertEquals("dial tcp:${tag("vpn.example.org")}:443 then tcp:${tag("site.example.net")}:443", out)
    }

    // ── #3 IPv6 ──

    @Test fun ipv6AllFormsMasked() {
        val full = "2a02:6b8:1234:5678:9012:3456:7890:1234"
        val trailing = "2a02:6b8::"
        val out = clean("tcp:[$full]:443 udp:$trailing x [2a00:1450:4010:c0e::64]:443 dst 2001:db8::1 v6 2A02:6B8:0:0:0:0:0:1")
        assertFalse(out, out.contains("2a02:6b8"))
        assertFalse(out.contains("2A02"))
        assertFalse(out.contains("2a00:1450"))
        assertFalse(out.contains("2001:db8"))
        assertTrue(out.contains("tcp:[${tag(full)}]:443"))
        assertTrue(out.contains("udp:${tag(trailing)} x"))
    }

    @Test fun ipv6LocalAndSafeKept_nonAddressesUntouched() {
        val keep = "tun fdfe:dcba:9876::2 ula fd12:3456::1 ll fe80::1c2b:3cff:fe4d:5e6f lo ::1 any :: mc ff02::1 " +
            "cf 2606:4700:4700::1111 time 12:00:00 mac aa:bb:cc:dd:ee:ff go a::b::c ratio 1:2"
        assertEquals(keep, clean(keep))
    }

    @Test fun parseIpv6AgreesWithInetAddress() {
        val candidates = listOf(
            "2a02:6b8:1234:5678:9012:3456:7890:1234", "2a02:6b8::", "::", "::1", "1::", "1:2:3:4:5:6:7::",
            "::2:3:4:5:6:7:8", "1:2:3:4:5:6:7:8", "fe80::1c2b:3cff:fe4d:5e6f", "2001:db8::1", "ABCD:EF01::",
            "1:2:3:4:5:6:7:8:9", "1::2::3", ":::", "1:2:3", "12:00:00", "aa:bb:cc:dd:ee:ff", "1:2:3:4:5:6:7",
            "12345::1", "g::1", ":1:2:3:4:5:6:7", "1:2:3:4:5:6:7:", "1::2:3:4:5:6:7:8",
        )
        for (s in candidates) {
            val mine = ReportSanitizer.parseIpv6(s)
            val jdk = runCatching { InetAddress.getByName(s) as? Inet6Address }.getOrNull()
            assertEquals("validity of $s", jdk != null, mine != null)
            if (jdk != null) {
                val bytes = ByteArray(16) { i -> (mine!![i / 2] shr (if (i % 2 == 0) 8 else 0)).toByte() }
                assertArrayEquals("value of $s", jdk.address, bytes)
            }
        }
    }

    // ── #4 network section ──

    @Test fun privateDnsHostnames() {
        assertEquals("dns.google", ReportSanitizer.describeDnsHostname("dns.google"))
        assertEquals("one.one.one.one", ReportSanitizer.describeDnsHostname("One.One.One.One"))
        assertEquals("dns.adguard-dns.com", ReportSanitizer.describeDnsHostname("dns.adguard-dns.com"))
        assertEquals("common.dot.dns.yandex.net", ReportSanitizer.describeDnsHostname("common.dot.dns.yandex.net"))
        assertEquals("dns.comss.one", ReportSanitizer.describeDnsHostname("dns.comss.one"))
        assertEquals("*.dns.nextdns.io", ReportSanitizer.describeDnsHostname("abc123.dns.nextdns.io"))
        assertEquals("*.d.adguard-dns.com", ReportSanitizer.describeDnsHostname("x1y2z3.d.adguard-dns.com"))
        val own = ReportSanitizer.describeDnsHostname("dns.my-home.example")
        assertEquals("domain " + ReportSanitizer.maskHost("dns.my-home.example"), own)
        assertFalse(own.contains("my-home"))
    }

    @Test fun dnsServerIps() {
        listOf("192.168.1.1", "10.0.0.1", "8.8.8.8", "77.88.8.8", "fe80::1", "fd00::1", "2606:4700:4700::1111", "2001:4860:4860::8888")
            .forEach { assertEquals(it, ReportSanitizer.maskIp(it)) }
        assertEquals("fe80::1", ReportSanitizer.maskIp("fe80::1%wlan0"))
        listOf("212.48.193.36", "2a02:2168:8fe1:f00::1", "2a02:2168:8fe1:f00:1:2:3:4").forEach {
            assertEquals(tag(it), ReportSanitizer.maskIp(it))
        }
    }

    @Test fun dnsEntriesMaskPersonalResolvers() {
        assertEquals("tls://*.dns.nextdns.io", DevReportCollector.describeDnsEntry("tls://abc123.dns.nextdns.io", null))
        assertEquals("https://dns.google/dns-query", DevReportCollector.describeDnsEntry("https://dns.google/dns-query", null))
        assertEquals("https://${tag("doh.home.example")}/…",
            DevReportCollector.describeDnsEntry("https://doh.home.example/abc", null))
        assertEquals("${tag("212.48.193.36")}:53", DevReportCollector.describeDnsEntry("212.48.193.36", 53))
        assertEquals("tcp://${tag("2001:db8::1")}:53", DevReportCollector.describeDnsEntry("tcp://[2001:db8::1]:53", null))
        assertEquals("tcp://[2606:4700:4700::1111]:53", DevReportCollector.describeDnsEntry("tcp://[2606:4700:4700::1111]:53", null))
        assertEquals("tcp://1.1.1.1:53", DevReportCollector.describeDnsEntry("tcp://1.1.1.1:53", null))
    }

    // ── #5 share-link secrets ──

    @Test fun sip002Base64UserInfoPasswordExtracted() {
        val userInfo = Base64.getUrlEncoder().withoutPadding().encodeToString("chacha20-ietf-poly1305:Sup3rS3cretPw".toByteArray())
        val ex = ShareLinkSecrets.extract("ss://$userInfo@ss.example.com:8388#n")
        assertTrue("Sup3rS3cretPw" in ex.secrets)
        assertTrue("ss.example.com" in ex.hosts)
        // Standard base64: raw '+', %-encoded '/' and padding.
        val std = Base64.getEncoder().encodeToString("aes-256-gcm:p>?>?>pw".toByteArray())
        assertTrue(std.contains('+') || std.contains('/') || std.contains('='))
        val ex2 = ShareLinkSecrets.extract("ss://${std.replace("/", "%2F").replace("=", "%3D")}@1.2.3.4:8388")
        assertTrue("p>?>?>pw" in ex2.secrets)
        // Plain SIP002 still works; the line in a log is masked.
        val ex3 = ShareLinkSecrets.extract("ss://2022-blake3-aes-128-gcm:a2V5a2V5a2V5a2V5@ss2.example.com:443")
        assertTrue("a2V5a2V5a2V5a2V5" in ex3.secrets)
        assertFalse(ReportSanitizer.sanitize("auth Sup3rS3cretPw failed", ex.hosts, ex.secrets).contains("Sup3r"))
    }

    @Test fun jsonOutboundSecretKeysExtracted() {
        val enc = "mlkem768x25519plus.native.0rtt." + "Q".repeat(40)
        val json = JSONObject()
            .put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", JSONArray().put(JSONObject()
                .put("address", "j.example.com").put("port", 443)
                .put("users", JSONArray().put(JSONObject().put("id", "uid-1234").put("encryption", enc))))))
            .put("streamSettings", JSONObject().put("realitySettings", JSONObject().put("spiderX", "/spider-path")))
            .put("wg", JSONObject().put("secretKey", "wgSecretKeyValue").put("privateKey", "wgPrivKey99"))
            .put("socks", JSONObject().put("user", "sockuser").put("pass", "sockpass"))
            .toString()
        val ex = ShareLinkSecrets.extract(json)
        listOf(enc, "Q".repeat(40), "/spider-path", "wgSecretKeyValue", "wgPrivKey99", "sockuser", "sockpass").forEach {
            assertTrue("missing $it", it in ex.secrets)
        }
        assertTrue("j.example.com" in ex.hosts)
    }

    @Test fun placeholderValuesAreNotSecrets() {
        val ex = ShareLinkSecrets.extract("vless://3f2b9c1e-8a4d-4e6f-9b21-0c7d5e8f1a2b@h.example.com:443?encryption=none&security=tls")
        assertFalse("none" in ex.secrets)
        assertEquals("security none ok", ReportSanitizer.sanitize("security none ok", emptyList(), ex.secrets))
        val enc = "mlkem768x25519plus.native.0rtt." + "K".repeat(43)
        assertTrue(enc in ShareLinkSecrets.extract("vless://u@h.example.com:443?encryption=$enc").secrets)
    }

    @Test fun parseIpv6RejectsGarbage() {
        assertNull(ReportSanitizer.parseIpv6("+1::"))
        assertNull(ReportSanitizer.parseIpv6("1:2"))
        assertNotNull(ReportSanitizer.parseIpv6("1::2"))
    }

    private fun assertNotEquals(a: String, b: String) = assertFalse("expected change: $a", a == b)
}
