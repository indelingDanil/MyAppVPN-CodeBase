package com.myappvpn.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Line formats per Xray-core 26.11.9 (common/errors.doLog + log.GeneralMessage), loglevel warning. */
class XrayRouteErrorClassifierTest {

    private fun counts(line: String, pinned: String? = "proxy-3") =
        XrayRouteErrorClassifier.countsAgainstPinned(line, pinned)

    // ── noise seen on the phone: must not count ──

    @Test
    fun dohTimeoutThroughProxy_isNotPinnedFailure() {
        assertFalse(counts("2026/11/28 12:00:02.517203 [Error] [3381220951] app/dns: failed to retrieve response for www.google.com. > " +
            "Post \"https://1.1.1.1/dns-query\": context deadline exceeded"))
        assertFalse(counts("2026/11/28 12:00:02 [Error] app/dns: failed to retrieve response for instagram.com. > " +
            "Post \"https://8.8.8.8/dns-query\": context deadline exceeded"))
        assertFalse(counts("2026/11/28 12:00:02 [Error] app/dns: failed to retrieve response for t.me. > " +
            "Post \"https://9.9.9.9/dns-query\": net/http: request canceled while waiting for connection"))
        assertFalse(counts("2026/11/28 12:00:01.123456 [Warning] app/dns: domain www.youtube.com will use the first DNS: [DOH//1.1.1.1]"))
        assertFalse(counts("2026/11/28 12:00:05 [Error] app/dns: failed to build dns query for сайт.рф > bad name"))
    }

    @Test
    fun observatoryProbesOfOtherMembers_doNotCount() {
        val line = "2026/11/28 12:01:10.000001 [Warning] app/observatory/burst: error ping " +
            "https://www.gstatic.com/generate_204 with proxy-33: Head \"https://www.gstatic.com/generate_204\": context deadline exceeded"
        assertFalse(counts(line, "proxy-3"))   // proxy-33 is not proxy-3
        assertFalse(counts(line, null))
        assertFalse(counts("2026/11/28 12:01:10 [Warning] app/observatory/burst: network is down"))
    }

    @Test
    fun observatoryProbeOfThePinnedMember_counts() {
        assertTrue(counts("2026/11/28 12:01:10 [Warning] app/observatory/burst: error ping " +
            "https://www.gstatic.com/generate_204 with proxy-3: Head \"https://www.gstatic.com/generate_204\": EOF", "proxy-3"))
    }

    @Test
    fun routingSniffingFreedomNoise_doesNotCount() {
        assertFalse(counts("2026/11/28 12:00:04 [Error] [12] app/dispatcher: failed to pick route for udp:mail.example.net:443 > x"))
        assertFalse(counts("2026/11/28 12:00:04 [Info] [12] app/dispatcher: default route for tcp:1.2.3.4:443"))
        assertFalse(counts("2026/11/28 12:00:04 [Warning] [12] app/dispatcher: fake dns sniffer did not set address in range option, assume false."))
        assertFalse(counts("2026/11/28 12:00:03 [Warning] proxy/freedom: target blocked by a finalrule: tcp:rutracker.org:443, blackholing connection for 30s"))
        assertFalse(counts("2026/11/28 12:00:03 [Warning] [77] proxy/dns: failed to dial outbound connection > timeout"))
        assertFalse(counts("2026/11/28 12:00:03 [Error] [77] transport/internet: failed to resolve ip > app/dns: empty response"))
        assertFalse(counts("2026/11/28 12:00:03 [Error] transport/internet/finalmask: [mask] drop packet to 1.2.3.4:443 with size 1400"))
        assertFalse(counts("Xray 26.11.9 (Xray, Penetrates Everything.) Custom (go1.25 android/arm64)"))
        assertFalse(counts(""))
    }

    // ── real outbound failures: count ──

    @Test
    fun outboundDialFailures_count() {
        assertTrue(counts("2026/11/28 12:00:06 [Info] [55] app/proxyman/outbound: failed to process outbound traffic > " +
            "proxy/vless/outbound: failed to find an available destination > common/retry: [dial tcp 203.0.113.7:443: " +
            "i/o timeout] > common/retry: all retry attempts failed"))
        assertTrue(counts("2026/11/28 12:00:06 [Warning] [55] proxy/vless/outbound: pre-connect failed > dial tcp 203.0.113.7:443: connect: connection refused"))
        assertTrue(counts("2026/11/28 12:00:06 [Error] [55] transport/internet/websocket: failed to dial to 203.0.113.7:443 > " +
            "dial tcp 203.0.113.7:443: i/o timeout"))
        assertTrue(counts("2026/11/28 12:00:06 [Error] [55] transport/internet/reality: REALITY: received real certificate (potential MITM or redirection)"))
        assertTrue(counts("2026/11/28 12:00:06 [Error] transport/internet/httpupgrade: failed to dial to 203.0.113.7:80 > tls: handshake timeout", null))
    }

    @Test
    fun proxymanOutboundFailure_ofDirectOrDns_doesNotCount() {
        assertFalse(counts("2026/11/28 12:00:06 [Info] [55] app/proxyman/outbound: failed to process outbound traffic > " +
            "proxy/freedom: failed to open connection to tcp:example.com:443 > dial tcp: i/o timeout"))
        assertFalse(counts("2026/11/28 12:00:06 [Info] [55] app/proxyman/outbound: failed to process outbound traffic > " +
            "proxy/dns: connection ends > context canceled"))
    }

    @Test
    fun phoneLogOf116DohErrors_staysAtZero() {
        val lines = List(116) { i ->
            val dns = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")[i % 3]
            "2026/11/28 12:00:${(i % 60).toString().padStart(2, '0')} [Error] [${1000 + i}] app/dns: " +
                "failed to retrieve response for host$i.example. > Post \"https://$dns/dns-query\": context deadline exceeded"
        } + List(20) { i ->
            "2026/11/28 12:00:10 [Warning] app/observatory/burst: error ping https://www.gstatic.com/generate_204 with proxy-${i + 10}: timeout"
        }
        assertTrue(lines.none { counts(it, "proxy-3") })
    }
}
