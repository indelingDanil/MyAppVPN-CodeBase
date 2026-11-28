package com.myappvpn.util

import org.json.JSONArray
import org.json.JSONObject

/**
 * Last line of defence for the balancer config: re-checks an EMITTED proxy outbound for the value
 * classes that make Xray 26.11.9 refuse or PANIC on the whole config — whatever path the value
 * took (share link, Xray-JSON import, a stored row, a future builder bug). The parsers already
 * enforce the same rules; this only catches what slipped past them.
 *
 * Checked anywhere in the outbound (incl. xhttp downloadSettings):
 *  - `spiderX`: must survive XrayParamValidators.realitySpiderX unchanged (Go url.Parse failure =
 *    nil-pointer panic in REALITYConfig.Build — the panic names no outbound, so MyVpnService's
 *    "drop proxy-N and retry" can't recover from it);
 *  - `alpn`: only h3 / h2 / http/1.1, no duplicates ("fromMitm" in a list = config refused);
 *  - `address`: host name / IPv4 / IPv6 (no `env:NAME`, no junk).
 */
object XrayOutboundGuard {

    /** Why [outbound] must not reach Xray, or null if it passes. */
    fun problem(outbound: JSONObject): String? = check(outbound)

    private fun check(o: Any?): String? {
        when (o) {
            is JSONObject -> {
                for (k in o.keys()) {
                    val v = o.opt(k)
                    when (k) {
                        "spiderX" -> if (v !is String || XrayParamValidators.realitySpiderX(v) != v) return "spiderX"
                        "alpn" -> {
                            val list = when (v) {
                                is String -> v.split(',')
                                is JSONArray -> (0 until v.length()).map { v.opt(it) as? String }
                                else -> return "alpn"
                            }
                            if (XrayParamValidators.alpn(list).size != list.size) return "alpn"
                        }
                        "address" -> if (v !is String || XrayParamValidators.serverAddress(v) != v) return "address"
                    }
                    check(v)?.let { return it }
                }
            }
            is JSONArray -> for (i in 0 until o.length()) check(o.opt(i))?.let { return it }
        }
        return null
    }

    /**
     * Stand-in for a server whose outbound can't be emitted safely: a blackhole with the SAME tag,
     * so "proxy-N" ↔ server-id indices, balancer costs and fallbackTag stay valid. The observatory
     * marks it dead (probes never answer) and leastLoad never picks it; the rest of the pool runs.
     */
    fun quarantined(tag: String): JSONObject = JSONObject()
        .put("tag", tag)
        .put("protocol", "blackhole")
        .put("settings", JSONObject())
}
