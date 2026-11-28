package com.myappvpn.util

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs the bundled Xray as `<xray> run -test -c <config>`: Xray builds the whole config (parses
 * every outbound, loads the geo tags the routing uses) and exits — no sockets, no network.
 * Shared by the geo validator (data.geo.XrayGeoValidator) and the balancer pre-flight
 * (XrayManager.testConfig). Blocking — call on an IO thread.
 */
object XrayTestRunner {

    private const val MAX_OUTPUT = 16_384

    /**
     * @param exitCode null if the process timed out (it is killed) or couldn't be started.
     * @param ok exit 0 and "Configuration OK" printed.
     */
    data class Run(val exitCode: Int?, val output: String, val timedOut: Boolean, val ok: Boolean, val elapsedMs: Long)

    fun run(xrayExecutable: String, configFile: File, assetDir: File, timeoutMs: Long): Run {
        val started = System.nanoTime()
        fun elapsed() = (System.nanoTime() - started) / 1_000_000
        var proc: Process? = null
        return try {
            val pb = ProcessBuilder(xrayExecutable, "run", "-test", "-c", configFile.absolutePath)
                .redirectErrorStream(true)
            // The variable XrayManager sets, plus its canonical spelling (both read by Xray).
            pb.environment()["xray.location.asset"] = assetDir.absolutePath
            pb.environment()["XRAY_LOCATION_ASSET"] = assetDir.absolutePath
            val p = pb.start()
            proc = p
            val output = StringBuilder()
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        synchronized(output) { if (output.length < MAX_OUTPUT) output.appendLine(line) }
                    }
                } catch (_: Exception) {}
            }.apply { isDaemon = true; start() }
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly()
                reader.join(500)
                return Run(null, synchronized(output) { output.toString() }, timedOut = true, ok = false, elapsedMs = elapsed())
            }
            reader.join(2_000)   // the pipe hits EOF right after exit; bounded anyway
            val text = synchronized(output) { output.toString() }
            val code = p.exitValue()
            Run(code, text, timedOut = false, ok = code == 0 && text.contains("Configuration OK"), elapsedMs = elapsed())
        } catch (e: Exception) {
            Run(null, "xray -test failed to run: ${e.message}", timedOut = false, ok = false, elapsedMs = elapsed())
        } finally {
            proc?.let { if (it.isAlive) it.destroyForcibly() }
        }
    }
}
