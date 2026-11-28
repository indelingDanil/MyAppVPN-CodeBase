package com.myappvpn.data.geo

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.currentTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class GeoMirrorRaceTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val raw = "https://raw.githubusercontent.com/x/y/release/geoip.dat"
    private val gh = "https://github.com/x/y/releases/latest/download/geoip.dat"
    private val cdn = "https://cdn.jsdelivr.net/gh/x/y@release/geoip.dat"
    private val fastly = "https://fastly.jsdelivr.net/gh/x/y@release/geoip.dat"

    @Test fun `fresh host first when within grace, others by arrival`() {
        val ordered = GeoMirrorRace.order(
            listOf(MirrorChecksum(cdn, b, 300), MirrorChecksum(raw, a, 2_000), MirrorChecksum(fastly, b, 100)),
            "raw.githubusercontent.com", 5_000,
        )
        assertEquals(listOf(raw, fastly, cdn), ordered.map { it.url })
    }

    @Test fun `slow fresh host loses its priority`() {
        val ordered = GeoMirrorRace.order(
            listOf(MirrorChecksum(raw, a, 9_000), MirrorChecksum(cdn, b, 300)),
            "raw.githubusercontent.com", 5_000,
        )
        assertEquals(listOf(cdn, raw), ordered.map { it.url })
    }

    @Test fun `race drops failing, timing-out and malformed mirrors`() = runTest {
        val bodies = mapOf(
            "$raw.sha256sum" to suspend { throw IOException("blocked") },
            "$gh.sha256sum" to suspend { delay(60_000); "$a  geoip.dat" },       // hangs → timeout
            "$cdn.sha256sum" to suspend { delay(200); "$b  geoip.dat" },
            "$fastly.sha256sum" to suspend { delay(100); "<html>403</html>" },   // not a checksum
        )
        val result = GeoMirrorRace.race(
            "geoip.dat", listOf(raw, gh, cdn, fastly),
            fetchText = { url -> bodies.getValue(url)() },
            nowMs = { currentTime },
            timeoutMs = 12_000,
        )
        assertEquals(listOf(MirrorChecksum(cdn, b, 200)), result)
        assertTrue(currentTime <= 12_000)
    }

    @Test fun `race prefers fresh raw even when CDN answers first`() = runTest {
        val result = GeoMirrorRace.race(
            "geoip.dat", listOf(raw, cdn),
            fetchText = { url ->
                if (url.startsWith(raw)) { delay(1_500); "$a  geoip.dat" } else { delay(100); "$b  geoip.dat" }
            },
            nowMs = { currentTime },
        )
        assertEquals(listOf(raw, cdn), result.map { it.url })
        assertEquals(a, result.first().sha256)
    }

    @Test fun `mirrors cover raw, release and jsDelivr of the same repo`() {
        val m = GeoDataSource.mirrors("geosite.dat")
        assertEquals("raw.githubusercontent.com", GeoMirrorRace.hostOf(m.first()))
        assertTrue(m.all { it.contains(GeoDataSource.REPO) && it.endsWith("/geosite.dat") })
        assertTrue(m.any { it.startsWith("https://cdn.jsdelivr.net/gh/") })
        assertTrue(m.all { it.startsWith("https://") })
    }
}
