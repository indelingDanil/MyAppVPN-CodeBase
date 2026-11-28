package com.myappvpn.domain.validation

import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

/**
 * "App-path" health check: tests the path the phone's APPS use, not the one our own probes use.
 *
 * Apps resolve names through the TUN's resolver 172.19.0.2:53 → tun2socks → SOCKS5 UDP ASSOCIATE
 * → Xray's port-53 hijack → dns-out → the configured (DoH) resolver through the exit, and then
 * connect to the returned IP. Our older probes (HttpURLConnection over SOCKS with a DOMAIN) let the
 * exit resolve the name and never touch that DNS path — so "connected" could be shown while every
 * app was failing on DNS.
 *
 * This probe does what tun2socks does for an app:
 *  1. a DNS A query to 172.19.0.2:53 over SOCKS5 UDP ASSOCIATE on the session's SOCKS inbound;
 *  2. a SOCKS5 CONNECT to the returned IPv4:443 + a TLS handshake (SNI = the domain). Xray's SOCKS
 *     inbound answers CONNECT before dialing, so only real bytes back from the far end prove it.
 *
 * DNS cache vs. this check: Xray's DNS runs with `serveStale` + `serveExpiredTTL` = 24 h
 * (DnsConfigInjector), so a fixed name like www.google.com keeps being answered from Xray's cache
 * long after the DoH resolver died — the check alone would never see a dead resolver. So stage 1
 * also sends a query for a name nobody asked before ([freshName]: a random label under
 * [FRESH_ZONES]) and requires an answer to it. Such a name can't be in any cache, so only the live
 * upstream can answer it. NXDOMAIN counts (it comes from the zone's authoritative servers through
 * the resolver); when its upstream fails, Xray's dns outbound sends NO response at all (rcode 0 +
 * no IPs → dropped), which we see as a timeout. The zones are big, always-up domains without a
 * wildcard, outside the "Russian sites direct" lists (DNS isn't routed by those rules anyway).
 * Only the random label is sent — nothing about the user. The fixed name still provides the IP
 * for stage 2 (a cached answer is fine there: stage 2 tests the outbound, not the resolver).
 *
 * Blocking I/O — call on Dispatchers.IO. Android-free (unit-tested); [tlsFactory] is injectable.
 * Wire helpers ([DnsWire], [Socks5], [ProbeErrors]) are shared with the developer report.
 */
class AppPathProbe(
    private val socksPort: Int,
    private val user: String,
    private val pass: String,
    private val socksHost: String = "127.0.0.1",
    private val dnsServer: String = TUN_DNS,
    private val tlsFactory: SSLSocketFactory? = null,
) {
    companion object {
        /** The placeholder resolver the TUN hands to apps (MyVpnService.buildTun addDnsServer). */
        const val TUN_DNS = "172.19.0.2"
        /** Both are stable, small, and reachable from RU and non-RU exits. */
        val DEFAULT_DOMAINS = listOf("ya.ru", "www.google.com")
        /** "Russian sites direct" on: neither name may match the RU → direct routing rules. */
        val NON_RU_DOMAINS = listOf("www.google.com", "www.cloudflare.com")
        /**
         * Parents of the uncached [freshName] queries (alternated per retransmit). Both answer
         * NXDOMAIN for unknown labels (no wildcard; checked 2026-11) and are not in RU lists.
         */
        val FRESH_ZONES = listOf("google.com", "microsoft.com")
        const val DEFAULT_DNS_BUDGET_MS = 4_000
        const val DEFAULT_TCP_BUDGET_MS = 3_500
        private const val CONTROL_TIMEOUT_MS = 1_500
        private const val DNS_RETRANSMIT_MS = 1_200
        private const val LABEL_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

        /** "c-<12 random [a-z0-9]>.<zone>": never queried before, so never in a DNS cache. */
        fun freshName(zone: String = FRESH_ZONES.first(), random: Random = Random.Default): String =
            "c-" + (1..12).map { LABEL_CHARS[random.nextInt(LABEL_CHARS.length)] }.joinToString("") + "." + zone
    }

    /**
     * Full check. Typical success takes a few hundred ms; worst case ≈ [dnsBudgetMs] + [tcpBudgetMs].
     * Never throws (except for thread interruption surfacing as an IOException → UNSUPPORTED).
     * [freshCheck] = also require an answer for an uncached name (see the class doc).
     */
    fun run(
        domains: List<String> = DEFAULT_DOMAINS,
        dnsBudgetMs: Int = DEFAULT_DNS_BUDGET_MS,
        tcpBudgetMs: Int = DEFAULT_TCP_BUDGET_MS,
        freshCheck: Boolean = true,
    ): AppPathReport {
        val t0 = System.currentTimeMillis()
        val dns = resolve(domains, dnsBudgetMs, freshCheck)
        val dnsMs = (System.currentTimeMillis() - t0).toInt()
        when (dns) {
            is DnsStage.Unsupported -> return AppPathReport(AppPathResult.UNSUPPORTED, dns.why, dnsMs, 0, null)
            is DnsStage.Failed -> return AppPathReport(AppPathResult.DNS_FAIL, dns.why, dnsMs, 0, null)
            is DnsStage.Resolved -> Unit
        }
        val ok = dns as DnsStage.Resolved
        val t1 = System.currentTimeMillis()
        val deadline = t1 + tcpBudgetMs
        var lastErr = "no address"
        // At most two addresses (a single dead anycast node shouldn't fail the check).
        for (ip in ok.ips.take(2)) {
            val left = (deadline - System.currentTimeMillis()).toInt()
            if (left < 300) break
            val err = tlsVia(ip, ok.domain, left)
            if (err == null) {
                return AppPathReport(AppPathResult.OK, "${ok.domain} → $ip", dnsMs, (System.currentTimeMillis() - t1).toInt(), ip)
            }
            lastErr = err
        }
        return AppPathReport(
            AppPathResult.TCP_FAIL, "${ok.domain} → ${ok.ips.firstOrNull()}: $lastErr",
            dnsMs, (System.currentTimeMillis() - t1).toInt(), ok.ips.firstOrNull(),
        )
    }

    /**
     * DNS stage only: A queries through SOCKS5 UDP ASSOCIATE to [dnsServer]:53. Resolved = one of
     * [domains] returned a usable IPv4 (and, with [freshCheck], an uncached name got an answer).
     * [domains] may be empty with [freshCheck] ("does the live resolver answer at all?"): then
     * Resolved carries the fresh name, its A records (usually none) and its rcode.
     */
    fun resolve(
        domains: List<String> = DEFAULT_DOMAINS,
        budgetMs: Int = DEFAULT_DNS_BUDGET_MS,
        freshCheck: Boolean = false,
    ): DnsStage {
        require(domains.isNotEmpty() || freshCheck)
        val deadline = System.currentTimeMillis() + budgetMs
        val control = Socket()
        try {
            try {
                control.connect(InetSocketAddress(socksHost, socksPort), CONTROL_TIMEOUT_MS)
                control.soTimeout = CONTROL_TIMEOUT_MS
                val inp = DataInputStream(control.getInputStream())
                val out = control.getOutputStream()
                Socks5.greet(inp, out, user, pass)
                out.write(Socks5.udpAssociateRequest())
                out.flush()
                val relay = Socks5.readReply(inp)
                if (relay.rep != 0) return DnsStage.Unsupported("udp associate refused (rep=${relay.rep})")
                // Xray answers its own listen IP; a wildcard / v6 answer means "same host".
                val relayHost = relay.host.takeIf { it != "0.0.0.0" && !it.contains(':') } ?: socksHost
                return udpQuery(InetSocketAddress(relayHost, relay.port), domains, freshCheck, deadline)
            } catch (e: Socks5.Refused) {
                return DnsStage.Unsupported(e.message ?: "socks refused")
            } catch (e: IOException) {
                return DnsStage.Unsupported("socks: ${ProbeErrors.reason(e)}")
            }
        } finally {
            runCatching { control.close() }
        }
    }

    private fun udpQuery(relay: InetSocketAddress, domains: List<String>, fresh: Boolean, deadline: Long): DnsStage {
        val dnsAddr = Socks5.parseIpv4(dnsServer) ?: InetAddress.getByName(dnsServer).address
        val sent = HashMap<Int, String>()        // query id → domain (late answers to a resend still count)
        val freshSent = HashMap<Int, String>()   // query id → uncached name
        var resolved: DnsStage.Resolved? = null
        var freshAnswer: DnsStage.Resolved? = if (fresh) null else DnsStage.Resolved("", emptyList())
        var lastWhy = "timeout"
        var lastFreshWhy = "timeout"
        DatagramSocket().use { udp ->
            val buf = ByteArray(2048)
            var attempt = 0
            while (true) {
                if (System.currentTimeMillis() >= deadline) {
                    val r = resolved
                    return if (r != null || domains.isEmpty()) {
                        DnsStage.Failed("resolver not answering: uncached name $lastFreshWhy" +
                            (r?.let { " (${it.domain} answered from cache)" } ?: ""))
                    } else {
                        DnsStage.Failed(lastWhy)
                    }
                }
                val batch = ArrayList<Pair<Int, String>>(2)
                if (resolved == null && domains.isNotEmpty()) {
                    val domain = domains[attempt % domains.size]
                    val id = Random.nextInt(1, 0x10000)
                    sent[id] = domain
                    batch += id to domain
                }
                if (freshAnswer == null) {
                    val name = freshName(FRESH_ZONES[attempt % FRESH_ZONES.size])
                    var id: Int
                    do { id = Random.nextInt(1, 0x10000) } while (id in sent || id in freshSent)
                    freshSent[id] = name
                    batch += id to name
                }
                attempt++
                try {
                    for ((id, name) in batch) {
                        val pkt = Socks5.udpHeader(dnsAddr, 53) + DnsWire.buildQuery(id, name)
                        udp.send(DatagramPacket(pkt, pkt.size, relay))
                    }
                } catch (e: IOException) {
                    return DnsStage.Unsupported("udp send: ${ProbeErrors.reason(e)}")
                }
                val waitUntil = minOf(deadline, System.currentTimeMillis() + DNS_RETRANSMIT_MS)
                while (true) {
                    val left = (waitUntil - System.currentTimeMillis()).toInt()
                    if (left <= 0) break
                    udp.soTimeout = left
                    val dp = DatagramPacket(buf, buf.size)
                    try {
                        udp.receive(dp)
                    } catch (_: SocketTimeoutException) {
                        break
                    } catch (e: IOException) {
                        lastWhy = "udp: ${ProbeErrors.reason(e)}"
                        break
                    }
                    val off = Socks5.udpPayloadOffset(dp.data, dp.length)
                    if (off < 0) { lastWhy = "bad socks udp header"; continue }
                    val ans = DnsWire.parseResponse(dp.data, off, dp.length - off)
                    if (ans == null) { lastWhy = "malformed dns answer"; continue }
                    val freshQd = freshSent[ans.id]
                    if (freshQd != null) {
                        // NOERROR (with or without records) / NXDOMAIN = the live upstream answered.
                        if (ans.rcode == DnsWire.RCODE_NOERROR || ans.rcode == DnsWire.RCODE_NXDOMAIN) {
                            if (freshAnswer == null) freshAnswer = DnsStage.Resolved(freshQd, ans.ipv4, ans.rcode)
                        } else {
                            lastFreshWhy = ans.rcodeName
                        }
                    } else {
                        val qd = sent[ans.id] ?: continue   // not ours
                        val ips = ans.ipv4.filter { DnsWire.isUsableIpv4(it) }
                        when {
                            ans.rcode != 0 -> lastWhy = "${ans.rcodeName} for $qd"
                            ips.isEmpty() -> lastWhy = if (ans.ipv4.isEmpty()) "no A record for $qd"
                                else "unusable A for $qd: ${ans.ipv4.take(2).joinToString()}"
                            resolved == null -> resolved = DnsStage.Resolved(qd, ips)
                        }
                    }
                    val f = freshAnswer
                    if (f != null) {
                        if (domains.isEmpty()) return f
                        resolved?.let { return it }
                    }
                }
            }
        }
    }

    /** SOCKS5 CONNECT to [ip]:443 + TLS handshake. null = OK, else a short reason ([ProbeErrors]). */
    private fun tlsVia(ip: String, sni: String, budgetMs: Int): String? {
        val raw = Socket()
        try {
            val deadline = System.currentTimeMillis() + budgetMs
            raw.connect(InetSocketAddress(socksHost, socksPort), minOf(CONTROL_TIMEOUT_MS, budgetMs))
            raw.soTimeout = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
            val inp = DataInputStream(raw.getInputStream())
            val out = raw.getOutputStream()
            Socks5.greet(inp, out, user, pass)
            out.write(Socks5.connectRequest(InetAddress.getByName(ip).address, 443))
            out.flush()
            val rep = Socks5.readReply(inp)
            if (rep.rep != 0) return "socks connect: ${Socks5.replyName(rep.rep)}"
            val factory = tlsFactory ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)
            val tls = factory.createSocket(raw, sni, 443, true) as SSLSocket
            tls.soTimeout = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
            tls.use { it.startHandshake() }
            return null
        } catch (e: Exception) {
            return ProbeErrors.reason(e)
        } finally {
            runCatching { raw.close() }
        }
    }
}

enum class AppPathResult {
    /** DNS through the app path answered and a TLS handshake to the answer succeeded. */
    OK,
    /** No usable DNS answer via 172.19.0.2:53 (what apps see as "no internet"). */
    DNS_FAIL,
    /** DNS worked, but no TLS connection to the resolved IP got through. */
    TCP_FAIL,
    /** The check itself couldn't run (SOCKS/UDP ASSOCIATE unavailable) — inconclusive. */
    UNSUPPORTED,
}

data class AppPathReport(
    val result: AppPathResult,
    val detail: String,
    val dnsMs: Int,
    val tcpMs: Int,
    val ip: String?,
) {
    override fun toString(): String = "$result (dns ${dnsMs}ms, tcp ${tcpMs}ms): $detail"
}

sealed class DnsStage {
    /** [rcode] matters only for an uncached-name-only check (NOERROR or NXDOMAIN). */
    data class Resolved(val domain: String, val ips: List<String>, val rcode: Int = 0) : DnsStage()
    data class Failed(val why: String) : DnsStage()
    data class Unsupported(val why: String) : DnsStage()
}
