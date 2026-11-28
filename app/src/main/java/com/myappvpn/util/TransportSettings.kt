package com.myappvpn.util

import com.myappvpn.data.model.VlessConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fills transport/security details of an Xray `streamSettings` object from the optional VLESS URI
 * params (`host`, `alpn`, `spx`, `headerType`, `mode`, `extra`, `serviceName`, `path`,
 * `authority`, `mtu`/`tti`/`seed`, `pcs`, `vcn`, `ech`, `pqv`, `fm`). Every value was validated by
 * the parser (VlessUriParser / XrayParamValidators); JSON blobs are whitelist-sanitized here
 * (XrayJsonSanitizer).
 *
 * Designed as a drop-in post-processor for `XrayConfigBuilder.buildStreamSettings(config)`: it
 * only overrides/augments keys, so calling it on the existing output is safe and idempotent.
 * Call site (end of XrayConfigBuilder.buildVlessOutbound):
 *
 *     put("streamSettings", buildStreamSettings(config).also { TransportSettings.apply(it, config) })
 */
object TransportSettings {

    fun apply(stream: JSONObject, config: VlessConfig) {
        val network = config.transport.lowercase()
        val path = config.wsPath.ifEmpty { "/" }
        val host = config.host.ifEmpty { config.sni }

        when (network) {
            "ws" -> {
                stream.put("wsSettings", JSONObject().apply {
                    put("path", path)
                    // Xray ≥24.9: dedicated `host` field (headers.Host is deprecated).
                    if (host.isNotEmpty()) put("host", host)
                    remove("headers")
                })
            }
            "httpupgrade" -> {
                stream.put("httpupgradeSettings", JSONObject().apply {
                    put("path", path)
                    if (host.isNotEmpty()) put("host", host)
                })
            }
            "xhttp", "splithttp" -> {
                // Xray accepts "splithttp" as an alias; normalise to the current name.
                stream.put("network", "xhttp")
                stream.remove("splithttpSettings")
                val mode = config.xhttpMode.ifEmpty { "auto" }
                stream.put("xhttpSettings", JSONObject().apply {
                    put("path", path)
                    if (host.isNotEmpty()) put("host", host)
                    put("mode", mode)
                    XrayJsonSanitizer.parseJsonObject(config.xhttpExtra)
                        ?.let { XrayJsonSanitizer.xhttpExtra(it, mode) }
                        ?.takeIf { it.length() > 0 }
                        ?.let { put("extra", it) }
                })
            }
            "grpc" -> {
                // `mode`: gun (default) / multi → multiMode; "guna" never gets here (parser drops it).
                stream.put("grpcSettings", JSONObject().apply {
                    if (config.grpcAuthority.isNotEmpty()) put("authority", config.grpcAuthority)
                    put("serviceName", config.grpcServiceName)
                    put("multiMode", XrayParamValidators.grpcMultiMode(config.xhttpMode) == true)
                })
            }
            "kcp", "mkcp" -> {
                stream.put("network", "kcp")
                stream.put("kcpSettings", JSONObject().apply {
                    if (config.kcpMtu > 0) put("mtu", config.kcpMtu)
                    if (config.kcpTti > 0) put("tti", config.kcpTti)
                })
            }
            "tcp", "raw" -> {
                if (config.headerType.equals("http", ignoreCase = true)) {
                    stream.put("tcpSettings", JSONObject().apply {
                        put("header", JSONObject().apply {
                            put("type", "http")
                            put("request", JSONObject().apply {
                                put("path", JSONArray().put(path))
                                if (host.isNotEmpty()) {
                                    put("headers", JSONObject().apply {
                                        put("Host", JSONArray().apply {
                                            host.split(',').map { it.trim() }
                                                .filter { it.isNotEmpty() }
                                                .forEach { put(it) }
                                        })
                                    })
                                }
                            })
                        })
                    })
                } else if (!stream.has("tcpSettings")) {
                    stream.put("tcpSettings", JSONObject())
                }
            }
        }

        when (config.security) {
            "reality" -> {
                val reality = stream.optJSONObject("realitySettings") ?: JSONObject().also {
                    stream.put("realitySettings", it)
                }
                // Re-validated at emission too: a spiderX Go's url.Parse rejects PANICS Xray.
                reality.put("spiderX", XrayParamValidators.realitySpiderX(config.spiderX))
                if (config.mldsa65Verify.isNotEmpty()) reality.put("mldsa65Verify", config.mldsa65Verify)
            }
            "tls" -> {
                val tls = stream.optJSONObject("tlsSettings") ?: JSONObject().also {
                    stream.put("tlsSettings", it)
                }
                val alpn = XrayParamValidators.alpn(config.alpn)
                if (alpn.isNotEmpty()) {
                    tls.put("alpn", JSONArray().apply { alpn.forEach { put(it) } })
                }
                // `allowInsecure` is gone from Xray (whole config refused): pcs / vcn replace it.
                if (config.pinnedPeerCertSha256.isNotEmpty()) tls.put("pinnedPeerCertSha256", config.pinnedPeerCertSha256)
                if (config.verifyPeerCertByName.isNotEmpty()) tls.put("verifyPeerCertByName", config.verifyPeerCertByName)
                // Forces ECH (Xray #6032) — only ever present when the link itself carried `ech`.
                if (config.echConfigList.isNotEmpty()) tls.put("echConfigList", config.echConfigList)
            }
        }

        applyFinalMask(stream, config, network)
    }

    /**
     * streamSettings.finalmask from the link's sanitized `fm`; for mKCP the legacy `seed` /
     * `headerType` become `mkcp-legacy` udp masks (Xray 26.x moved them out of kcpSettings) when
     * `fm` brings no udp masks of its own — same order as v2rayN: seed (or bare = "original"
     * obfuscation) first, then the header.
     */
    private fun applyFinalMask(stream: JSONObject, config: VlessConfig, network: String) {
        val fm = XrayJsonSanitizer.parseJsonObject(config.finalMask) ?: JSONObject()
        if ((network == "kcp" || network == "mkcp") && fm.optJSONArray("udp") == null) {
            val header = XrayParamValidators.kcpHeader(config.headerType).orEmpty()
            fm.put("udp", JSONArray().apply {
                put(JSONObject().put("type", "mkcp-legacy").apply {
                    if (config.kcpSeed.isNotEmpty()) put("settings", JSONObject().put("value", config.kcpSeed))
                })
                if (header.isNotEmpty()) {
                    put(JSONObject().put("type", "mkcp-legacy").put("settings", JSONObject().put("header", header)))
                }
            })
        }
        if (fm.length() > 0) stream.put("finalmask", fm)
    }
}
