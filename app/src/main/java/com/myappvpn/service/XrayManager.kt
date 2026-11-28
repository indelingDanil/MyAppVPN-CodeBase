package com.myappvpn.service

import android.content.Context
import android.util.Log
import com.myappvpn.data.geo.GeoDataStore
import com.myappvpn.util.BinaryInstaller
import com.myappvpn.util.XrayPoolPreflight
import com.myappvpn.util.XrayTestRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class XrayManager(private val context: Context) {

    companion object {
        private const val TAG = "XrayManager"
        private const val CONFIG_FILE = "xray_config.json"
        // Unix socket of the Xray control API (in the app-private files dir — other apps can't
        // open it, unlike a 127.0.0.1 port). Xray adds "<path>.lock" next to it.
        private const val API_SOCKET_FILE = "xray_api.sock"
        private const val STARTUP_WAIT_MS = 800L
        private const val STARTUP_POLL_MS = 50L
        // A process that died during the startup wait: give the log reader this long to drain
        // the pipe to EOF (the panic / config-error lines arrive last) before judging them.
        private const val READER_DRAIN_MS = 2_000L
        private const val PREFLIGHT_CONFIG_FILE = "xray_preflight.json"
        private const val STALE_TEST_CONFIG_MS = 60_000L
        // Geo-file recovery after a geodata start error: at most once per process (it may rewrite
        // ~30 MB and is pointless if the cause is not the files).
        private val geoRecoveryUsed = AtomicBoolean(false)
    }

    @Volatile private var process: Process? = null
    private val _recentErrorCount = AtomicInteger(0)
    // Single error-rate reset thread for the current process; interrupted on stop() so
    // repeated start()s don't pile up sleeping threads.
    @Volatile private var errorResetThread: Thread? = null

    val isRunning: Boolean get() = process?.isAlive == true

    /** Absolute path of the control-API Unix socket (see XrayConfigBuilder.apiInbound). */
    val apiSocketPath: String get() = File(context.filesDir, API_SOCKET_FILE).absolutePath

    /** `xray api --server=` value for [apiSocketPath] (gRPC unix-scheme target). */
    val apiServerArg: String get() = "--server=unix://$apiSocketPath"

    /**
     * Xray doesn't unlink a stale socket file (e.g. after a SIGKILL) before binding, so a
     * leftover would make the next start fail with "address already in use".
     */
    private fun deleteApiSocket() {
        try { File(context.filesDir, API_SOCKET_FILE).delete() } catch (_: Exception) {}
    }

    /**
     * Xray log lines of the last ~60s that point at the pinned / only proxy outbound failing
     * ([XrayRouteErrorClassifier]: DNS, other members' observatory probes and routing noise
     * don't count). A reason to probe now, not a verdict on its own.
     */
    val errorRate: Int get() = _recentErrorCount.get()

    /** Balancer tag currently pinned (e.g. "proxy-3"); null in single-server mode. */
    @Volatile var pinnedOutboundTag: String? = null
        set(value) {
            // The old route's errors say nothing about the new one.
            if (value != field) _recentErrorCount.set(0)
            field = value
        }

    /**
     * Start xray with given JSON config.
     * Returns true if started successfully.
     */
    /**
     * Config-load error line from the last start() (null if none) — lets the caller find a bad
     * outbound. Also a Go panic ("panic: … @ <first stack frame>", see [lastStartPanicked]).
     */
    @Volatile var lastStartError: String? = null
        private set

    /** The last start() died with a Go panic (names no outbound — see MyVpnService pre-flight). */
    @Volatile var lastStartPanicked: Boolean = false
        private set

    suspend fun start(xrayConfigJson: String, allowGeoRecovery: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        stop() // ensure clean state
        deleteApiSocket()
        lastStartError = null
        lastStartPanicked = false
        val errorScanner = XrayPoolPreflight.StartErrorScanner()
        // Written by the log reader thread, read here after the startup wait.
        val geoDataError = AtomicBoolean(false)

        try {
            val xrayBin = BinaryInstaller.getXrayBinaryPath(context)
            val configFile = writeConfig(xrayConfigJson)

            val pb = ProcessBuilder(xrayBin, "run", "-c", configFile.absolutePath)
                .redirectErrorStream(true)

            // Set env so xray can find asset files
            pb.environment()["xray.location.asset"] = context.filesDir.absolutePath

            val proc = pb.start()
            process = proc

            // Read xray logs in background; count VLESS error lines.
            // Never forward raw xray output to logcat in release — the lines contain the
            // exit server address/port and would leak connection details via adb/bugreport.
            _recentErrorCount.set(0)
            DiagLogs.xray.add("--- xray started ---")
            val readerThread = proc.inputStream.bufferedReader().let { reader ->
                Thread {
                    try {
                        reader.forEachLine { line ->
                            // In-memory tail for the developer report (secrets stripped when shown).
                            DiagLogs.xray.add(line)
                            val lower = line.lowercase()
                            errorScanner.feed(line)
                            errorScanner.error?.let { lastStartError = it }
                            if (errorScanner.panicked) lastStartPanicked = true
                            if (lower.contains("common/geodata")) geoDataError.set(true)
                            val isError = XrayRouteErrorClassifier.countsAgainstPinned(line, pinnedOutboundTag)
                            if (isError) _recentErrorCount.incrementAndGet()
                            if (com.myappvpn.BuildConfig.DEBUG) {
                                if (isError) Log.w(TAG, line) else Log.d(TAG, line)
                            }
                        }
                    } catch (e: Exception) { /* process ended */ }
                    DiagLogs.xray.add("--- xray output closed ---")
                }.also { it.isDaemon = true; it.start() }
            }

            // Reset error counter every 60s so transient errors don't linger.
            // Bound to THIS process; stop() interrupts it (one reset thread at a time).
            errorResetThread?.interrupt()
            errorResetThread = Thread {
                try {
                    while (proc.isAlive) {
                        Thread.sleep(60_000L)
                        _recentErrorCount.set(0)
                    }
                } catch (_: InterruptedException) {}
            }.also { it.isDaemon = true; it.start() }

            // Wait a bit for xray to start listening (stop early if it dies).
            val waitUntil = System.nanoTime() + STARTUP_WAIT_MS * 1_000_000
            while (proc.isAlive && System.nanoTime() < waitUntil) delay(STARTUP_POLL_MS)

            val alive = proc.isAlive
            // The process is dead: let the reader drain the pipe to EOF (bounded) before the
            // error lines are judged — a fixed short wait raced it and lost the panic text.
            if (!alive) readerThread.join(READER_DRAIN_MS)
            if (!alive && geoDataError.get() && allowGeoRecovery) {
                // geoip/geosite unreadable: fall back to the previous set or the bundled assets
                // and retry once — only if the files really are damaged (a "common/geodata" error
                // can also be e.g. a missing tag) and at most once per process.
                val store = GeoDataStore.forContext(context)
                if (!store.activeLooksDamaged()) {
                    Log.w(TAG, "Xray reported a geodata error, but the geo files are intact — not recovering")
                } else if (!geoRecoveryUsed.compareAndSet(false, true)) {
                    Log.w(TAG, "Xray rejected geo files again — recovery already used in this process")
                } else {
                    Log.w(TAG, "Xray rejected geo files — recovering and retrying")
                    if (store.recover() != null) {
                        return@withContext start(xrayConfigJson, allowGeoRecovery = false)
                    }
                }
            }
            if (alive) Log.i(TAG, "XRay started successfully")
            else Log.e(TAG, "XRay process died immediately")
            alive
        } catch (e: CancellationException) {
            // Cancelled mid-start (e.g. user hit Disconnect) — don't leave an orphan xray behind.
            stop()
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start XRay: ${e.message}")
            false
        }
    }

    fun stop() {
        errorResetThread?.interrupt()
        errorResetThread = null
        process?.let {
            try {
                it.destroy()
                if (!it.waitFor(2, TimeUnit.SECONDS)) {
                    Log.w(TAG, "XRay did not exit after SIGTERM — killing")
                    it.destroyForcibly()
                    it.waitFor(1, TimeUnit.SECONDS)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping xray: ${e.message}")
            }
        }
        process = null
        // The config holds the session proxy credentials + server secrets — don't leave it on
        // disk once the process is gone (start() rewrites it on the next run).
        try { File(context.filesDir, CONFIG_FILE).delete() } catch (_: Exception) {}
        deleteApiSocket()
        Log.i(TAG, "XRay stopped")
    }

    /**
     * Session teardown: delete every leftover xray_*.json in filesDir (main config + stale
     * micro-test configs). Test configs younger than [STALE_TEST_CONFIG_MS] are kept — a
     * concurrent micro-test may be about to start Xray with it (it deletes its own file).
     */
    fun deleteConfigs() {
        try {
            val now = System.currentTimeMillis()
            context.filesDir.listFiles { f -> f.isFile && f.name.startsWith("xray_") && f.name.endsWith(".json") }
                ?.forEach { f ->
                    val isTest = f.name.startsWith("xray_test_")
                    if (!isTest || now - f.lastModified() > STALE_TEST_CONFIG_MS) f.delete()
                }
        } catch (e: Exception) {
            Log.w(TAG, "deleteConfigs: ${e.message}")
        }
    }

    /**
     * Runs a short-lived `xray api <args>` command and returns combined stdout/stderr (or null on
     * failure). Used to probe balancer override (`bo`) / info (`bi`) support against the local API
     * inbound. Cheap and synchronous — the process exits immediately.
     */
    suspend fun xrayApi(vararg args: String): String? = withContext(Dispatchers.IO) {
        try {
            val xrayBin = BinaryInstaller.getXrayBinaryPath(context)
            val pb = ProcessBuilder(listOf(xrayBin, "api") + args).redirectErrorStream(true)
            pb.environment()["xray.location.asset"] = context.filesDir.absolutePath
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            out.trim()
        } catch (e: Exception) {
            Log.w(TAG, "xray api ${args.joinToString(" ")} failed: ${e.message}")
            null
        }
    }

    /**
     * `xray run -test` on [xrayConfigJson] (no sockets, no network; ~150 ms on a phone): the
     * pre-flight for balancer configs. Independent of the running process. Blocking — IO thread.
     * The temp config holds secrets and is deleted right after.
     */
    fun testConfig(xrayConfigJson: String, timeoutMs: Long): XrayTestRunner.Run {
        val file = File(context.filesDir, PREFLIGHT_CONFIG_FILE)
        return try {
            file.writeText(xrayConfigJson)
            XrayTestRunner.run(BinaryInstaller.getXrayBinaryPath(context), file, context.filesDir, timeoutMs)
        } catch (e: Exception) {
            XrayTestRunner.Run(null, "xray -test failed to run: ${e.message}", timedOut = false, ok = false, elapsedMs = 0)
        } finally {
            try { file.delete() } catch (_: Exception) {}
        }
    }

    private fun writeConfig(json: String): File {
        val configFile = File(context.filesDir, CONFIG_FILE)
        configFile.writeText(json)
        return configFile
    }
}
