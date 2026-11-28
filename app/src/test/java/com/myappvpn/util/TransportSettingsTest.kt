package com.myappvpn.util

import com.myappvpn.data.model.VlessConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportSettingsTest {

    private fun extraFor(extra: String): JSONObject? {
        val c = VlessConfig(uuid = "u", address = "x.example.org", port = 443, security = "tls",
            sni = "x.example.org", transport = "xhttp", xhttpExtra = extra)
        val stream = JSONObject().put("network", "xhttp").put("security", "tls")
        TransportSettings.apply(stream, c)
        return stream.getJSONObject("xhttpSettings").optJSONObject("extra")
    }

    @Test
    fun hostHeaderDropped_anyCase() {
        val e = extraFor("""{"headers":{"host":"a","HOST":"b","Host":"c","X-Ok":"1"}}""")!!
        val h = e.getJSONObject("headers")
        assertEquals(setOf("X-Ok"), h.keys().asSequence().toSet())
    }

    @Test
    fun onlyHostHeader_noHeadersKey() {
        assertNull(extraFor("""{"headers":{"Host":"a"}}"""))
    }

    @Test
    fun xPaddingBytes_zeroOrZeroEnded_dropped() {
        for (bad in listOf("0", "\"0\"", "\"0-100\"", "\"100-0\"", "\"0-0\"", "-5", "\"abc\"", "\"1-99999999999\"")) {
            val e = extraFor("""{"xPaddingBytes":$bad,"noSSEHeader":true}""")!!
            assertFalse(bad, e.has("xPaddingBytes"))
        }
        assertEquals("100-1000", extraFor("""{"xPaddingBytes":"100-1000"}""")!!.getString("xPaddingBytes"))
        assertEquals(256L, extraFor("""{"xPaddingBytes":256}""")!!.getLong("xPaddingBytes"))
    }

    @Test
    fun xmux_maxConnectionsAndMaxConcurrency_notBoth() {
        val x = extraFor("""{"xmux":{"maxConcurrency":"16-32","maxConnections":4}}""")!!.getJSONObject("xmux")
        assertTrue(x.has("maxConnections"))
        assertFalse(x.has("maxConcurrency"))
        val y = extraFor("""{"xmux":{"maxConcurrency":"16-32","maxConnections":0}}""")!!.getJSONObject("xmux")
        assertTrue(y.has("maxConcurrency"))
    }

    @Test
    fun uplinkChunkSize_acceptsRange() {
        assertEquals("1000-2000", extraFor("""{"uplinkChunkSize":"1000-2000"}""")!!.getString("uplinkChunkSize"))
    }
}
