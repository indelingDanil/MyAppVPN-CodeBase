package com.myappvpn.domain.devreport

import java.io.ByteArrayOutputStream

/** Minimal DNS wire format (RFC 1035): build an A/AAAA query, parse the response header + answers. */
object DnsWire {

    const val TYPE_A = 1
    const val TYPE_AAAA = 28

    data class Response(
        val id: Int,
        val rcode: Int,
        val answerCount: Int,
        /** A records as dotted quads (AAAA as compressed-free hex), in order. */
        val addresses: List<String>,
        val truncated: Boolean,
    ) {
        val rcodeName: String get() = rcodeName(rcode)
        val ok: Boolean get() = rcode == 0 && addresses.isNotEmpty()
    }

    fun rcodeName(rcode: Int): String = when (rcode) {
        0 -> "NOERROR"; 1 -> "FORMERR"; 2 -> "SERVFAIL"; 3 -> "NXDOMAIN"
        4 -> "NOTIMP"; 5 -> "REFUSED"; else -> "RCODE$rcode"
    }

    fun buildQuery(id: Int, name: String, type: Int = TYPE_A): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write((v shr 8) and 0xFF); out.write(v and 0xFF) }
        u16(id and 0xFFFF)
        u16(0x0100)          // RD
        u16(1); u16(0); u16(0); u16(0)
        name.trimEnd('.').split('.').filter { it.isNotEmpty() }.forEach { label ->
            val b = label.toByteArray(Charsets.US_ASCII)
            require(b.size in 1..63) { "bad label" }
            out.write(b.size); out.write(b)
        }
        out.write(0)
        u16(type); u16(1)    // IN
        return out.toByteArray()
    }

    /** null = not a parsable DNS response. */
    fun parseResponse(b: ByteArray, offset: Int = 0, length: Int = b.size - offset): Response? {
        val end = offset + length
        if (length < 12 || end > b.size) return null
        fun u8(i: Int) = b[i].toInt() and 0xFF
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        val id = u16(offset)
        val flags = u16(offset + 2)
        if (flags and 0x8000 == 0) return null      // QR must be set
        val qd = u16(offset + 4)
        val an = u16(offset + 6)
        var p = offset + 12

        fun skipName(): Boolean {
            var guard = 0
            while (p < end && guard++ < 128) {
                val len = u8(p)
                when {
                    len == 0 -> { p += 1; return true }
                    len and 0xC0 == 0xC0 -> { p += 2; return p <= end }
                    else -> p += 1 + len
                }
            }
            return false
        }

        repeat(qd) {
            if (!skipName()) return null
            p += 4
            if (p > end) return null
        }
        val addrs = ArrayList<String>()
        for (i in 0 until an) {
            if (!skipName() || p + 10 > end) break
            val type = u16(p)
            val rdlen = u16(p + 8)
            p += 10
            if (p + rdlen > end) break
            if (type == TYPE_A && rdlen == 4) {
                addrs += (0 until 4).joinToString(".") { u8(p + it).toString() }
            } else if (type == TYPE_AAAA && rdlen == 16) {
                addrs += (0 until 8).joinToString(":") { Integer.toHexString(u16(p + it * 2)) }
            }
            p += rdlen
        }
        return Response(id, flags and 0x000F, an, addrs, truncated = flags and 0x0200 != 0)
    }
}
