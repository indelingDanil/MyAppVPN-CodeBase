package com.myappvpn.domain.validation

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class AppPathProbeTest {

    // ── DNS wire format ──────────────────────────────────────────────────────

    @Test
    fun buildQuery_matchesRfc1035Layout() {
        val q = DnsWire.buildQuery(0x1234, "ya.ru")
        val expected = byteArrayOf(
            0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0,
            2, 'y'.code.toByte(), 'a'.code.toByte(), 2, 'r'.code.toByte(), 'u'.code.toByte(), 0,
            0, 1, 0, 1,
        )
        assertArrayEquals(expected, q)
    }

    @Test
    fun buildQuery_trailingDotIgnored() {
        assertArrayEquals(DnsWire.buildQuery(7, "www.google.com"), DnsWire.buildQuery(7, "www.google.com."))
    }

    @Test(expected = IllegalArgumentException::class)
    fun buildQuery_rejectsEmptyLabel() {
        DnsWire.buildQuery(1, "a..b")
    }

    @Test
    fun parseResponse_compressedAnswers() {
        val q = DnsWire.buildQuery(0xBEEF, "ya.ru")
        val resp = answerFor(q, listOf("5.255.255.242", "77.88.55.242"), cname = true)
        val a = DnsWire.parseResponse(resp)!!
        assertEquals(0xBEEF, a.id)
        assertEquals(0, a.rcode)
        assertEquals(listOf("5.255.255.242", "77.88.55.242"), a.ipv4)
    }

    @Test
    fun parseResponse_withOffset() {
        val q = DnsWire.buildQuery(9, "ya.ru")
        val resp = answerFor(q, listOf("1.2.3.4"))
        val framed = ByteArray(10) + resp
        assertEquals(listOf("1.2.3.4"), DnsWire.parseResponse(framed, 10, resp.size)!!.ipv4)
    }

    @Test
    fun parseResponse_rcodeAndEmpty() {
        val q = DnsWire.buildQuery(3, "ya.ru")
        val resp = answerFor(q, emptyList(), rcode = 5)
        val a = DnsWire.parseResponse(resp)!!
        assertEquals(5, a.rcode)
        assertTrue(a.ipv4.isEmpty())
    }

    @Test
    fun parseResponse_rejectsQueriesAndGarbage() {
        assertNull(DnsWire.parseResponse(DnsWire.buildQuery(1, "ya.ru")))   // QR=0
        assertNull(DnsWire.parseResponse(ByteArray(5)))
        val q = DnsWire.buildQuery(3, "ya.ru")
        val resp = answerFor(q, listOf("1.2.3.4"))
        assertNull(DnsWire.parseResponse(resp.copyOf(resp.size - 2)))         // truncated rdata
    }

    @Test
    fun usableIpv4() {
        assertTrue(DnsWire.isUsableIpv4("77.88.55.242"))
        assertFalse(DnsWire.isUsableIpv4("0.0.0.0"))
        assertFalse(DnsWire.isUsableIpv4("127.0.0.1"))
        assertFalse(DnsWire.isUsableIpv4("169.254.1.1"))
    }

    // ── SOCKS5 framing ───────────────────────────────────────────────────────

    @Test
    fun udpHeader_andPayloadOffset() {
        val h = Socks5.udpHeader(byteArrayOf(172.toByte(), 19, 0, 2), 53)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 172.toByte(), 19, 0, 2, 0, 53), h)
        val pkt = h + byteArrayOf(42)
        assertEquals(10, Socks5.udpPayloadOffset(pkt, pkt.size))
        val v6 = ByteArray(22).also { it[3] = 4 }
        assertEquals(22, Socks5.udpPayloadOffset(v6, v6.size))
        val dom = byteArrayOf(0, 0, 0, 3, 2, 'a'.code.toByte(), 'b'.code.toByte(), 0, 53)
        assertEquals(9, Socks5.udpPayloadOffset(dom, dom.size))
        assertEquals(-1, Socks5.udpPayloadOffset(byteArrayOf(0, 0, 1, 1, 0, 0, 0, 0, 0, 0), 10)) // FRAG≠0
        assertEquals(-1, Socks5.udpPayloadOffset(byteArrayOf(0, 0, 0, 9), 4))
    }

    @Test
    fun connectRequest_layout() {
        assertArrayEquals(
            byteArrayOf(5, 1, 0, 1, 1, 2, 3, 4, 1, 0xBB.toByte()),
            Socks5.connectRequest(byteArrayOf(1, 2, 3, 4), 443),
        )
    }

    // ── End-to-end against a fake SOCKS5 server ────────────────────────────

    private var server: FakeSocks? = null

    @After
    fun tearDown() { server?.close() }

    @Test
    fun dnsViaUdpAssociate_resolves() {
        val s = FakeSocks(answers = listOf("93.184.216.34")).also { server = it }
        val st = AppPathProbe(s.port, "u", "p").resolve(listOf("ya.ru"), 2_000)
        assertEquals(DnsStage.Resolved("ya.ru", listOf("93.184.216.34")), st)
        assertEquals("172.19.0.2:53", s.lastUdpDest)
    }

    @Test
    fun run_dnsOk_connectRefused_isTcpFail() {
        val s = FakeSocks(answers = listOf("93.184.216.34"), connectRep = 5).also { server = it }
        val r = AppPathProbe(s.port, "u", "p").run(listOf("ya.ru"), 2_000, 1_500)
        assertEquals(AppPathResult.TCP_FAIL, r.result)
        assertEquals("93.184.216.34", r.ip)
    }

    @Test
    fun run_noDnsAnswer_isDnsFail() {
        val s = FakeSocks(answers = null).also { server = it }
        val r = AppPathProbe(s.port, "u", "p").run(listOf("ya.ru"), 1_000, 500)
        assertEquals(AppPathResult.DNS_FAIL, r.result)
    }

    @Test
    fun run_onlyBogusAnswers_isDnsFail() {
        val s = FakeSocks(answers = listOf("0.0.0.0")).also { server = it }
        val r = AppPathProbe(s.port, "u", "p").run(listOf("ya.ru"), 800, 500)
        assertEquals(AppPathResult.DNS_FAIL, r.result)
    }

    @Test
    fun run_udpAssociateRefused_isUnsupported() {
        val s = FakeSocks(answers = listOf("1.2.3.4"), udpRep = 7).also { server = it }
        val r = AppPathProbe(s.port, "u", "p").run(listOf("ya.ru"), 1_000, 500)
        assertEquals(AppPathResult.UNSUPPORTED, r.result)
    }

    @Test
    fun run_badAuth_isUnsupported() {
        val s = FakeSocks(answers = listOf("1.2.3.4")).also { server = it }
        val r = AppPathProbe(s.port, "u", "wrong").run(listOf("ya.ru"), 1_000, 500)
        assertEquals(AppPathResult.UNSUPPORTED, r.result)
    }

    @Test
    fun run_nothingListening_isUnsupported() {
        val port = ServerSocket(0).use { it.localPort }
        val r = AppPathProbe(port, "u", "p").run(listOf("ya.ru"), 1_000, 500)
        assertEquals(AppPathResult.UNSUPPORTED, r.result)
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** DNS response to [query]: optional CNAME first (compressed), then A records (compressed). */
    private fun answerFor(query: ByteArray, ips: List<String>, rcode: Int = 0, cname: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(query, 0, 2)
        out.write(0x81); out.write(0x80 or rcode)
        out.write(0); out.write(1)
        val an = ips.size + if (cname) 1 else 0
        out.write(0); out.write(an)
        repeat(4) { out.write(0) }
        out.write(query, 12, query.size - 12)
        if (cname) {
            out.write(0xC0); out.write(12)                   // name → question
            out.write(0); out.write(5); out.write(0); out.write(1)
            repeat(4) { out.write(0) }
            out.write(0); out.write(2); out.write(0xC0); out.write(12)
        }
        for (ip in ips) {
            out.write(0xC0); out.write(12)
            out.write(0); out.write(1); out.write(0); out.write(1)
            out.write(0); out.write(0); out.write(0); out.write(60)
            out.write(0); out.write(4)
            ip.split('.').forEach { out.write(it.toInt()) }
        }
        return out.toByteArray()
    }

    /**
     * Minimal SOCKS5 server (user "u" / pass "p"): UDP ASSOCIATE answers DNS A queries with
     * [answers] (null = never answers); CONNECT replies [connectRep].
     */
    private inner class FakeSocks(
        val answers: List<String>?,
        val udpRep: Int = 0,
        val connectRep: Int = 0,
    ) : AutoCloseable {
        private val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val udp = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = ss.localPort
        @Volatile var lastUdpDest: String? = null

        init {
            thread(isDaemon = true) { while (!ss.isClosed) runCatching { handle(ss.accept()) } }
            thread(isDaemon = true) {
                val buf = ByteArray(2048)
                while (!udp.isClosed) runCatching {
                    val dp = DatagramPacket(buf, buf.size)
                    udp.receive(dp)
                    val d = dp.data
                    lastUdpDest = "${d[4].toInt() and 0xFF}.${d[5].toInt() and 0xFF}.${d[6].toInt() and 0xFF}." +
                        "${d[7].toInt() and 0xFF}:${((d[8].toInt() and 0xFF) shl 8) or (d[9].toInt() and 0xFF)}"
                    val ans = answers ?: return@runCatching
                    val query = d.copyOfRange(10, dp.length)
                    val resp = d.copyOfRange(0, 10) + answerFor(query, ans)
                    udp.send(DatagramPacket(resp, resp.size, dp.socketAddress))
                }
            }
        }

        private fun handle(c: Socket) = thread(isDaemon = true) {
            c.use { sock ->
                val inp = DataInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                inp.readUnsignedByte(); val n = inp.readUnsignedByte(); inp.readFully(ByteArray(n))
                out.write(byteArrayOf(5, 2)); out.flush()
                inp.readUnsignedByte()
                val u = String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) })
                val p = String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) })
                if (u != "u" || p != "p") { out.write(byteArrayOf(1, 1)); out.flush(); return@thread }
                out.write(byteArrayOf(1, 0)); out.flush()
                inp.readUnsignedByte(); val cmd = inp.readUnsignedByte(); inp.readUnsignedByte()
                inp.readUnsignedByte(); inp.readFully(ByteArray(4)); inp.readUnsignedShort()
                val rep = if (cmd == 3) udpRep else connectRep
                val bp = if (cmd == 3) udp.localPort else 0
                out.write(byteArrayOf(5, rep.toByte(), 0, 1, 127, 0, 0, 1, (bp ushr 8).toByte(), bp.toByte()))
                out.flush()
                // UDP ASSOCIATE lives as long as the control connection.
                runCatching { while (inp.read() >= 0) Unit }
            }
        }

        override fun close() {
            runCatching { ss.close() }
            runCatching { udp.close() }
        }
    }

    @Test
    fun reportToString_hasNoCredentials() {
        val r = AppPathReport(AppPathResult.OK, "ya.ru → 1.2.3.4", 12, 34, "1.2.3.4")
        assertNotNull(r.toString())
        assertTrue(r.toString().startsWith("OK"))
    }
}
