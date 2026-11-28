package com.myappvpn.data.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeoChecksumTest {
    @get:Rule val tmp = TemporaryFolder()

    // sha256("abc")
    private val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    @Test fun `parses sha256sum line`() {
        assertEquals(abc, GeoChecksum.parse("$abc  geoip.dat\n", "geoip.dat"))
        assertEquals(abc, GeoChecksum.parse("${abc.uppercase()} *geoip.dat", "geoip.dat"))
        assertEquals(abc, GeoChecksum.parse("\n  $abc\n", "geoip.dat"))   // bare digest
    }

    @Test fun `rejects other file name, garbage, html`() {
        assertNull(GeoChecksum.parse("$abc  geosite.dat", "geoip.dat"))
        assertNull(GeoChecksum.parse("<html>blocked</html>", "geoip.dat"))
        assertNull(GeoChecksum.parse(abc.dropLast(1) + "  geoip.dat", "geoip.dat"))
        assertNull(GeoChecksum.parse("", "geoip.dat"))
    }

    @Test fun `hashes files`() {
        val f = tmp.newFile("a").apply { writeText("abc") }
        assertEquals(abc, GeoChecksum.sha256(f))
    }

    @Test fun `verify checks hash and size bounds`() {
        val f = tmp.newFile("geoip.dat").apply { writeText("abc") }
        assertTrue(GeoChecksum.verify(f, abc, minBytes = 1, maxBytes = 10))
        assertTrue(GeoChecksum.verify(f, abc.uppercase(), minBytes = 1, maxBytes = 10))
        assertFalse(GeoChecksum.verify(f, abc.replace('b', 'c'), minBytes = 1, maxBytes = 10))
        assertFalse(GeoChecksum.verify(f, abc, minBytes = 4, maxBytes = 10))   // too small
        assertFalse(GeoChecksum.verify(f, abc, minBytes = 1, maxBytes = 2))    // too big
        assertFalse(GeoChecksum.verify(tmp.root.resolve("missing"), abc, 1, 10))
    }
}
