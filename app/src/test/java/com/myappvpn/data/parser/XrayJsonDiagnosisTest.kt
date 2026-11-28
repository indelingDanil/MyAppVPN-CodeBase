package com.myappvpn.data.parser

import com.myappvpn.data.model.EmptySubscriptionReason.Kind
import com.myappvpn.data.model.EmptySubscriptionReason.Rejection
import com.myappvpn.util.XrayJsonFixtures.fullConfig
import com.myappvpn.util.XrayJsonFixtures.plainTcpStream
import com.myappvpn.util.XrayJsonFixtures.realityStream
import com.myappvpn.util.XrayJsonFixtures.trojanOutbound
import com.myappvpn.util.XrayJsonFixtures.vlessOutbound
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review R3 #8: an Xray-JSON body with no usable outbound says so, with per-reason counts. */
class XrayJsonDiagnosisTest {

    private fun wireguard() = JSONObject().put("tag", "proxy").put("protocol", "wireguard")
        .put("settings", JSONObject().put("secretKey", "k"))

    @Test fun allPlaintextJson() {
        val body = JSONArray()
            .put(fullConfig("nl", vlessOutbound("nl.example.com", plainTcpStream())))
            .put(fullConfig("tr", trojanOutbound("203.0.113.9", plainTcpStream())))
        val r = SubscriptionDiagnosis.diagnose(body.toString())
        assertEquals(Kind.XRAY_JSON_NO_SERVERS, r.kind)
        assertEquals(mapOf(Rejection.PLAINTEXT to 2), r.counts)
    }

    @Test fun mixedJsonReasons() {
        val body = JSONArray()
            .put(fullConfig("plain", vlessOutbound("nl.example.com", plainTcpStream())))
            .put(fullConfig("wg", wireguard()))
            .put(fullConfig("bad", vlessOutbound("de.example.com", realityStream(pbk = "bad"))))
        val r = SubscriptionDiagnosis.diagnose(body.toString())
        assertEquals(Kind.XRAY_JSON_NO_SERVERS, r.kind)
        assertEquals(
            mapOf(Rejection.PLAINTEXT to 1, Rejection.UNSUPPORTED_PROTOCOL to 1, Rejection.INVALID to 1),
            r.counts,
        )
        assertEquals(listOf("wireguard"), r.schemes)
    }

    @Test fun singleOutboundOfOtherProtocol() {
        val r = SubscriptionDiagnosis.diagnose(wireguard().toString())
        assertEquals(Kind.XRAY_JSON_NO_SERVERS, r.kind)
        assertEquals(mapOf(Rejection.UNSUPPORTED_PROTOCOL to 1), r.counts)
    }

    @Test fun nonXrayJsonStaysUnsupportedFormat() {
        assertEquals(Kind.UNSUPPORTED_FORMAT, SubscriptionDiagnosis.diagnose("{\"detail\":\"Not Found\"}").kind)
        assertEquals(Kind.UNSUPPORTED_FORMAT, SubscriptionDiagnosis.diagnose("[1, 2, 3]").kind)
        // A config with only freedom / blackhole outbounds has no server at all.
        val noServer = JSONObject().put("outbounds", JSONArray()
            .put(JSONObject().put("protocol", "freedom")).put(JSONObject().put("protocol", "blackhole")))
        assertEquals(Kind.UNSUPPORTED_FORMAT, SubscriptionDiagnosis.diagnose(noServer.toString()).kind)
    }

    @Test fun usableServersAreNotCounted() {
        val body = JSONArray()
            .put(fullConfig("ok", vlessOutbound("203.0.113.7", realityStream(), flow = "xtls-rprx-vision")))
            .put(fullConfig("plain", vlessOutbound("nl.example.com", plainTcpStream())))
        assertEquals(1, XrayJsonImporter.parseSubscription(body.toString()).size)
        assertEquals(mapOf(Rejection.PLAINTEXT to 1), XrayJsonImporter.rejections(body.toString()).counts)
        assertTrue(XrayJsonImporter.rejections("garbage").counts.isEmpty())
    }
}
