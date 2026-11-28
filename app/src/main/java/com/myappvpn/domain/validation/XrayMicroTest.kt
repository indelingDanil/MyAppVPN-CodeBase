package com.myappvpn.domain.validation

import android.content.Context
import android.util.Log
import com.myappvpn.data.datastore.AppPreferences
import com.myappvpn.data.model.ServerProfile
import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.service.LocalProxyAuth
import com.myappvpn.util.BinaryInstaller
import com.myappvpn.util.XrayConfigBuilder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

data class MicroTestResult(
    val serverId: String,
    val success: Boolean,
    val latencyMs: Int = 0,
    val errorReason: String? = null,
) {
    /**
     * The failure says something about the SERVER (or this network's path to it), not about our
     * own test harness (no port / config / Xray didn't start / cancelled).
     */
    val isServerVerdict: Boolean
        get() = success || errorReason?.substringBefore(':')?.substringBefore("_http") !in HARNESS_FAILURES

    companion object {
        val HARNESS_FAILURES = setOf(
            "no_free_port", "parse_failed", "not_started", "xray_crashed", "start_failed", "download",
        )
    }
}

@Singleton   // one shared semaphore for ALL callers (batch, background probe, re-verify)
class XrayMicroTest @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: AppPreferences,
) {
    companion object {
        private const val TAG = "XrayMicroTest"
        const val TEST_TIMEOUT_MS = 8000L
        const val MAX_PARALLEL_TESTS = 4
        const val XRAY_STARTUP_WAIT_MS = 1200L
        private const val TEST_URL = "https://www.google.com/generate_204"

        /** Quick probe, step 1: tiny connectivity check through the candidate. */
        const val PROBE_204_URL = "https://www.gstatic.com/generate_204"
        /**
         * Quick probe, step 2: at least this many body bytes must arrive through the candidate.
         * The RF TSPU "freeze" lets a flow to a datacenter IP pass ~16-20 KB and then stalls it,
         * so generate_204 alone (and the observatory's probes) call such servers alive while
         * every real page hangs. 64 KB is well past the freeze point and cheap.
         */
        const val PROBE_MIN_BYTES = 65_536
        /**
         * Download endpoints, tried in order (the next one only if the previous answered with an
         * HTTP error — a network failure is the candidate's verdict). Cloudflare's speed-test
         * endpoint: anycast, serves exactly `bytes=` of incompressible data, no auth/cookies,
         * already used by the watchdog's speed check. CacheFly's 100 KB test file as a fallback
         * if Cloudflare rate-limits an exit.
         */
        fun downloadUrls(bytes: Int): List<String> = listOf(
            "https://speed.cloudflare.com/__down?bytes=$bytes",
            "https://cachefly.cachefly.net/100kb.test",
        )
    }

    private val semaphore = Semaphore(MAX_PARALLEL_TESTS)

    /**
     * Starts a temporary XRay instance, routes a single HTTP HEAD through it.
     * Returns true if the request succeeds (2xx/3xx).
     * Always cleans up the XRay process. Each test gets a random free loopback port (no fixed,
     * guessable port another app could pre-bind) and random SOCKS credentials, registered with
     * [LocalProxyAuth] so the java.net SOCKS client authenticates for that port only.
     */
    suspend fun test(server: ServerProfile): MicroTestResult = withContext(Dispatchers.IO) {
        semaphore.withPermit { runTest(server, TEST_TIMEOUT_MS.toInt()) }
    }

    /** A running throwaway Xray for one test (see [startTestXray]); [close] always. */
    private inner class TestXray(val port: Int, val process: Process?, private val configFile: File) {
        fun close() {
            process?.let {
                try {
                    it.destroy()
                    if (!it.waitFor(2, TimeUnit.SECONDS)) {
                        it.destroyForcibly()
                        it.waitFor(1, TimeUnit.SECONDS)
                    }
                } catch (_: Exception) {}
            }
            configFile.delete()
            LocalProxyAuth.unregisterTestPort(port)
        }
    }

    /**
     * Starts a throwaway Xray with a single outbound for [server] on a random loopback SOCKS port
     * with random credentials. Returns the running instance or a failed result.
     */
    private suspend fun startTestXray(server: ServerProfile): Pair<TestXray?, MicroTestResult?> {
        val testPort = try {
            LocalProxyAuth.pickFreeLoopbackPorts(1).first()
        } catch (e: Exception) {
            return null to MicroTestResult(server.id, false, errorReason = "no_free_port")
        }
        val (testUser, testPass) = LocalProxyAuth.randomCredentials()
        val configFile = File(context.filesDir, "xray_test_${testPort}_${UUID.randomUUID()}.json")
        val vlessConfig = VlessUriParser.parse(server.vlessUri)
            ?: return null to MicroTestResult(server.id, false, errorReason = "parse_failed")
        var started: TestXray? = null
        try {
            val baseJson = XrayConfigBuilder.build(
                vlessConfig, socksPort = testPort,
                socksAccount = testUser to testPass,
            )
            // Test the server the way the tunnel will dial it: with "Обход DPI" on, a server
            // reachable only via a fragmented ClientHello must pass (and vice versa).
            val fragment = preferences.tlsFragmentEnabled.first()   // flow already catches IO errors
            val xrayJson = if (fragment) XrayConfigBuilder.applyTlsFragment(baseJson, true) else baseJson
            configFile.writeText(xrayJson)
            LocalProxyAuth.registerTestPort(testPort, testUser, testPass)
            started = TestXray(testPort, null, configFile)

            val xrayBin = BinaryInstaller.getXrayBinaryPath(context)
            val pb = ProcessBuilder(xrayBin, "run", "-c", configFile.absolutePath)
                .redirectErrorStream(true)
            pb.environment()["xray.location.asset"] = context.filesDir.absolutePath
            val proc = pb.start()
            // Drain stdout in background to prevent buffer deadlock
            Thread {
                try {
                    proc.inputStream.bufferedReader().forEachLine { /* discard */ }
                } catch (_: Exception) {}
            }.apply { isDaemon = true; start() }
            return TestXray(testPort, proc, configFile) to null
        } catch (e: CancellationException) {
            started?.close() ?: configFile.delete()
            throw e
        } catch (e: Exception) {
            started?.close() ?: configFile.delete()
            return null to MicroTestResult(server.id, false, errorReason = "start_failed: ${e.message}")
        }
    }

    /** One micro-test (HEAD generate_204) without the shared [semaphore]. */
    private suspend fun runTest(server: ServerProfile, httpTimeoutMs: Int): MicroTestResult = withContext(Dispatchers.IO) {
        val (x, failed) = startTestXray(server)
        if (x == null) return@withContext failed!!
        try {
            delay(XRAY_STARTUP_WAIT_MS)
            if (x.process?.isAlive != true) {
                return@withContext MicroTestResult(server.id, false, errorReason = "xray_crashed")
            }
            val start = System.currentTimeMillis()
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", x.port))
            val conn = URL(TEST_URL).openConnection(proxy) as HttpURLConnection
            conn.connectTimeout = httpTimeoutMs
            conn.readTimeout = httpTimeoutMs
            conn.requestMethod = "HEAD"
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            conn.disconnect()
            val elapsed = (System.currentTimeMillis() - start).toInt()
            if (code in 200..399) {
                Log.d(TAG, "Micro-test OK for ${server.name}: ${elapsed}ms, HTTP $code")
                MicroTestResult(server.id, true, elapsed)
            } else {
                Log.w(TAG, "Micro-test failed for ${server.name}: HTTP $code")
                MicroTestResult(server.id, false, elapsed, "http_$code")
            }
        } catch (e: CancellationException) {
            throw e   // process is destroyed in finally
        } catch (e: Exception) {
            Log.w(TAG, "Micro-test error for ${server.name}: ${e.message}")
            MicroTestResult(server.id, false, errorReason = e.message)
        } finally {
            x.close()
        }
    }

    /**
     * Auto's side test (connect / failover searches): a throwaway Xray for [server], then
     * generate_204 AND a ≥[PROBE_MIN_BYTES] download through it, all within [timeoutMs].
     *  - the SOCKS port must accept within [portWaitMs], else an explicit "not_started" failure
     *    (a harness failure: [MicroTestResult.isServerVerdict] = false) — never a silent go-on;
     *  - cancellable: cancelling the caller (another candidate won, budget over) kills the test
     *    Xray at once, which also unblocks the blocking HTTP read;
     *  - no shared semaphore: the caller bounds concurrency (FirstPinPolicy.firstSuccessRolling).
     * latencyMs = generate_204 round trip.
     */
    suspend fun quickProbe(server: ServerProfile, timeoutMs: Long, portWaitMs: Long): MicroTestResult =
        withContext(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + timeoutMs
            val (x, failed) = startTestXray(server)
            if (x == null) return@withContext failed!!
            val conn = AtomicReference<HttpURLConnection?>(null)
            try {
                if (!awaitPort(x.port, minOf(portWaitMs, timeoutMs))) {
                    val why = if (x.process?.isAlive == true) "not_started" else "xray_crashed"
                    return@withContext MicroTestResult(server.id, false, errorReason = why)
                }
                coroutineScope {
                    val http = async(Dispatchers.IO) { httpProbe(server.id, x.port, deadline, conn) }
                    try {
                        withTimeoutOrNull((deadline - System.currentTimeMillis()).coerceAtLeast(1L)) { http.await() }
                            ?: MicroTestResult(server.id, false, errorReason = "timeout")
                    } finally {
                        if (!http.isCompleted) {
                            // Unblock the blocking read: kill the SOCKS server under it.
                            x.process?.destroy()
                            try { conn.get()?.disconnect() } catch (_: Exception) {}
                            http.cancel()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MicroTestResult(server.id, false, errorReason = e.message ?: e.javaClass.simpleName)
            } finally {
                x.close()
            }
        }

    /** Blocking body of [quickProbe]: generate_204, then the ≥64 KB download. */
    private fun httpProbe(
        serverId: String,
        port: Int,
        deadline: Long,
        conn: AtomicReference<HttpURLConnection?>,
    ): MicroTestResult {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        fun left(): Int = (deadline - System.currentTimeMillis()).coerceAtLeast(1L).toInt()
        fun open(url: String): HttpURLConnection = (URL(url).openConnection(proxy) as HttpURLConnection).also {
            conn.set(it)
            it.connectTimeout = left()
            it.readTimeout = left()
            it.instanceFollowRedirects = false
            it.useCaches = false
            it.setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        return try {
            val t0 = System.currentTimeMillis()
            val c1 = open(PROBE_204_URL)
            val code1 = c1.responseCode
            runCatching { (if (code1 < 400) c1.inputStream else c1.errorStream)?.use { it.readBytes() } }
            c1.disconnect()
            val latency = (System.currentTimeMillis() - t0).toInt()
            if (code1 !in 200..299) return MicroTestResult(serverId, false, latency, "http_$code1")

            val bytes = PROBE_MIN_BYTES + Random.nextInt(0, 32_768)   // not a fixed-size fingerprint
            var lastHttpError: String? = null
            for (url in downloadUrls(bytes)) {
                val c = open(url)
                val code = c.responseCode
                if (code !in 200..299) {
                    runCatching { c.errorStream?.use { it.readBytes() } }
                    c.disconnect()
                    lastHttpError = "download_http_$code"
                    continue   // the endpoint refused us, not the candidate's path — try the next one
                }
                var total = 0L
                val buf = ByteArray(8192)
                c.inputStream.use { s ->
                    while (total < PROBE_MIN_BYTES) {
                        if (System.currentTimeMillis() >= deadline) break
                        val n = s.read(buf)
                        if (n < 0) break
                        total += n
                    }
                }
                c.disconnect()
                return if (total >= PROBE_MIN_BYTES) {
                    MicroTestResult(serverId, true, latency)
                } else {
                    MicroTestResult(serverId, false, latency, "download_stalled_at_${total / 1024}KB")
                }
            }
            MicroTestResult(serverId, false, latency, lastHttpError ?: "download_failed")
        } catch (e: Exception) {
            val why = if (e is java.net.SocketTimeoutException) "timeout" else (e.message ?: e.javaClass.simpleName)
            MicroTestResult(serverId, false, errorReason = why)
        }
    }

    // Losing tests of firstSuccess() finish here in the background: their blocking HTTP call
    // can't be interrupted, and waiting for them is exactly what made Auto connect take ~30 s.
    private val backgroundScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )

    /**
     * Tests [servers] (up to [MAX_PARALLEL_TESTS] at a time, in order) and returns the FIRST
     * success as soon as it arrives — the first to answer is effectively the fastest. Remaining
     * tests keep running in the background (each cleans up its own Xray) but don't delay us.
     * Null if none succeeded.
     */
    suspend fun firstSuccess(servers: List<ServerProfile>): MicroTestResult? =
        firstSuccessWith(servers) { test(it) }   // test() is itself limited by [semaphore]

    /** Polls the loopback [port] until it accepts a connection; false if [maxWaitMs] passed first. */
    private suspend fun awaitPort(port: Int, maxWaitMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            val up = try {
                java.net.Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 100) }
                true
            } catch (_: Exception) { false }
            if (up) return true
            delay(50L)
        }
        return false
    }

    private suspend fun firstSuccessWith(
        servers: List<ServerProfile>,
        runner: suspend (ServerProfile) -> MicroTestResult,
    ): MicroTestResult? {
        if (servers.isEmpty()) return null
        val winner = kotlinx.coroutines.CompletableDeferred<MicroTestResult?>()
        val remaining = java.util.concurrent.atomic.AtomicInteger(servers.size)
        val jobs = servers.map { server ->
            backgroundScope.launch {
                try {
                    if (winner.isCompleted) return@launch
                    val r = runner(server)
                    if (r.success) winner.complete(r)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "firstSuccess: test error ${e.message}")
                } finally {
                    if (remaining.decrementAndGet() == 0) winner.complete(null)
                }
            }
        }
        return try {
            winner.await().also {
                // Tests still queued on the semaphore are pointless now — cancel them. Ones
                // already running finish their blocking request, then clean up in finally.
                jobs.forEach { j -> j.cancel() }
            }
        } catch (e: CancellationException) {
            jobs.forEach { it.cancel() }   // queued ones won't start; running ones clean up
            throw e
        }
    }

    suspend fun testBatch(
        servers: List<ServerProfile>,
        targetCount: Int = 3
    ): List<MicroTestResult> = withContext(Dispatchers.IO) {
        val results = java.util.concurrent.CopyOnWriteArrayList<MicroTestResult>()
        val verified = java.util.concurrent.atomic.AtomicInteger(0)

        coroutineScope {
            for (group in servers.chunked(MAX_PARALLEL_TESTS)) {
                if (verified.get() >= targetCount) break
                group.map { server ->
                    async {
                        if (verified.get() >= targetCount) return@async null
                        val result = test(server)
                        results.add(result)
                        if (result.success) verified.incrementAndGet()
                        result
                    }
                }.awaitAll()
            }
        }

        results.toList()
    }
}
