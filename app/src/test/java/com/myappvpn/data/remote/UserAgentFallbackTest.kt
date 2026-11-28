package com.myappvpn.data.remote

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class UserAgentFallbackTest {

    private val default = "MyAppVPN/9.9"
    private val links = "vless://ok"

    /** Fake fetcher: answers per UA; records the UAs tried. */
    private class FakeFetcher(private val answers: Map<String, suspend () -> String>) {
        val tried = mutableListOf<String>()
        suspend fun fetch(@Suppress("UNUSED_PARAMETER") url: String, ua: String): String {
            tried += ua
            return answers[ua]?.invoke() ?: throw SubscriptionFetcher.HttpStatusException(502)
        }
    }

    private fun chain(fake: FakeFetcher, attemptMs: Long = 12_000, totalMs: Long = 30_000) = UserAgentFallback(
        fetch = fake::fetch,
        hasServers = { it.contains("vless://") },
        defaultUa = default,
        fallbacks = listOf(UserAgents.V2RAYNG, UserAgents.HAPP),
        attemptTimeoutMs = attemptMs,
        totalTimeoutMs = totalMs,
    )

    @Test
    fun defaultUaWorks_noFallback() = runTest {
        val fake = FakeFetcher(mapOf(default to { links }))
        val r = chain(fake).fetch("https://x", null, null)
        assertEquals(links, r?.text)
        assertEquals(default, r?.userAgent)
        assertEquals(listOf(default), fake.tried)
    }

    @Test
    fun non2xx_fallsBackInOrder() = runTest {
        val fake = FakeFetcher(mapOf(UserAgents.HAPP to { links }))
        val r = chain(fake).fetch("https://x", null, null)
        assertEquals(UserAgents.HAPP, r?.userAgent)
        assertEquals(listOf(default, UserAgents.V2RAYNG, UserAgents.HAPP), fake.tried)
    }

    @Test
    fun zeroServers_fallsBack() = runTest {
        val fake = FakeFetcher(mapOf(default to { "<html>nope</html>" }, UserAgents.V2RAYNG to { links }))
        val r = chain(fake).fetch("https://x", null, null)
        assertEquals(UserAgents.V2RAYNG, r?.userAgent)
    }

    @Test
    fun xrayJsonArray_countsAsZeroServers_untilImporterExists() = runTest {
        val json = """[{"outbounds":[{"protocol":"vless"}]}]"""
        val fake = FakeFetcher(mapOf(UserAgents.HAPP to { json }))
        assertNull(chain(fake).fetch("https://x", null, null))
        assertEquals(3, fake.tried.size)
    }

    @Test
    fun rememberedUaTriedFirst() = runTest {
        val fake = FakeFetcher(mapOf(UserAgents.HAPP to { links }))
        val r = chain(fake).fetch("https://x", null, UserAgents.HAPP)
        assertEquals(UserAgents.HAPP, r?.userAgent)
        assertEquals(listOf(UserAgents.HAPP), fake.tried)
    }

    @Test
    fun rememberedUaStopsWorking_restOfChainStillTried() = runTest {
        val fake = FakeFetcher(mapOf(default to { links }))
        val r = chain(fake).fetch("https://x", null, UserAgents.HAPP)
        assertEquals(default, r?.userAgent)
        assertEquals(listOf(UserAgents.HAPP, default), fake.tried)
    }

    @Test
    fun rememberedOldDefaultUa_notDuplicated() {
        val c = chain(FakeFetcher(emptyMap()))
        assertEquals(
            listOf(default, UserAgents.V2RAYNG, UserAgents.HAPP),
            c.candidates(null, "MyAppVPN/2.3.0"),
        )
    }

    @Test
    fun customUa_onlyThatUa() = runTest {
        val fake = FakeFetcher(emptyMap())
        assertNull(chain(fake).fetch("https://x", "clash-verge/2.0", UserAgents.HAPP))
        assertEquals(listOf("clash-verge/2.0"), fake.tried)
    }

    @Test
    fun blankCustomUa_isAutomatic() {
        val c = chain(FakeFetcher(emptyMap()))
        assertEquals(listOf(default, UserAgents.V2RAYNG, UserAgents.HAPP), c.candidates("   ", null))
    }

    @Test
    fun networkError_stopsChain() = runTest {
        val fake = FakeFetcher(mapOf(default to { throw IOException("unreachable") }))
        assertNull(chain(fake).fetch("https://x", null, null))
        assertEquals(listOf(default), fake.tried)
    }

    @Test
    fun attemptTimeout_stopsChain_bounded() = runTest {
        val fake = FakeFetcher(mapOf(default to { awaitCancellation() }))
        assertNull(chain(fake, attemptMs = 12_000).fetch("https://x", null, null))
        assertEquals(listOf(default), fake.tried)
        assertEquals(12_000, currentTime)
    }

    @Test
    fun totalBudgetBoundsSlowRefusals() = runTest {
        val slow502: suspend () -> String = { delay(10_000); throw SubscriptionFetcher.HttpStatusException(502) }
        val fake = FakeFetcher(mapOf(default to slow502, UserAgents.V2RAYNG to slow502, UserAgents.HAPP to slow502))
        assertNull(chain(fake, attemptMs = 12_000, totalMs = 25_000).fetch("https://x", null, null))
        assertTrue(currentTime <= 25_000)
        assertEquals(3, fake.tried.size)
    }

    @Test
    fun sanitize_stripsControlAndNonAscii() {
        assertEquals("Happ/3.0.0", UserAgents.sanitize(" Happ/3.0.0\r\n"))
        assertEquals("ab", UserAgents.sanitize("aпb"))
        assertNull(UserAgents.sanitize(""))
        assertNull(UserAgents.sanitize(null))
        assertEquals(UserAgents.MAX_LENGTH, UserAgents.sanitize("x".repeat(500))!!.length)
    }

    @Test
    fun defaultUa_hasNoDeviceInfo() {
        assertTrue(UserAgents.DEFAULT.matches(Regex("MyAppVPN/[0-9A-Za-z.\\-]+")))
    }
}
