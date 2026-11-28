package com.myappvpn.domain.devreport

import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

/**
 * Probes through the session's local Xray SOCKS5 inbound (127.0.0.1:port, user/pass auth).
 * Our own app is excluded from the TUN, so this tests Xray → exit directly; the DNS probe sends
 * to the TUN's placeholder resolver 172.19.0.2:53 over UDP ASSOCIATE, which Xray's port-53 rule
 * hijacks into dns-out — exactly the path apps' DNS takes. All calls are blocking (run on IO).
 */
object TunnelProbes {

    /** Result of one probe: ok + short status + elapsed ms (+ optional detail). */
    data class Result(val ok: Boolean, val status: String, val ms: Long, val detail: String? = null)

    class SocksError(msg: String) : IOException(msg)

    /** One SOCKS5 control connection (authenticated). */
    private class Session(port: Int, private val creds: Pair<String, String>?, timeoutMs: Int) : Closeable {
        val socket = Socket()
        private val input: DataInputStream
        init {
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.tcpNoDelay = true
            input = DataInputStream(socket.getInputStream())
            val out = socket.getOutputStream()
            out.write(if (creds != null) byteArrayOf(5, 1, 2) else byteArrayOf(5, 1, 0))
            out.flush()
            val ver = input.readUnsignedByte(); val method = input.readUnsignedByte()
            if (ver != 5) throw SocksError("socks: bad version")
            when (method) {
                0 -> Unit
                2 -> {
                    val (u, p) = creds ?: throw SocksError("socks: auth required")
                    val ub = u.toByteArray(); val pb = p.toByteArray()
                    out.write(byteArrayOf(1, ub.size.toByte()) + ub + byteArrayOf(pb.size.toByte()) + pb)
                    out.flush()
                    input.readUnsignedByte()
                    if (input.readUnsignedByte() != 0) throw SocksError("socks: auth rejected")
                }
                else -> throw SocksError("socks: no acceptable auth")
            }
        }

        /** Sends a request (cmd 1 = CONNECT, 3 = UDP ASSOCIATE); returns the bound address. */
        fun request(cmd: Int, host: String, port: Int): InetSocketAddress {
            val out = socket.getOutputStream()
            val ipv4 = parseIpv4(host)
            val addr = if (ipv4 != null) byteArrayOf(1) + ipv4
            else host.toByteArray().let { byteArrayOf(3, it.size.toByte()) + it }
            out.write(byteArrayOf(5, cmd.toByte(), 0) + addr + byteArrayOf((port shr 8).toByte(), port.toByte()))
            out.flush()
            if (input.readUnsignedByte() != 5) throw SocksError("socks: bad reply")
            val rep = input.readUnsignedByte()
            input.readUnsignedByte()
            val bound: InetAddress = when (input.readUnsignedByte()) {
                1 -> ByteArray(4).also { input.readFully(it) }.let { InetAddress.getByAddress(it) }
                4 -> ByteArray(16).also { input.readFully(it) }.let { InetAddress.getByAddress(it) }
                3 -> ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
                    .let { InetAddress.getByName("127.0.0.1") }
                else -> throw SocksError("socks: bad address type")
            }
            val bport = input.readUnsignedShort()
            if (rep != 0) throw SocksError("socks reply $rep (${socksReplyName(rep)})")
            return InetSocketAddress(bound, bport)
        }

        override fun close() { try { socket.close() } catch (_: Exception) {} }
    }

    fun socksReplyName(rep: Int): String = when (rep) {
        1 -> "general failure"; 2 -> "not allowed"; 3 -> "network unreachable"; 4 -> "host unreachable"
        5 -> "refused"; 6 -> "TTL expired"; 7 -> "cmd not supported"; 8 -> "atyp not supported"; else -> "?"
    }

    fun parseIpv4(s: String): ByteArray? {
        val p = s.split('.')
        if (p.size != 4) return null
        val b = ByteArray(4)
        for (i in 0 until 4) {
            val v = p[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            b[i] = v.toByte()
        }
        return b
    }

    private fun elapsed(t0: Long) = (System.nanoTime() - t0) / 1_000_000

    /**
     * SOCKS CONNECT to [host]:[port] (domain → resolved by the exit) + a TLS handshake.
     * Xray answers CONNECT before dialing, so only the handshake proves the path works.
     */
    fun tcpTls(socksPort: Int, creds: Pair<String, String>?, host: String, port: Int, timeoutMs: Int): Result {
        val t0 = System.nanoTime()
        var session: Session? = null
        return try {
            val s = Session(socksPort, creds, timeoutMs).also { session = it }
            s.request(1, host, port)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(s.socket, host, port, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            val proto = ssl.session?.protocol.orEmpty()
            runCatching { ssl.close() }
            Result(true, "OK", elapsed(t0), proto.ifEmpty { null })
        } catch (e: SSLHandshakeException) {
            // A certificate complaint still means the server answered → the path works.
            val msg = e.message.orEmpty().lowercase()
            if (msg.contains("cert") || msg.contains("trust") || msg.contains("path")) Result(true, "OK", elapsed(t0), "tls: cert not trusted")
            else Result(false, classify(e), elapsed(t0))
        } catch (e: Exception) {
            Result(false, classify(e), elapsed(t0))
        } finally {
            session?.close()
        }
    }

    /** GET https://1.1.1.1/cdn-cgi/trace through SOCKS; detail = "loc=XX colo=YYY" only (never ip=). */
    fun cloudflareTrace(socksPort: Int, creds: Pair<String, String>?, timeoutMs: Int): Result {
        val t0 = System.nanoTime()
        var session: Session? = null
        return try {
            val s = Session(socksPort, creds, timeoutMs).also { session = it }
            s.request(1, "1.1.1.1", 443)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(s.socket, "1.1.1.1", 443, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            ssl.outputStream.apply {
                write("GET /cdn-cgi/trace HTTP/1.1\r\nHost: 1.1.1.1\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            val buf = ByteArray(8192)
            var n = 0
            val ins = ssl.inputStream
            while (n < buf.size) {
                val r = try { ins.read(buf, n, buf.size - n) } catch (e: IOException) { if (n > 0) -1 else throw e }
                if (r < 0) break
                n += r
                if (String(buf, 0, n).contains("\nwarp=")) break
            }
            runCatching { ssl.close() }
            val text = String(buf, 0, n)
            val status = text.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull()
            val fields = text.lines().mapNotNull { l ->
                val k = l.substringBefore('=', ""); if (k == "loc" || k == "colo") "$k=${l.substringAfter('=').trim()}" else null
            }
            if (status == 200) Result(true, "OK", elapsed(t0), fields.joinToString(" ").ifEmpty { null })
            else Result(false, if (status != null) "HTTP $status" else "bad response", elapsed(t0))
        } catch (e: Exception) {
            Result(false, classify(e), elapsed(t0))
        } finally {
            session?.close()
        }
    }

    /**
     * DNS query for [name] (A) to [dnsServer]:53 via SOCKS5 UDP ASSOCIATE. Up to [attempts] sends,
     * [perTryMs] each. detail = "NOERROR 2 A: 1.2.3.4, …" / rcode.
     */
    fun dnsViaUdpAssociate(
        socksPort: Int, creds: Pair<String, String>?, name: String,
        dnsServer: String = "172.19.0.2", perTryMs: Int = 2500, attempts: Int = 2,
    ): Result {
        val t0 = System.nanoTime()
        var session: Session? = null
        return try {
            val s = Session(socksPort, creds, perTryMs * attempts).also { session = it }
            DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { ds ->
                // Our UDP source must be what we announce (0.0.0.0:0 = "any") — fine for Xray.
                var relay = s.request(3, "0.0.0.0", 0)
                if (relay.address.isAnyLocalAddress) relay = InetSocketAddress(InetAddress.getByName("127.0.0.1"), relay.port)
                ds.soTimeout = perTryMs
                val server = parseIpv4(dnsServer) ?: throw IllegalArgumentException("dns server")
                val id = Random.nextInt(1, 0xFFFF)
                val query = DnsWire.buildQuery(id, name)
                val header = byteArrayOf(0, 0, 0, 1) + server + byteArrayOf(0, 53)
                val packet = header + query
                val rbuf = ByteArray(2048)
                repeat(attempts) {
                    ds.send(DatagramPacket(packet, packet.size, relay))
                    val deadline = System.nanoTime() + perTryMs * 1_000_000L
                    while (System.nanoTime() < deadline) {
                        val rp = DatagramPacket(rbuf, rbuf.size)
                        try { ds.receive(rp) } catch (_: SocketTimeoutException) { break }
                        val off = socksUdpHeaderLength(rbuf, rp.length) ?: continue
                        val resp = DnsWire.parseResponse(rbuf, off, rp.length - off) ?: continue
                        if (resp.id != id) continue
                        val ms = elapsed(t0)
                        val detail = buildString {
                            append(resp.rcodeName)
                            append(", ").append(resp.addresses.size).append(" A")
                            if (resp.addresses.isNotEmpty()) append(": ").append(resp.addresses.take(2).joinToString())
                            if (it > 0) append(" (retry)")
                        }
                        return Result(resp.ok, if (resp.ok) "OK" else resp.rcodeName, ms, detail)
                    }
                }
                Result(false, "timeout", elapsed(t0), "no answer in ${perTryMs * attempts / 1000.0} s")
            }
        } catch (e: Exception) {
            Result(false, classify(e), elapsed(t0))
        } finally {
            session?.close()
        }
    }

    /** Length of the SOCKS5 UDP request header at the start of [b]; null = malformed. */
    fun socksUdpHeaderLength(b: ByteArray, len: Int): Int? {
        if (len < 4 || b[2].toInt() != 0) return null
        val h = when (b[3].toInt()) {
            1 -> 4 + 4 + 2
            4 -> 4 + 16 + 2
            3 -> if (len < 5) return null else 4 + 1 + (b[4].toInt() and 0xFF) + 2
            else -> return null
        }
        return if (h <= len) h else null
    }

    fun classify(t: Throwable): String {
        val msg = generateSequence(t) { it.cause }.take(4).joinToString(" ") { it.message.orEmpty() }.lowercase()
        return when {
            t is SocksError -> t.message ?: "socks error"
            t is SocketTimeoutException || msg.contains("timed out") || msg.contains("timeout") -> "timeout"
            t is EOFException || msg.contains("reset") || msg.contains("closed by peer") ||
                msg.contains("end of stream") || msg.contains("broken pipe") || msg.contains("connection closed") -> "reset/closed"
            msg.contains("refused") -> "refused"
            t is SSLException -> "tls-fail"
            msg.contains("unreachable") -> "unreachable"
            else -> t.javaClass.simpleName
        }
    }
}
