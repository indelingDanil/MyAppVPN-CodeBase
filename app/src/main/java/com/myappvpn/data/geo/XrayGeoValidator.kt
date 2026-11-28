package com.myappvpn.data.geo

import android.content.Context
import com.myappvpn.util.BinaryInstaller
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Checks that a directory holds geo files the bundled Xray can actually load. */
interface GeoValidator {
    /** null = valid; otherwise a short reason. */
    suspend fun validate(dir: File): String?
}

/**
 * Runs the bundled Xray (`libcore.so`, started exactly like XrayManager does) with
 * `run -test` on a tiny routing-only config that references [GeoDataSource.REQUIRED_GEOIP_TAGS] /
 * [GeoDataSource.REQUIRED_GEOSITE_TAGS], with the asset location pointed at [dir]. Building the
 * routing rules loads and decodes those tags from the staged files, so a truncated / corrupt /
 * wrong-format file (or one missing a tag our routing uses) makes Xray exit non-zero
 * ("common/geodata: …"). `-test` exits right after building the config — no sockets are opened.
 */
@Singleton
class XrayGeoValidator @Inject constructor(
    @ApplicationContext private val context: Context,
) : GeoValidator {

    companion object {
        private const val TIMEOUT_S = 30L
        private const val CONFIG_NAME = "geo_test.json"

        fun testConfig(): String = JSONObject().apply {
            put("log", JSONObject().put("loglevel", "none"))
            put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct"))
                .put(JSONObject().put("protocol", "blackhole").put("tag", "block")))
            put("routing", JSONObject().put("rules", JSONArray()
                .put(JSONObject().put("type", "field").put("outboundTag", "direct")
                    .put("ip", JSONArray(GeoDataSource.REQUIRED_GEOIP_TAGS.map { "geoip:$it" })))
                .put(JSONObject().put("type", "field").put("outboundTag", "block")
                    .put("domain", JSONArray(GeoDataSource.REQUIRED_GEOSITE_TAGS.map { "geosite:$it" })))))
        }.toString()
    }

    override suspend fun validate(dir: File): String? = withContext(Dispatchers.IO) {
        val config = File(dir, CONFIG_NAME)
        var proc: Process? = null
        try {
            config.writeText(testConfig())
            val pb = ProcessBuilder(BinaryInstaller.getXrayExecutablePath(context), "run", "-test", "-c", config.absolutePath)
                .redirectErrorStream(true)
            // Same variable XrayManager sets, plus its canonical spelling (both read by Xray).
            pb.environment()["xray.location.asset"] = dir.absolutePath
            pb.environment()["XRAY_LOCATION_ASSET"] = dir.absolutePath
            val p = pb.start()
            proc = p
            val output = StringBuilder()
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        synchronized(output) { if (output.length < 8_192) output.appendLine(line) }
                    }
                } catch (_: Exception) {}
            }.apply { isDaemon = true; start() }
            if (!p.waitFor(TIMEOUT_S, TimeUnit.SECONDS)) return@withContext "xray -test timed out"
            reader.join(2_000)
            val text = synchronized(output) { output.toString() }
            if (p.exitValue() == 0 && text.contains("Configuration OK")) null
            else "xray -test exit ${p.exitValue()}: " +
                (text.lineSequence().lastOrNull { it.contains("geodata") || it.contains("Failed") } ?: text.takeLast(300)).trim()
        } catch (e: Exception) {
            "xray -test failed to run: ${e.message}"
        } finally {
            proc?.let { if (it.isAlive) it.destroyForcibly() }
            config.delete()
        }
    }
}
