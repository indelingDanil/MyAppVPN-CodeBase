package com.myappvpn.domain.validation

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

/*
 * Wire helpers shared by the app-path check ([AppPathProbe]) and the developer report's tunnel
 * probes (domain/devreport/TunnelProbes): DNS wire format, a SOCKS5 client, short failure codes.
 * Android-free, unit-tested.
 */

/** Minimal DNS wire format (RFC 1035): A query builder + response parser. */
object DnsWire {
    const val TYPE_A = 1
    const val CLASS_IN = 1
    const val RCODE_NOERROR = 0
    const val RCODE_NXDOMAIN = 3

    data class Answer(val id: Int, val rcode: Int, val ipv4: List<String>) {
        val rcodeName: String get() = rcodeName(rcode)
    }

    fun rcodeName(rcode: Int): String = when (rcode) {
        0 -> "NOERROR"; 1 -> "FORMERR"; 2 -> "SERVFAIL"; 3 -> "NXDOMAIN"
        4 -> "NOTIMP"; 5 -> "REFUSED"; else -> "RCODE$rcode"
    }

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

    /** Method negotiation (+ user/pass auth when [user] is non-empty). */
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

    /** CONNECT to a dotted IPv4 (ATYP 1) or a domain name (ATYP 3, resolved by the proxy). */
    fun connectRequest(host: String, port: Int): ByteArray {
        parseIpv4(host)?.let { return connectRequest(it, port) }
        val name = host.toByteArray(Charsets.US_ASCII)
        require(name.size in 1..255) { "bad host" }
        return byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name +
            byteArrayOf((port ushr 8).toByte(), port.toByte())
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

    /** RFC 1928 §6 reply codes, short. */
    fun replyName(rep: Int): String = when (rep) {
        1 -> "general failure"; 2 -> "not allowed"; 3 -> "network unreachable"; 4 -> "host unreachable"
        5 -> "refused"; 6 -> "TTL expired"; 7 -> "cmd not supported"; 8 -> "atyp not supported"; else -> "?"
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

    /** Dotted-quad IPv4 → 4 bytes; null if [s] isn't one. */
    fun parseIpv4(s: String): ByteArray? {
        val p = s.split('.')
        if (p.size != 4) return null
        val b = ByteArray(4)
        for (i in 0 until 4) {
            val v = p[i].takeIf { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) }?.toInt() ?: return null
            if (v > 255) return null
            b[i] = v.toByte()
        }
        return b
    }
}

/**
 * Short, stable failure codes for probe errors (diagnostics / logs): instead of
 * "SSLHandshakeException: Read error: ssl=0x7b…: Failure in SSL library, usually a protocol error…".
 *
 * timeout · refused · reset · unreachable · dns · cert · tls-alert · tls · socks: … · <ExceptionClass>
 */
object ProbeErrors {
    fun reason(t: Throwable): String {
        val chain = generateSequence(t) { it.cause }.take(5).toList()
        val msg = chain.joinToString(" ") { it.message.orEmpty() }.lowercase()
        return when {
            chain.any { it is Socks5.Refused } -> chain.first { it is Socks5.Refused }.message ?: "socks refused"
            chain.any { it is SocketTimeoutException } || msg.contains("timed out") || msg.contains("timeout") -> "timeout"
            chain.any { it is UnknownHostException } -> "dns"
            chain.any { it is ConnectException } || msg.contains("refused") -> "refused"
            chain.any { it is NoRouteToHostException } || msg.contains("unreachable") -> "unreachable"
            chain.any { it is java.security.cert.CertificateException } ||
                (t is SSLHandshakeException && (msg.contains("cert") || msg.contains("trust anchor") || msg.contains("certpath"))) -> "cert"
            chain.any { it is SSLException } && (msg.contains("alert") || msg.contains("handshake_failure")) -> "tls-alert"
            chain.any { it is EOFException } || msg.contains("reset") || msg.contains("closed by peer") ||
                msg.contains("end of stream") || msg.contains("broken pipe") || msg.contains("connection closed") ||
                msg.contains("unexpected end") -> "reset"
            chain.any { it is SSLException } -> "tls"
            else -> t.javaClass.simpleName.ifEmpty { "error" }
        }
    }
}
