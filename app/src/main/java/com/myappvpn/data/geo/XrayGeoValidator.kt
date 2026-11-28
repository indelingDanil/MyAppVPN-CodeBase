package com.myappvpn.data.geo

import android.content.Context
import com.myappvpn.util.BinaryInstaller
import com.myappvpn.util.XrayTestRunner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Checks that a directory holds geo files the bundled Xray can actually load. */
interface GeoValidator {
    /** null = valid; otherwise a short reason. */
    suspend fun validate(dir: File): String?
}

/**
 * Runs the bundled Xray (`libcore.so`, via [XrayTestRunner] — same binary XrayManager starts) with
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
        try {
            config.writeText(testConfig())
            val run = XrayTestRunner.run(BinaryInstaller.getXrayExecutablePath(context), config, dir, TIMEOUT_S * 1000)
            when {
                run.ok -> null
                run.timedOut -> "xray -test timed out"
                run.exitCode == null -> run.output.trim()
                else -> "xray -test exit ${run.exitCode}: " +
                    (run.output.lineSequence().lastOrNull { it.contains("geodata") || it.contains("Failed") } ?: run.output.takeLast(300)).trim()
            }
        } catch (e: Exception) {
            "xray -test failed to run: ${e.message}"
        } finally {
            config.delete()
        }
    }
}
