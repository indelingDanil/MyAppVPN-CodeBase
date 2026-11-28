package com.myappvpn.data.parser

import com.myappvpn.data.model.EmptySubscriptionReason.Kind
import com.myappvpn.data.model.EmptySubscriptionReason.Rejection
import com.myappvpn.data.remote.SubscriptionFetcher
import com.myappvpn.data.remote.UserAgentFallback
import com.myappvpn.util.XrayTestFixtures
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SubscriptionDiagnosisTest {

    private val x = XrayTestFixtures

    @Test fun allPlaintext() {
        val r = SubscriptionDiagnosis.diagnose(listOf(x.PLAINTEXT_PUBLIC, x.TROJAN_PLAIN_PUBLIC).joinToString("\n"))
        assertEquals(Kind.ALL_PLAINTEXT, r.kind)
        assertEquals(mapOf(Rejection.PLAINTEXT to 2), r.counts)
    }

    @Test fun allPlaintext_base64Body() {
        val body = Base64.getEncoder().encodeToString((x.PLAINTEXT_PUBLIC + "\n" + x.PLAINTEXT_NO_SECURITY_PARAM).toByteArray())
        assertEquals(Kind.ALL_PLAINTEXT, SubscriptionDiagnosis.diagnose(body).kind)
    }

    @Test fun ssPlugins() {
        assertEquals(Kind.SS_PLUGINS, SubscriptionDiagnosis.diagnose(x.SS_PLUGIN).kind)
    }

    @Test fun otherProtocolsOnly() {
        val body = "vmess://eyJhZGQiOiIxLjIuMy40In0=\ntuic://u:p@h.example.com:443#t"
        val r = SubscriptionDiagnosis.diagnose(Base64.getEncoder().encodeToString(body.toByteArray()))
        assertEquals(Kind.UNSUPPORTED_PROTOCOLS, r.kind)
        assertEquals(listOf("vmess", "tuic"), r.schemes)
    }

    @Test fun mixedReasons() {
        val r = SubscriptionDiagnosis.diagnose(listOf(x.PLAINTEXT_PUBLIC, x.SS_PLUGIN, x.BAD_UUID, "vmess://abc").joinToString("\n"))
        assertEquals(Kind.ALL_INVALID, r.kind)
        assertEquals(
            mapOf(Rejection.PLAINTEXT to 1, Rejection.SS_PLUGIN to 1, Rejection.INVALID to 1, Rejection.UNSUPPORTED_PROTOCOL to 1),
            r.counts,
        )
    }

    @Test fun htmlEmptyAndUnknownFormats() {
        assertEquals(Kind.HTML_PAGE, SubscriptionDiagnosis.diagnose("<!DOCTYPE html><html><body>Login</body></html>").kind)
        assertEquals(Kind.HTML_PAGE, SubscriptionDiagnosis.diagnose("\n  <html lang=\"ru\">…").kind)
        assertEquals(Kind.EMPTY_BODY, SubscriptionDiagnosis.diagnose("  \n").kind)
        assertEquals(Kind.UNSUPPORTED_FORMAT, SubscriptionDiagnosis.diagnose("proxies:\n  - name: a\n    type: vmess").kind)
        assertEquals(Kind.UNSUPPORTED_FORMAT, SubscriptionDiagnosis.diagnose("{\"detail\":\"Not Found\"}").kind)
    }

    @Test fun failurePriorities() {
        assertEquals(Kind.UNREACHABLE, SubscriptionDiagnosis.forFailure(emptyList(), null).kind)
        val http = SubscriptionDiagnosis.forFailure(emptyList(), 403)
        assertEquals(Kind.HTTP_ERROR, http.kind)
        assertEquals(403, http.httpCode)
        // A body that says exactly what's wrong beats a later 502 from a fallback UA…
        assertEquals(Kind.ALL_PLAINTEXT, SubscriptionDiagnosis.forFailure(listOf(x.PLAINTEXT_PUBLIC), 502).kind)
        // …but a vague body doesn't.
        assertEquals(Kind.HTTP_ERROR, SubscriptionDiagnosis.forFailure(listOf("hello"), 502).kind)
        assertEquals(Kind.HTML_PAGE, SubscriptionDiagnosis.forFailure(listOf("hello", "<html></html>"), null).kind)
    }

    @Test fun userAgentFallback_reportsBodiesAndLastHttpCode() = runTest {
        val chain = UserAgentFallback(
            fetch = { _, ua -> if (ua == "A") x.PLAINTEXT_PUBLIC else throw SubscriptionFetcher.HttpStatusException(403) },
            hasServers = { VlessUriParser.parseSubscription(it).isNotEmpty() },
            defaultUa = "A",
            fallbacks = listOf("B"),
        )
        val o = chain.fetchOutcome("https://x", null, null) as UserAgentFallback.Failed
        assertEquals(listOf(x.PLAINTEXT_PUBLIC), o.bodies)
        assertEquals(403, o.lastHttpCode)
        assertEquals(Kind.ALL_PLAINTEXT, SubscriptionDiagnosis.forFailure(o.bodies, o.lastHttpCode).kind)
        assertTrue(chain.fetch("https://x", null, null) == null)
    }
}
