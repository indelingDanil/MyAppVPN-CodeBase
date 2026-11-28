package com.myappvpn.domain.devreport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportSanitizerTest {

    private val uuid = "3f2b9c1e-8a4d-4e6f-9b21-0c7d5e8f1a2b"
    private val pbk = "Zx9yQwErTyUiOpAsDfGhJkLzXcVbNm1234567890abc"
    private val link =
        "vless://$uuid@vpn.example.org:443?type=tcp&security=reality&pbk=$pbk&sid=a1b2c3d4&sni=www.microsoft.com&fp=chrome#DE"

    @Test fun maskHostIsStableShortTag() {
        val t = ReportSanitizer.maskHost("vpn.example.org")
        assertEquals(5, t.length)
        assertTrue(t.endsWith("…"))
        assertEquals(t, ReportSanitizer.maskHost("VPN.example.org "))
        assertTrue(ReportSanitizer.describeHost("185.12.33.4").startsWith("IP "))
        assertTrue(ReportSanitizer.describeHost("vpn.example.org").startsWith("domain "))
        assertFalse(ReportSanitizer.describeHost("vpn.example.org").contains("example"))
    }

    @Test fun uuidMasked() {
        val out = ReportSanitizer.sanitize("user $uuid rejected")
        assertFalse(out.contains(uuid))
        assertTrue(out.contains("<uuid>"))
    }

    @Test fun shareLinkMasked() {
        val out = ReportSanitizer.sanitize("failed: $link end")
        assertFalse(out.contains(uuid))
        assertFalse(out.contains(pbk))
        assertFalse(out.contains("vpn.example.org"))
        assertTrue(out.contains("vless://<link>"))
        assertTrue(out.endsWith(" end"))
    }

    @Test fun keyValueSecretsMasked() {
        val out = ReportSanitizer.sanitize("""pbk=abcd sid=0123abcd "password":"hunter22" token: qwerty""")
        assertFalse(out.contains("abcd "))
        assertFalse(out.contains("0123abcd"))
        assertFalse(out.contains("hunter22"))
        assertFalse(out.contains("qwerty"))
        assertTrue(out.contains("pbk=***"))
    }

    @Test fun longTokensMasked() {
        val out = ReportSanitizer.sanitize("reality $pbk here")
        assertFalse(out.contains(pbk))
    }

    @Test fun knownHostsAndSecretsMasked() {
        val line = "2026/11/28 12:00:01 [Warning] failed to dial tcp:vpn.example.org:443 > tls: handshake timeout (sni www.microsoft.com) s3cret!"
        val out = ReportSanitizer.sanitize(
            line, knownHosts = listOf("vpn.example.org", "www.microsoft.com"), knownSecrets = listOf("s3cret!")
        )
        assertFalse(out.contains("vpn.example.org"))
        assertFalse(out.contains("microsoft"))
        assertFalse(out.contains("s3cret"))
        assertTrue(out.contains("<" + ReportSanitizer.maskHost("vpn.example.org") + ">"))
        assertTrue(out.startsWith("2026/11/28 12:00:01 [Warning]"))   // timestamp untouched
    }

    @Test fun publicIpsMaskedSafeAndPrivateKept() {
        val out = ReportSanitizer.sanitize(
            "dial 185.12.33.4:443 via 1.1.1.1 from 172.19.0.1:40000 to 127.0.0.1:10808 dns 8.8.8.8"
        )
        assertFalse(out.contains("185.12.33.4"))
        assertTrue(out.contains("<" + ReportSanitizer.maskHost("185.12.33.4") + ">:443"))
        assertTrue(out.contains("1.1.1.1"))
        assertTrue(out.contains("172.19.0.1:40000"))
        assertTrue(out.contains("127.0.0.1:10808"))
        assertTrue(out.contains("8.8.8.8"))
    }

    @Test fun ipv6Masked() {
        val out = ReportSanitizer.sanitize("dial [2a01:4f8:c010:1234::1]:443 ok fdfe:dcba:9876::2 at 12:00:00")
        assertFalse(out.contains("2a01:4f8"))
        assertTrue(out.contains("fdfe:dcba:9876::2"))
        assertTrue(out.contains("12:00:00"))
    }

    @Test fun urlsKeepSafeHostsAndDropOtherPaths() {
        val out = ReportSanitizer.sanitize(
            "doh https://1.1.1.1/dns-query ok; sub https://raw.githubusercontent.com/me/secret-repo/main/list.txt; socks5://u123:p456@127.0.0.1:1080"
        )
        assertTrue(out.contains("https://1.1.1.1/dns-query"))
        assertFalse(out.contains("raw.githubusercontent.com"))
        assertFalse(out.contains("secret-repo"))
        assertFalse(out.contains("u123"))
        assertFalse(out.contains("p456"))
    }

    @Test fun shareLinkSecretsExtracted() {
        val ex = ShareLinkSecrets.extract(link)
        assertTrue("vpn.example.org" in ex.hosts)
        assertTrue("www.microsoft.com" in ex.hosts)
        assertTrue(uuid in ex.secrets)
        assertTrue(pbk in ex.secrets)
        assertTrue("a1b2c3d4" in ex.secrets)
        assertEquals("chrome", ex.params["fp"])
        val hy = ShareLinkSecrets.extract(
            "hysteria2://pa%24%24word@[2a01:4f8::1]:8443/?sni=hy.example.net&obfs=salamander&obfs-password=obfsPW123#x"
        )
        assertTrue("2a01:4f8::1" in hy.hosts)
        assertTrue("hy.example.net" in hy.hosts)
        assertTrue("pa\$\$word" in hy.secrets)
        assertTrue("obfsPW123" in hy.secrets)
        assertTrue(ShareLinkSecrets.extract("garbage").hosts.isEmpty())
    }

    @Test fun fullLogLineWithExtractedSecrets() {
        val ex = ShareLinkSecrets.extract(link)
        val line = "proxy/vless/outbound: failed to find an available destination > dial tcp vpn.example.org:443: i/o timeout user $uuid sid a1b2c3d4"
        val out = ReportSanitizer.sanitize(line, ex.hosts, ex.secrets)
        assertFalse(out.contains("vpn.example.org"))
        assertFalse(out.contains(uuid))
        assertFalse(out.contains("a1b2c3d4"))
        assertTrue(out.contains("i/o timeout"))
    }

    @Test fun dnsEntryDescription() {
        assertEquals("https://1.1.1.1/dns-query", DevReportCollector.describeDnsEntry("https://1.1.1.1/dns-query", null))
        assertEquals("https://dns.nextdns.io/…", DevReportCollector.describeDnsEntry("https://dns.nextdns.io/abc123", null))
        assertEquals("77.88.8.8:53", DevReportCollector.describeDnsEntry("77.88.8.8", 53))
    }
}
