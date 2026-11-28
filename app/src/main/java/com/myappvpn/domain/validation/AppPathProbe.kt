package com.myappvpn.domain.validation

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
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
 * Blocking I/O — call on Dispatchers.IO. Android-free (unit-tested); [tlsFactory] is injectable.
 * Self-contained on purpose (the diagnostic report has its own probe; easy to dedupe later).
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
        const val DEFAULT_DNS_BUDGET_MS = 4_000
        const val DEFAULT_TCP_BUDGET_MS = 3_500
        private const val CONTROL_TIMEOUT_MS = 1_500
        private const val DNS_RETRANSMIT_MS = 1_200
    }

    /**
     * Full check. Typical success takes a few hundred ms; worst case ≈ [dnsBudgetMs] + [tcpBudgetMs].
     * Never throws (except for thread interruption surfacing as an IOException → UNSUPPORTED).
     */
    fun run(
        domains: List<String> = DEFAULT_DOMAINS,
        dnsBudgetMs: Int = DEFAULT_DNS_BUDGET_MS,
        tcpBudgetMs: Int = DEFAULT_TCP_BUDGET_MS,
    ): AppPathReport {
        val t0 = System.currentTimeMillis()
        val dns = resolve(domains, dnsBudgetMs)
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

    /** DNS stage only: A query through SOCKS5 UDP ASSOCIATE to [dnsServer]:53. */
    fun resolve(domains: List<String> = DEFAULT_DOMAINS, budgetMs: Int = DEFAULT_DNS_BUDGET_MS): DnsStage {
        require(domains.isNotEmpty())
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
                return udpQuery(InetSocketAddress(relayHost, relay.port), domains, deadline)
            } catch (e: Socks5.Refused) {
                return DnsStage.Unsupported(e.message ?: "socks refused")
            } catch (e: IOException) {
                return DnsStage.Unsupported("socks: ${e.javaClass.simpleName}: ${e.message}")
            }
        } finally {
            runCatching { control.close() }
        }
    }

    private fun udpQuery(relay: InetSocketAddress, domains: List<String>, deadline: Long): DnsStage {
        val dnsAddr = InetAddress.getByName(dnsServer).address
        val sent = HashMap<Int, String>()   // query id → domain (late answers to a resend still count)
        var lastWhy = "timeout"
        DatagramSocket().use { udp ->
            val buf = ByteArray(2048)
            var attempt = 0
            while (true) {
                val now = System.currentTimeMillis()
                if (now >= deadline) return DnsStage.Failed(lastWhy)
                val domain = domains[attempt % domains.size]
                attempt++
                val id = Random.nextInt(1, 0x10000)
                sent[id] = domain
                val pkt = Socks5.udpHeader(dnsAddr, 53) + DnsWire.buildQuery(id, domain)
                try {
                    udp.send(DatagramPacket(pkt, pkt.size, relay))
                } catch (e: IOException) {
                    return DnsStage.Unsupported("udp send: ${e.message}")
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
                        lastWhy = "udp: ${e.message}"
                        break
                    }
                    val off = Socks5.udpPayloadOffset(dp.data, dp.length)
                    if (off < 0) { lastWhy = "bad socks udp header"; continue }
                    val ans = DnsWire.parseResponse(dp.data, off, dp.length - off)
                    if (ans == null) { lastWhy = "malformed dns answer"; continue }
                    val qd = sent[ans.id] ?: continue   // not ours
                    val ips = ans.ipv4.filter { DnsWire.isUsableIpv4(it) }
                    when {
                        ans.rcode != 0 -> lastWhy = "rcode=${ans.rcode} for $qd"
                        ips.isEmpty() -> lastWhy = "no A record for $qd"
                        else -> return DnsStage.Resolved(qd, ips)
                    }
                }
            }
        }
    }

    /** SOCKS5 CONNECT to [ip]:443 + TLS handshake. null = OK, else the reason. */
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
            if (rep.rep != 0) return "connect refused (rep=${rep.rep})"
            val factory = tlsFactory ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)
            val tls = factory.createSocket(raw, sni, 443, true) as SSLSocket
            tls.soTimeout = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
            tls.use { it.startHandshake() }
            return null
        } catch (e: Socks5.Refused) {
            return e.message ?: "socks refused"
        } catch (e: Exception) {
            return "${e.javaClass.simpleName}: ${e.message}"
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
    data class Resolved(val domain: String, val ips: List<String>) : DnsStage()
    data class Failed(val why: String) : DnsStage()
    data class Unsupported(val why: String) : DnsStage()
}

/** Minimal DNS wire format (RFC 1035): A query builder + response parser. */
object DnsWire {
    const val TYPE_A = 1
    const val CLASS_IN = 1

    data class Answer(val id: Int, val rcode: Int, val ipv4: List<String>)

    fun buildQuery(id: Int, name: String, qtype: Int = TYPE_A): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(id ushr 8 and 0xFF); out.write(id and 0xFF)
        out.write(0x01); out.write(0x00)           // RD
        out.write(0); out.write(1)                 // QDCOUNT
        repeat(6) { out.write(0) }                 // AN/NS/AR
        for (label in name.trimEnd('.').split('.')) {
            val b = label.toByteArray(Charsets.US_ASCII)
            require(b.isNotEmpty() && b.size <= 63) { "bad label in $name" }
            out.write(b.size); out.write(b)
        }
        out.write(0)
        out.write(qtype ushr 8 and 0xFF); out.write(qtype and 0xFF)
        out.write(0); out.write(CLASS_IN)
        return out.toByteArray()
    }

    /** null = not a well-formed DNS response. */
    fun parseResponse(buf: ByteArray, off: Int = 0, len: Int = buf.size - off): Answer? {
        if (len < 12 || off < 0 || off + len > buf.size) return null
        val end = off + len
        fun u8(i: Int) = buf[i].toInt() and 0xFF
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        val id = u16(off)
        val flags = u16(off + 2)
        if (flags and 0x8000 == 0) return null      // QR=0: a query, not a response
        val rcode = flags and 0x0F
        val qd = u16(off + 4)
        val an = u16(off + 6)
        var p = off + 12
        repeat(qd) {
            p = skipName(buf, p, end)
            if (p < 0 || p + 4 > end) return null
            p += 4
        }
        val ips = ArrayList<String>()
        repeat(an) {
            p = skipName(buf, p, end)
            if (p < 0 || p + 10 > end) return null
            val type = u16(p); val cls = u16(p + 2); val rdlen = u16(p + 8)
            p += 10
            if (p + rdlen > end) return null
            if (type == TYPE_A && cls == CLASS_IN && rdlen == 4) {
                ips.add("${u8(p)}.${u8(p + 1)}.${u8(p + 2)}.${u8(p + 3)}")
            }
            p += rdlen
        }
        return Answer(id, rcode, ips)
    }

    /** Position after the (possibly compressed) name at [start], or -1. */
    private fun skipName(buf: ByteArray, start: Int, end: Int): Int {
        var p = start
        while (p < end) {
            val b = buf[p].toInt() and 0xFF
            when {
                b == 0 -> return p + 1
                b and 0xC0 == 0xC0 -> return if (p + 2 <= end) p + 2 else -1
                b and 0xC0 != 0 -> return -1
                else -> p += 1 + b
            }
        }
        return -1
    }

    /** An answer an app could actually connect to (not 0.0.0.0/8, loopback, or link-local). */
    fun isUsableIpv4(ip: String): Boolean {
        val first = ip.substringBefore('.').toIntOrNull() ?: return false
        if (first == 0 || first == 127) return false
        if (ip.startsWith("169.254.")) return false
        return true
    }
}

/** Minimal SOCKS5 client pieces (RFC 1928 / RFC 1929). */
object Socks5 {
    class Refused(msg: String) : IOException(msg)
    data class Reply(val rep: Int, val host: String, val port: Int)

    fun greet(inp: DataInputStream, out: OutputStream, user: String, pass: String) {
        val auth = user.isNotEmpty()
        out.write(if (auth) byteArrayOf(5, 1, 2) else byteArrayOf(5, 1, 0))
        out.flush()
        val ver = inp.readUnsignedByte()
        val method = inp.readUnsignedByte()
        if (ver != 5) throw Refused("not socks5 (ver=$ver)")
        when (method) {
            0 -> return
            2 -> {
                if (!auth) throw Refused("socks wants auth")
                val u = user.toByteArray(); val p = pass.toByteArray()
                out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
                out.flush()
                inp.readUnsignedByte()
                val st = inp.readUnsignedByte()
                if (st != 0) throw Refused("socks auth rejected")
            }
            else -> throw Refused("socks method 0x${method.toString(16)}")
        }
    }

    fun udpAssociateRequest(): ByteArray = byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0)

    fun connectRequest(ipv4: ByteArray, port: Int): ByteArray {
        require(ipv4.size == 4)
        return byteArrayOf(5, 1, 0, 1) + ipv4 + byteArrayOf((port ushr 8).toByte(), port.toByte())
    }

    fun readReply(inp: DataInputStream): Reply {
        val ver = inp.readUnsignedByte()
        if (ver != 5) throw Refused("bad reply ver=$ver")
        val rep = inp.readUnsignedByte()
        inp.readUnsignedByte()
        val host = readAddr(inp, inp.readUnsignedByte())
        val port = inp.readUnsignedShort()
        return Reply(rep, host, port)
    }

    private fun readAddr(inp: DataInputStream, atyp: Int): String = when (atyp) {
        1 -> ByteArray(4).also { inp.readFully(it) }.joinToString(".") { (it.toInt() and 0xFF).toString() }
        4 -> InetAddress.getByAddress(ByteArray(16).also { inp.readFully(it) }).hostAddress ?: "::"
        3 -> String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) }, Charsets.US_ASCII)
        else -> throw Refused("bad atyp=$atyp")
    }

    /** SOCKS5 UDP request header for an IPv4 destination (FRAG=0). */
    fun udpHeader(ipv4: ByteArray, port: Int): ByteArray {
        require(ipv4.size == 4)
        return byteArrayOf(0, 0, 0, 1) + ipv4 + byteArrayOf((port ushr 8).toByte(), port.toByte())
    }

    /** Offset of the payload in a SOCKS5 UDP datagram, or -1 (malformed / fragmented). */
    fun udpPayloadOffset(buf: ByteArray, len: Int): Int {
        if (len < 4 || buf[2].toInt() != 0) return -1
        val off = when (buf[3].toInt() and 0xFF) {
            1 -> 4 + 4 + 2
            4 -> 4 + 16 + 2
            3 -> if (len < 5) return -1 else 4 + 1 + (buf[4].toInt() and 0xFF) + 2
            else -> return -1
        }
        return if (off <= len) off else -1
    }
}
