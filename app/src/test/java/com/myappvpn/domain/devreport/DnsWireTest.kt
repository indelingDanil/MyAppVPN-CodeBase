package com.myappvpn.domain.devreport

import com.myappvpn.service.LogRing
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsWireTest {

    @Test fun queryLayout() {
        val q = DnsWire.buildQuery(0x1234, "ya.ru")
        assertEquals(0x12, q[0].toInt())
        assertEquals(0x34, q[1].toInt())
        assertEquals(12 + 7 + 4, q.size)
        val name = byteArrayOf(2, 'y'.code.toByte(), 'a'.code.toByte(), 2, 'r'.code.toByte(), 'u'.code.toByte(), 0)
        assertArrayEquals(name, q.copyOfRange(12, 19))
    }

    private fun response(id: Int, rcode: Int, answers: List<ByteArray>): ByteArray {
        val q = DnsWire.buildQuery(id, "ya.ru")
        q[2] = 0x81.toByte()
        q[3] = (0x80 or rcode).toByte()
        q[7] = answers.size.toByte()
        var out = q
        answers.forEach { ip ->
            out += byteArrayOf(0xC0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4) + ip
        }
        return out
    }

    @Test fun parsesAnswers() {
        val r = DnsWire.parseResponse(
            response(7, 0, listOf(byteArrayOf(77, 88, 55, 242.toByte()), byteArrayOf(5, 255.toByte(), 255.toByte(), 242.toByte())))
        )!!
        assertEquals(7, r.id)
        assertEquals("NOERROR", r.rcodeName)
        assertTrue(r.ok)
        assertEquals(listOf("77.88.55.242", "5.255.255.242"), r.addresses)
    }

    @Test fun servfailNotOk() {
        val r = DnsWire.parseResponse(response(9, 2, emptyList()))!!
        assertEquals("SERVFAIL", r.rcodeName)
        assertFalse(r.ok)
    }

    @Test fun parsesAfterSocksUdpHeader() {
        val header = byteArrayOf(0, 0, 0, 1, 172.toByte(), 19, 0, 2, 0, 53)
        val pkt = header + response(3, 0, listOf(byteArrayOf(1, 2, 3, 4)))
        val off = TunnelProbes.socksUdpHeaderLength(pkt, pkt.size)!!
        assertEquals(10, off)
        assertEquals(listOf("1.2.3.4"), DnsWire.parseResponse(pkt, off, pkt.size - off)!!.addresses)
        assertNull(TunnelProbes.socksUdpHeaderLength(byteArrayOf(0, 0, 1, 1), 4))
    }

    @Test fun rejectsQueriesAndGarbage() {
        assertNull(DnsWire.parseResponse(DnsWire.buildQuery(1, "ya.ru")))
        assertNull(DnsWire.parseResponse(ByteArray(5)))
    }

    @Test fun logRingKeepsLastLines() {
        val ring = LogRing(3)
        (1..5).forEach { ring.add("l$it") }
        assertEquals(listOf("l3", "l4", "l5"), ring.snapshot())
        ring.add("x".repeat(LogRing.MAX_LINE + 50))
        assertEquals(LogRing.MAX_LINE + 1, ring.snapshot().last().length)
    }
}
