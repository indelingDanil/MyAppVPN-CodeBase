package com.myappvpn.util

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger

/**
 * Whitelist sanitizers for JSON fragments that arrive verbatim inside share links (`extra`, `fm`).
 *
 * Xray unmarshals them strictly and refuses the WHOLE config on one bad field — in Auto mode that
 * kills every balancer outbound. So only fields known in Xray v26.11.9 (infra/conf
 * transport_method.go SplitHTTPConfig, transport_finalmask.go) pass, each coerced to the type and
 * value set Xray's Build() accepts; everything else is dropped.
 */
object XrayJsonSanitizer {

    // ── XHTTP `extra` ────────────────────────────────────────────────────────────────────────

    private val PADDING_PLACEMENTS = setOf("cookie", "header", "query", "queryInHeader")
    private val PADDING_METHODS = setOf("repeat-x", "tokenish")
    private val ID_PLACEMENTS = setOf("path", "cookie", "header", "query")
    private val SESSION_TABLES = mapOf(
        "ALPHABET" to 26, "Alphabet" to 52, "BASE36" to 36, "Base62" to 62, "HEX" to 16,
        "alphabet" to 26, "base36" to 36, "hex" to 16, "number" to 10,
    )
    private val HTTP_TOKEN = Regex("^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}$")
    private val HTTP_METHOD = Regex("^[A-Za-z]{1,16}$")
    private val MIN_SESSION_ROOM: BigInteger = BigInteger.valueOf(2L shl 30)

    /**
     * XHTTP `extra` object → sanitized copy. [mode] is the EFFECTIVE mode (the URI `mode`; Xray
     * overwrites extra.mode with it), needed for the packet-up-only options. [allowDownload] =
     * whether `downloadSettings` may be kept (never inside a downloadSettings itself).
     */
    fun xhttpExtra(src: JSONObject, mode: String, allowDownload: Boolean = true): JSONObject {
        val out = JSONObject()
        val packetUp = mode == "packet-up"
        src.optJSONObject("headers")?.let { h ->
            val clean = JSONObject()
            h.keys().forEach { k ->
                // Xray: `"headers" can't contain "host"` (any case) → whole config refused.
                if (k.equals("host", ignoreCase = true) || !HTTP_TOKEN.matches(k)) return@forEach
                (h.opt(k) as? String)?.let { clean.put(k, it) }
            }
            if (clean.length() > 0) out.put("headers", clean)
        }
        // xPaddingBytes with a 0 end ("0", "0-100") → "xPaddingBytes cannot be disabled" → refused.
        range(src.opt("xPaddingBytes"))?.takeIf { rangeMin(it) > 0 }?.let { out.put("xPaddingBytes", it) }
        for (k in listOf("scMaxEachPostBytes", "scMinPostsIntervalMs", "scStreamUpServerSecs", "uplinkChunkSize")) {
            range(src.opt(k))?.let { out.put(k, it) }
        }
        number(src.opt("scMaxBufferedPosts"))?.let { out.put("scMaxBufferedPosts", it) }
        for (k in listOf("noGRPCHeader", "noSSEHeader", "xPaddingObfsMode")) {
            bool(src.opt(k))?.let { out.put(k, it) }
        }

        // Padding obfuscation (Xray #6258).
        for (k in listOf("xPaddingKey", "xPaddingHeader")) token(src.opt(k))?.let { out.put(k, it) }
        enumValue(src.opt("xPaddingPlacement"), PADDING_PLACEMENTS)?.let { out.put("xPaddingPlacement", it) }
        enumValue(src.opt("xPaddingMethod"), PADDING_METHODS)?.let { out.put("xPaddingMethod", it) }

        // Uplink method / data placement: GET, cookie and header only in packet-up mode.
        (src.opt("uplinkHTTPMethod") as? String)?.trim()?.uppercase()
            ?.takeIf { HTTP_METHOD.matches(it) && (it != "GET" || packetUp) }
            ?.let { out.put("uplinkHTTPMethod", it) }
        (src.opt("uplinkDataPlacement") as? String)?.trim()
            ?.takeIf { it == "auto" || it == "body" || (packetUp && (it == "cookie" || it == "header")) }
            ?.let { out.put("uplinkDataPlacement", it) }
        token(src.opt("uplinkDataKey"))?.let { out.put("uplinkDataKey", it) }

        // Session id / sequence placement.
        enumValue(src.opt("sessionIDPlacement"), ID_PLACEMENTS)?.let { out.put("sessionIDPlacement", it) }
        enumValue(src.opt("seqPlacement"), ID_PLACEMENTS)?.let { out.put("seqPlacement", it) }
        for (k in listOf("sessionIDKey", "seqKey")) token(src.opt(k))?.let { out.put(k, it) }
        sessionIdTable(src)?.let { (table, length) ->
            out.put("sessionIDTable", table)
            out.put("sessionIDLength", length)
        }

        src.optJSONObject("xmux")?.let { x ->
            val clean = JSONObject()
            for (k in listOf("maxConcurrency", "maxConnections", "cMaxReuseTimes", "hMaxRequestTimes", "hMaxReusableSecs")) {
                range(x.opt(k))?.let { clean.put(k, it) }
            }
            number(x.opt("hKeepAlivePeriod"))?.let { clean.put("hKeepAlivePeriod", it) }
            // "maxConnections cannot be specified together with maxConcurrency" → keep maxConnections.
            if (clean.has("maxConnections") && clean.has("maxConcurrency") &&
                rangeMax(clean.get("maxConnections")) > 0 && rangeMax(clean.get("maxConcurrency")) > 0
            ) clean.remove("maxConcurrency")
            if (clean.length() > 0) out.put("xmux", clean)
        }
        // `Can not use "downloadSettings" in "stream-one" mode.`
        if (allowDownload && mode != "stream-one") {
            src.optJSONObject("downloadSettings")?.let(::downloadSettings)?.let { out.put("downloadSettings", it) }
        }
        return out
    }

    /**
     * sessionIDTable (+ sessionIDLength): predefined name or a custom ASCII table; the length range
     * must start > 0 and the id space must hold ≥ 2^31 ids (Xray's check) — else both dropped.
     */
    private fun sessionIdTable(src: JSONObject): Pair<String, Any>? {
        val table = (src.opt("sessionIDTable") as? String)?.takeIf { it.isNotEmpty() } ?: return null
        val size = SESSION_TABLES[table]
            ?: table.takeIf { t -> t.length <= 256 && t.all { it.code in 0x21..0x7e } }?.length
            ?: return null
        val len = range(src.opt("sessionIDLength")) ?: return null
        val lo = rangeMin(len)
        val hi = rangeMax(len)
        if (lo <= 0 || hi > 256) return null
        if (XrayParamValidators.roomSize(size, lo.toInt(), hi.toInt()) < MIN_SESSION_ROOM) return null
        return table to len
    }

    /**
     * `downloadSettings` (a nested streamSettings for the XHTTP downlink) → a minimal, safe copy:
     * address + port (Xray dereferences the destination without a nil check — missing = panic),
     * network xhttp, security tls/reality only (never plaintext), whitelisted tls/reality fields and
     * an xhttpSettings sanitized like `extra` (without a nested downloadSettings). Anything off → null.
     */
    private fun downloadSettings(src: JSONObject): JSONObject? {
        // A real Address (infra/conf common.go): no `env:NAME`, only host name / IPv4 / IPv6.
        val address = XrayParamValidators.serverAddress(src.opt("address") as? String) ?: return null
        val port = number(src.opt("port"))?.takeIf { it in 1..65535 } ?: return null
        val network = (src.opt("network") as? String)?.lowercase() ?: "xhttp"
        if (network != "xhttp" && network != "splithttp") return null
        val out = JSONObject().put("address", address).put("port", port).put("network", "xhttp")
        when ((src.opt("security") as? String)?.lowercase()) {
            "tls" -> {
                val t = src.optJSONObject("tlsSettings") ?: JSONObject()
                out.put("security", "tls")
                out.put("tlsSettings", JSONObject().apply {
                    (t.opt("serverName") as? String)?.takeIf { HOST.matches(it) }?.let { put("serverName", it) }
                    fingerprint(t.opt("fingerprint"))?.let { put("fingerprint", it) }
                    alpnList(t.opt("alpn"))?.let { put("alpn", it) }
                    XrayParamValidators.certPins(t.opt("pinnedPeerCertSha256") as? String)
                        .takeIf { it.isNotEmpty() }?.let { put("pinnedPeerCertSha256", it) }
                    XrayParamValidators.peerNames(t.opt("verifyPeerCertByName") as? String)
                        .takeIf { it.isNotEmpty() }?.let { put("verifyPeerCertByName", it) }
                })
            }
            "reality" -> {
                val r = src.optJSONObject("realitySettings") ?: return null
                val key = XrayParamValidators.realityPublicKey(
                    (r.opt("password") as? String) ?: (r.opt("publicKey") as? String)) ?: return null
                val sid = XrayParamValidators.realityShortId(r.opt("shortId") as? String) ?: return null
                out.put("security", "reality")
                out.put("realitySettings", JSONObject().apply {
                    (r.opt("serverName") as? String)?.takeIf { HOST.matches(it) }?.let { put("serverName", it) }
                    put("fingerprint", fingerprint(r.opt("fingerprint")) ?: "chrome")
                    put("publicKey", key)
                    put("shortId", sid)
                    put("spiderX", XrayParamValidators.realitySpiderX(r.opt("spiderX") as? String))
                    XrayParamValidators.mldsa65Verify(r.opt("mldsa65Verify") as? String)
                        .takeIf { it.isNotEmpty() }?.let { put("mldsa65Verify", it) }
                })
            }
            else -> return null
        }
        val x = src.optJSONObject("xhttpSettings") ?: src.optJSONObject("splithttpSettings") ?: JSONObject()
        val mode = (x.opt("mode") as? String)?.takeIf { it in XrayParamValidators.XHTTP_MODES } ?: "auto"
        out.put("xhttpSettings", xhttpExtra(x, mode, allowDownload = false).apply {
            put("path", (x.opt("path") as? String)?.takeIf { it.startsWith("/") } ?: "/")
            (x.opt("host") as? String)?.takeIf { HOST.matches(it) }?.let { put("host", it) }
            put("mode", mode)
        })
        return out
    }

    // ── finalmask (`fm`) ─────────────────────────────────────────────────────────────────────

    /** Outcome of [finalMask]: a sanitized object (null = nothing left) or "server unusable". */
    sealed class MaskResult {
        data class Ok(val finalmask: JSONObject?) : MaskResult()
        /** The link needs a mask we can't pass safely (server-paired obfuscation) → drop the server. */
        data class Unsupported(val type: String) : MaskResult()
    }

    // Masks the SERVER must mirror: without them the server can't be reached, so a link that
    // needs one we don't support is dropped (not silently degraded into a dead server).
    private val SERVER_PAIRED_TCP = setOf("header-custom", "sudoku", "xmc")
    private val SERVER_PAIRED_UDP = setOf("header-custom", "sudoku", "xdns", "xicmp", "realm")
    // Client-only masks we don't pass (optional tuning / receiving-side filters) → silently dropped.
    private val CLIENT_ONLY_DROPPED = setOf("filter", "noise", "udphop")
    private val UDP_NETWORKS = setOf("kcp", "mkcp")

    /**
     * Share-link `fm` (finalmask JSON) for a VLESS stream on [network]:
     *  - tcp: `fragment` (validated like FragmentMask.Build; invalid ones dropped) — only for
     *    TCP-based networks;
     *  - udp: `mkcp-legacy`, `salamander` — only for mKCP (UDP masks do nothing on TCP);
     *  - quicParams: dropped (QUIC tuning, VLESS doesn't use it);
     *  - a server-paired mask we don't support, or an unknown type → [MaskResult.Unsupported].
     */
    fun finalMask(src: JSONObject, network: String): MaskResult {
        val udpNet = network.lowercase() in UDP_NETWORKS
        val out = JSONObject()

        val tcp = JSONArray()
        src.optJSONArray("tcp")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val type = m.optString("type").lowercase()
                when {
                    type == "fragment" -> if (!udpNet) fragment(m.optJSONObject("settings"))?.let { tcp.put(maskOf(type, it)) }
                    type in SERVER_PAIRED_TCP -> if (!udpNet) return MaskResult.Unsupported(type)
                    type in CLIENT_ONLY_DROPPED -> Unit
                    else -> return MaskResult.Unsupported(type)
                }
            }
        }
        if (tcp.length() > 0) out.put("tcp", tcp)

        val udp = JSONArray()
        src.optJSONArray("udp")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val type = m.optString("type").lowercase()
                val settings = m.optJSONObject("settings") ?: JSONObject()
                when {
                    !udpNet -> Unit   // UDP masks don't apply to TCP-based transports
                    type == "mkcp-legacy" -> udp.put(maskOf(type, mkcpLegacy(settings) ?: return MaskResult.Unsupported(type)))
                    type == "salamander" -> udp.put(maskOf(type, salamander(settings) ?: return MaskResult.Unsupported(type)))
                    type in SERVER_PAIRED_UDP -> return MaskResult.Unsupported(type)
                    type in CLIENT_ONLY_DROPPED -> Unit
                    else -> return MaskResult.Unsupported(type)
                }
            }
        }
        if (udp.length() > 0) out.put("udp", udp)
        return MaskResult.Ok(out.takeIf { it.length() > 0 })
    }

    /**
     * Hysteria2 finalmask `udp` masks (share-link `fm` or JSON finalmask) — the [finalMask] rules
     * applied to a QUIC transport: one `salamander` (validated, gecko `packetSize` kept) →
     * Ok({password[, packetSize]}); none → Ok(null); client-only masks (udphop / noise / filter)
     * dropped; a server-paired mask (realm / xdns / xicmp / sudoku / header-custom), mkcp-legacy,
     * an unknown type, an invalid salamander or more than one salamander → [MaskResult.Unsupported]
     * (the server only answers through exactly those masks — drop it rather than keep a dead row).
     */
    fun hysteriaUdpMasks(udp: JSONArray?): MaskResult {
        var salamander: JSONObject? = null
        for (i in 0 until (udp?.length() ?: 0)) {
            val m = udp!!.optJSONObject(i) ?: continue
            val type = m.optString("type").lowercase()
            when (type) {
                "salamander" -> {
                    if (salamander != null) return MaskResult.Unsupported(type)
                    salamander = salamander(m.optJSONObject("settings") ?: JSONObject())
                        ?: return MaskResult.Unsupported(type)
                }
                in CLIENT_ONLY_DROPPED -> Unit
                else -> return MaskResult.Unsupported(type)
            }
        }
        return MaskResult.Ok(salamander)
    }

    private fun maskOf(type: String, settings: JSONObject): JSONObject =
        JSONObject().put("type", type).put("settings", settings)

    private val PACKETS_RANGE = Regex("""^(\d{1,9})(?:-(\d{1,9}))?$""")

    /**
     * FragmentMask: packets "tlshello" | "" | "a-b" (a ≥ 1); length/delay/maxSplit ranges;
     * lengths/delays arrays of ranges. Xray: the last lengths entry (or `length`) min can't be 0.
     */
    internal fun fragment(s: JSONObject?): JSONObject? {
        s ?: return null
        val out = JSONObject()
        when (val p = s.opt("packets")) {
            null -> Unit
            is String -> {
                val v = p.trim().lowercase()
                if (v == "tlshello") out.put("packets", "tlshello")
                else if (v.isNotEmpty()) {
                    val m = PACKETS_RANGE.matchEntire(v) ?: return null
                    val a = m.groupValues[1].toLong()
                    val b = m.groupValues[2].ifEmpty { m.groupValues[1] }.toLong()
                    if (minOf(a, b) < 1 || maxOf(a, b) > Int.MAX_VALUE) return null
                    out.put("packets", v)
                }
            }
            else -> return null
        }
        val lengths = rangeList(s.opt("lengths"))?.let(::ascendingList) ?: return null
        val delays = rangeList(s.opt("delays"))?.let(::ascendingList) ?: return null
        if (lengths.length() > 0) {
            if (rangeMin(lengths.get(lengths.length() - 1)) == 0L) return null
            out.put("lengths", lengths)
        } else {
            val len = range(s.opt("length"))?.let(::ascending) ?: return null
            if (rangeMin(len) == 0L) return null
            out.put("length", len)
        }
        if (delays.length() > 0) out.put("delays", delays)
        else if (s.has("delay")) out.put("delay", range(s.opt("delay"))?.let(::ascending) ?: return null)
        if (s.has("maxSplit")) out.put("maxSplit", range(s.opt("maxSplit"))?.let(::ascending) ?: return null)
        return out
    }

    /**
     * A [range] value in its ascending spelling: "200-100" → "100-200", "7-7" → 7 (Xray orders
     * Int32Range itself, so this is semantically neutral). Every fragment mask that comes from a
     * server (link `fm`, Xray-JSON finalmask / dialerProxy fragment) passes [fragment], so its
     * ranges are NEVER descending — XrayConfigBuilder's own "Обход DPI" mask uses descending ranges
     * precisely so it can be told apart from a server mask with the same values.
     */
    private fun ascending(v: Any): Any {
        if (v !is String) return v
        val (a, b) = rangeBounds(v) ?: return v
        return if (a == b) a else "${minOf(a, b)}-${maxOf(a, b)}"
    }

    private fun ascendingList(arr: JSONArray): JSONArray =
        JSONArray().apply { for (i in 0 until arr.length()) put(ascending(arr.get(i))) }

    /** True if [v] is a "max-min" range string (never produced by [fragment]). */
    fun isDescendingRange(v: Any?): Boolean {
        if (v !is String) return false
        val (a, b) = rangeBounds(v.trim()) ?: return false
        return a > b
    }

    private val MKCP_HEADERS = setOf("dns", "dtls", "srtp", "utp", "wechat", "wireguard")

    /** MkcpLegacy {header, value}: header "" (value = AES-GCM seed, "" = original) or a known type. */
    private fun mkcpLegacy(s: JSONObject): JSONObject? {
        val header = (s.opt("header") ?: "") as? String ?: return null
        val value = (s.opt("value") ?: "") as? String ?: return null
        if (header.isNotEmpty() && header.lowercase() !in MKCP_HEADERS) return null
        return JSONObject().apply {
            if (header.isNotEmpty()) put("header", header.lowercase())
            if (value.isNotEmpty()) put("value", value)
        }
    }

    /** Salamander {password, packetSize?}: packetSize (gecko) must be within 1..2048. */
    private fun salamander(s: JSONObject): JSONObject? {
        val pw = (s.opt("password") as? String)?.takeIf { it.isNotEmpty() } ?: return null
        val out = JSONObject().put("password", pw)
        if (s.has("packetSize")) {
            val ps = range(s.opt("packetSize")) ?: return null
            if (rangeMax(ps) > 0) {
                if (rangeMin(ps) <= 0 || rangeMax(ps) > 2048) return null
                out.put("packetSize", ps)
            }
        }
        return out
    }

    // ── value helpers ────────────────────────────────────────────────────────────────────────

    private val HOST = Regex("""^[A-Za-z0-9.\-:\[\]_]{1,255}$""")
    private val RANGE = Regex("""^\d+(-\d+)?$""")

    /** Xray Int32Range: a non-negative int32 or a "min-max" string of them. */
    internal fun range(v: Any?): Any? = when (v) {
        is Number -> v.toLong().takeIf { it in 0..Int.MAX_VALUE && v.toDouble() == it.toDouble() }
        is String -> v.trim().takeIf { RANGE.matches(it) && rangeBounds(it) != null }
            ?.let { s -> s.toLongOrNull() ?: s }
        else -> null
    }

    /** JSON array of [range] values; null if any entry is invalid; empty array if absent. */
    private fun rangeList(v: Any?): JSONArray? {
        if (v == null) return JSONArray()
        val arr = v as? JSONArray ?: return null
        val out = JSONArray()
        for (i in 0 until arr.length()) out.put(range(arr.opt(i)) ?: return null)
        return out
    }

    /** "a-b" / "a" → (a, b) when both fit in int32; else null. */
    private fun rangeBounds(s: String): Pair<Long, Long>? {
        val parts = s.split('-').map { it.toLongOrNull() ?: return null }
        if (parts.any { it > Int.MAX_VALUE }) return null
        return parts.first() to parts.last()
    }

    /** Lower / upper end of a value produced by [range] (Xray orders "max-min" itself). */
    internal fun rangeMin(v: Any): Long = when (v) {
        is Number -> v.toLong()
        else -> rangeBounds(v.toString())?.let { minOf(it.first, it.second) } ?: 0
    }

    internal fun rangeMax(v: Any): Long = when (v) {
        is Number -> v.toLong()
        else -> rangeBounds(v.toString())?.let { maxOf(it.first, it.second) } ?: 0
    }

    /** Plain non-negative integer (accepts a numeric string). */
    private fun number(v: Any?): Long? = when (v) {
        is Number -> v.toLong()
        is String -> v.trim().toLongOrNull()
        else -> null
    }?.takeIf { it >= 0 }

    private fun bool(v: Any?): Boolean? = when (v) {
        is Boolean -> v
        is String -> v.trim().lowercase().toBooleanStrictOrNull()
        else -> null
    }

    private fun token(v: Any?): String? = (v as? String)?.trim()?.takeIf { HTTP_TOKEN.matches(it) }

    private fun enumValue(v: Any?, allowed: Set<String>): String? = (v as? String)?.takeIf { it in allowed }

    private fun fingerprint(v: Any?): String? =
        (v as? String)?.lowercase()?.takeIf { it in XrayParamValidators.KNOWN_FINGERPRINTS }

    /** `alpn` (array or comma string) → validated JSON array (XrayParamValidators.alpn); null if empty. */
    private fun alpnList(v: Any?): JSONArray? {
        val raw = when (v) {
            is JSONArray -> (0 until v.length()).map { v.opt(it) as? String }
            is String -> listOf(v)
            else -> return null
        }
        return XrayParamValidators.alpn(raw).takeIf { it.isNotEmpty() }?.let { JSONArray(it) }
    }

    /** Non-blank string that parses as a JSON object → the object; anything else → null. */
    fun parseJsonObject(raw: String): JSONObject? {
        if (raw.isBlank()) return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }
}
