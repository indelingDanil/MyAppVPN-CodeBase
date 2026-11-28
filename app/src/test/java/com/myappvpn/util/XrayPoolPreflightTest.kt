package com.myappvpn.util

import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.util.XrayPoolPreflight.Outcome
import com.myappvpn.util.XrayPoolPreflight.Verdict
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.ceil
import kotlin.math.ln

/** F4: balancer pre-flight — culprit search, quarantine rewrite, error-line parsing. */
class XrayPoolPreflightTest {

    private fun members(n: Int) = (0 until n).map { "proxy-$it" }

    /** Fake `xray -test`: the config fails while any culprit is active. */
    private class FakeCore(
        private val culprits: Set<String>,
        private val named: Boolean = false,
        private val brokenOutsidePool: Boolean = false,
    ) {
        val calls = mutableListOf<Set<String>>()
        fun test(q: Set<String>): Verdict {
            calls += q
            if (brokenOutsidePool) return Verdict(false)
            val active = culprits.filter { it !in q }
            return if (active.isEmpty()) Verdict(true) else Verdict(false, if (named) active.first() else null)
        }
    }

    private fun log2ceil(n: Int) = ceil(ln(n.toDouble()) / ln(2.0)).toInt()

    @Test
    fun noneBad_isCleanInOneRun() {
        val core = FakeCore(emptySet())
        val r = XrayPoolPreflight.findCulprits(members(20), test = core::test)
        assertEquals(Outcome.CLEAN, r.outcome)
        assertEquals(emptyList<String>(), r.culprits)
        assertEquals(1, r.runs)
    }

    @Test
    fun singleUnnamedCulprit_atEveryPosition_foundInAboutLog2NRuns() {
        for (n in listOf(2, 3, 7, 16, 33, 50)) {
            for (pos in 0 until n) {
                val bad = "proxy-$pos"
                val core = FakeCore(setOf(bad))
                val r = XrayPoolPreflight.findCulprits(members(n), test = core::test)
                assertEquals("n=$n pos=$pos", Outcome.FIXED, r.outcome)
                assertEquals("n=$n pos=$pos", listOf(bad), r.culprits)
                // initial + all-quarantined + binary search + confirmation
                assertTrue("n=$n pos=$pos runs=${r.runs}", r.runs <= log2ceil(n) + 3)
                assertEquals(r.runs, core.calls.size)
            }
        }
    }

    @Test
    fun multipleUnnamedCulprits() {
        val cases = listOf(
            setOf(0, 1), setOf(0, 49), setOf(3, 17, 40), setOf(10, 11, 12), setOf(48, 49), setOf(0, 25, 49),
        )
        for (idx in cases) {
            val bad = idx.map { "proxy-$it" }.toSet()
            val r = XrayPoolPreflight.findCulprits(members(50), test = FakeCore(bad)::test)
            assertEquals("$idx", Outcome.FIXED, r.outcome)
            assertEquals("$idx", bad, r.culprits.toSet())
            assertTrue("$idx runs=${r.runs}", r.runs <= 2 + bad.size * (log2ceil(50) + 1))
        }
    }

    @Test
    fun namedCulprits_takeOneRunEach() {
        val bad = setOf("proxy-4", "proxy-9", "proxy-30")
        val r = XrayPoolPreflight.findCulprits(members(40), test = FakeCore(bad, named = true)::test)
        assertEquals(Outcome.FIXED, r.outcome)
        assertEquals(bad, r.culprits.toSet())
        assertEquals(1 + bad.size, r.runs)
    }

    @Test
    fun namedThenUnnamed_mixed() {
        // proxy-2 refused by name; proxy-7 panics (no name) once proxy-2 is out.
        val r = XrayPoolPreflight.findCulprits(members(12)) { q ->
            when {
                "proxy-2" !in q -> Verdict(false, "proxy-2")
                "proxy-7" !in q -> Verdict(false)
                else -> Verdict(true)
            }
        }
        assertEquals(Outcome.FIXED, r.outcome)
        assertEquals(listOf("proxy-2", "proxy-7"), r.culprits)
    }

    @Test
    fun namedTagOutsideMembers_isIgnored() {
        // e.g. the error names an already-quarantined / unknown tag → falls back to bisection.
        val r = XrayPoolPreflight.findCulprits(listOf("proxy-0", "proxy-1", "proxy-2")) { q ->
            if ("proxy-1" in q) Verdict(true) else Verdict(false, "proxy-99")
        }
        assertEquals(Outcome.FIXED, r.outcome)
        assertEquals(listOf("proxy-1"), r.culprits)
    }

    @Test
    fun allBad_everyMemberIsACulprit() {
        val m = members(6)
        val r = XrayPoolPreflight.findCulprits(m, test = FakeCore(m.toSet())::test)
        assertEquals(Outcome.FIXED, r.outcome)
        assertEquals(m.toSet(), r.culprits.toSet())
    }

    @Test
    fun allBad_named() {
        val m = members(3)
        val r = XrayPoolPreflight.findCulprits(m, test = FakeCore(m.toSet(), named = true)::test)
        assertEquals(Outcome.FIXED, r.outcome)
        assertEquals(m, r.culprits)
    }

    @Test
    fun problemOutsideThePool_isNotInPool() {
        val core = FakeCore(emptySet(), brokenOutsidePool = true)
        val r = XrayPoolPreflight.findCulprits(members(10), test = core::test)
        assertEquals(Outcome.NOT_IN_POOL, r.outcome)
        assertEquals(2, r.runs)   // untouched + everything quarantined
    }

    @Test
    fun budgetExhausted_isInconclusive() {
        var budget = 3
        val r = XrayPoolPreflight.findCulprits(members(50)) { q ->
            if (budget-- <= 0) null else FakeCore(setOf("proxy-31")).test(q)
        }
        assertEquals(Outcome.INCONCLUSIVE, r.outcome)
        val capped = XrayPoolPreflight.findCulprits(members(50), maxRuns = 2, test = FakeCore(setOf("proxy-31"))::test)
        assertEquals(Outcome.INCONCLUSIVE, capped.outcome)
        assertEquals(2, capped.runs)
    }

    @Test
    fun singleMemberPool() {
        val r = XrayPoolPreflight.findCulprits(listOf("proxy-0"), test = FakeCore(setOf("proxy-0"))::test)
        assertEquals(Outcome.FIXED, r.outcome)
        assertEquals(listOf("proxy-0"), r.culprits)
    }

    // ── config rewrite ──

    private val x = XrayTestFixtures
    private fun pool() = listOf(x.REALITY_VISION, x.TLS_WS, x.XHTTP_EXTRA_LINK, x.GRPC_TLS, x.HY2_SALAMANDER)
        .map { VlessUriParser.parse(it) ?: error("unparseable $it") }

    private fun balancerJson(fallback: Int = 2) = XrayConfigBuilder.buildBalancer(
        pool(), hints = XrayConfigBuilder.BalancerHints(fallbackIndex = fallback, verifiedIndices = setOf(0, 2)))

    private fun outbound(root: JSONObject, tag: String): JSONObject {
        val outs = root.getJSONArray("outbounds")
        return (0 until outs.length()).map { outs.getJSONObject(it) }.first { it.optString("tag") == tag }
    }

    @Test
    fun members_onlyForBalancerConfigs() {
        assertEquals(members(5), XrayPoolPreflight.members(balancerJson()))
        assertEquals(emptyList<String>(), XrayPoolPreflight.members(XrayConfigBuilder.build(pool()[0])))
        assertEquals(emptyList<String>(), XrayPoolPreflight.members("not json"))
    }

    @Test
    fun quarantine_keepsTagsOrderAndCosts_movesFallback() {
        val src = balancerJson(fallback = 2)
        val out = XrayPoolPreflight.quarantine(src, listOf("proxy-2", "proxy-0"))
        assertNotNull(out)
        val root = JSONObject(out!!)
        assertEquals(members(5), XrayPoolPreflight.members(out))
        for (t in listOf("proxy-0", "proxy-2")) {
            val o = outbound(root, t)
            assertEquals("blackhole", o.getString("protocol"))
            assertFalse(o.has("streamSettings"))
        }
        assertEquals("vless", outbound(root, "proxy-1").getString("protocol"))
        val b = root.getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
        assertEquals("proxy-1", b.getString("fallbackTag"))   // first healthy member
        val srcB = JSONObject(src).getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
        assertEquals(srcB.getJSONObject("strategy").toString(), b.getJSONObject("strategy").toString())
        assertEquals(setOf("proxy-0", "proxy-2"), XrayPoolPreflight.quarantinedMembers(out))
        dump("70_f4_balancer_quarantined_fallback", out)
    }

    @Test
    fun quarantine_fallbackUntouchedWhenHealthy() {
        val out = XrayPoolPreflight.quarantine(balancerJson(fallback = 2), listOf("proxy-4"))!!
        val b = JSONObject(out).getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
        assertEquals("proxy-2", b.getString("fallbackTag"))
    }

    @Test
    fun quarantine_allMembers() {
        val all = members(5)
        assertNull(XrayPoolPreflight.quarantine(balancerJson(), all))
        val forTest = XrayPoolPreflight.quarantine(balancerJson(), all, requireHealthy = false)
        assertNotNull(forTest)
        assertEquals(all.toSet(), XrayPoolPreflight.quarantinedMembers(forTest!!))
        dump("71_f4_balancer_all_quarantined", forTest)
    }

    @Test
    fun outboundsKey_stableAndSensitive() {
        val a = balancerJson()
        assertEquals(XrayPoolPreflight.outboundsKey(a), XrayPoolPreflight.outboundsKey(JSONObject(a).toString(2)))
        val q = XrayPoolPreflight.quarantine(a, listOf("proxy-3"))!!
        assertTrue(XrayPoolPreflight.outboundsKey(a) != XrayPoolPreflight.outboundsKey(q))
    }

    // ── Xray output parsing ──

    @Test
    fun namedTag_fromRefusal() {
        val line = "Failed to start: main: failed to load config files: [/x/c.json] > infra/conf: failed to build " +
            "outbound config with tag proxy-10 > infra/conf: Failed to build REALITY config."
        assertEquals("proxy-10", XrayPoolPreflight.namedTag(line))
        assertNull(XrayPoolPreflight.namedTag("panic: runtime error"))
        assertNull(XrayPoolPreflight.namedTag(null))
        val s = XrayPoolPreflight.StartErrorScanner.scan("Xray 26.11.9\n$line\n")
        assertEquals(line, s.error)
        assertFalse(s.panicked)
    }

    @Test
    fun scanner_capturesPanicAndFirstFrame() {
        val out = """
            Xray 26.11.9 (Xray, Penetrates Everything.)
            panic: runtime error: invalid memory address or nil pointer dereference
            [signal SIGSEGV: segmentation violation code=0x1 addr=0x0 pc=0x5d1f2c]

            goroutine 1 [running]:
            github.com/xtls/xray-core/infra/conf.(*REALITYConfig).Build(0x4000123450)
            	github.com/xtls/xray-core/infra/conf/transport_internet.go:812 +0x6ec
            main.main()
        """.trimIndent()
        val s = XrayPoolPreflight.StartErrorScanner.scan(out)
        assertTrue(s.panicked)
        assertEquals(
            "panic: runtime error: invalid memory address or nil pointer dereference @ " +
                "github.com/xtls/xray-core/infra/conf.(*REALITYConfig).Build(0x4000123450)",
            s.error,
        )
        assertNull(XrayPoolPreflight.namedTag(s.error))
    }

    // ── optional: the real core (set XRAY_BIN to an xray executable to run) ──

    /**
     * End-to-end with the real Xray: a 9-member pool with two broken members — one Xray names
     * (refused UUID), one treated as an unnamed failure (its tag stripped from the verdict, as a
     * panic would be) — must come back as exactly those two, and the fixed config must pass.
     */
    @Test
    fun realCore_bisection() {
        val bin = System.getenv("XRAY_BIN")?.takeIf { File(it).canExecute() }
        assumeTrue("XRAY_BIN not set", bin != null)
        val assets = File(System.getenv("XRAY_LOCATION_ASSET") ?: "src/main/assets/xray")
        val pool = listOf(x.REALITY_VISION, x.TLS_WS, x.XHTTP_EXTRA_LINK, x.XHTTP_REALITY, x.GRPC_TLS,
            x.HY2_SALAMANDER, x.HY2_PLAIN, x.HY2_QUIC_ONLY, x.PLAINTEXT_PRIVATE).mapNotNull { VlessUriParser.parse(it) }
        val root = JSONObject(XrayConfigBuilder.buildBalancer(pool))
        // The UDS api listener can't be validated on every desktop OS — use loopback TCP.
        val ins = root.getJSONArray("inbounds")
        for (i in 0 until ins.length()) ins.getJSONObject(i).takeIf { it.optString("tag") == "api" }?.apply {
            put("listen", "127.0.0.1"); put("port", 10085)
        }
        outbound(root, "proxy-1").getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0).put("id", "x".repeat(40))   // > 30 chars: not a UUID
        outbound(root, "proxy-6").getJSONObject("streamSettings").put("network", "bogus-net")
        val cfg = root.toString(2)
        val dir = File("build/f4-preflight").apply { mkdirs() }
        var n = 0
        fun runCore(json: String): XrayTestRunner.Run {
            val f = File(dir, "t${n++}.json").apply { writeText(json) }
            return XrayTestRunner.run(bin!!, f, assets, 10_000).also { f.delete() }
        }
        val first = runCore(cfg)
        assertFalse(first.output, first.ok)
        val r = XrayPoolPreflight.findCulprits(XrayPoolPreflight.members(cfg)) { q ->
            val json = if (q.isEmpty()) cfg else XrayPoolPreflight.quarantine(cfg, q, requireHealthy = false)!!
            val run = runCore(json)
            val named = XrayPoolPreflight.namedTag(XrayPoolPreflight.StartErrorScanner.scan(run.output).error)
            Verdict(run.ok, named?.takeIf { it != "proxy-6" })   // proxy-6 plays the nameless panic
        }
        println("real core: ${r.outcome} culprits=${r.culprits} runs=${r.runs}")
        assertEquals(Outcome.FIXED, r.outcome)
        assertEquals(setOf("proxy-1", "proxy-6"), r.culprits.toSet())
        assertTrue(runCore(XrayPoolPreflight.quarantine(cfg, r.culprits)!!).ok)
    }

    private fun dump(name: String, json: String) {
        File("build/xray-configs").apply { mkdirs() }.resolve("$name.json").writeText(json)
    }
}
