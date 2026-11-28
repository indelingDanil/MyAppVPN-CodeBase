package com.myappvpn.data.parser

import com.myappvpn.data.model.VlessConfig
import com.myappvpn.data.model.ServerProfile
import com.myappvpn.util.IpLiteral
import com.myappvpn.util.ShadowsocksMethods
import com.myappvpn.util.XrayConfigBuilder
import com.myappvpn.util.XrayJsonSanitizer
import com.myappvpn.util.XrayParamValidators
import java.security.MessageDigest

object VlessUriParser {

    /**
     * Parse a VLESS URI into VlessConfig.
     * Format: vless://UUID@host:port?params#fragment
     */
    fun parse(uri: String): VlessConfig? {
        // Servers from Xray-JSON subscriptions store their sanitized outbound JSON instead of a link.
        if (XrayJsonImporter.isStoredOutbound(uri)) return XrayJsonImporter.parseStored(uri)
        if (hysteria2Prefix(uri) != null) return parseHysteria2(uri)
        if (hasScheme(uri, TROJAN_SCHEME)) return parseTrojan(uri)
        if (hasScheme(uri, SS_SCHEME)) return parseShadowsocks(uri)
        return parseVless(uri)
    }

    private const val VLESS_SCHEME = "vless://"
    private const val TROJAN_SCHEME = "trojan://"
    private const val SS_SCHEME = "ss://"

    private fun hasScheme(uri: String, scheme: String): Boolean =
        uri.regionMatches(0, scheme, 0, scheme.length, ignoreCase = true)

    // ── Hysteria2 ───────────────────────────────────────────────────────────────

    private const val HY2_SCHEME = "hysteria2://"
    private const val HY2_ALIAS = "hy2://"

    /** The Hysteria2 scheme prefix [uri] starts with ("hysteria2://" or the "hy2://" alias), any case; else null. */
    internal fun hysteria2Prefix(uri: String): String? = when {
        uri.regionMatches(0, HY2_SCHEME, 0, HY2_SCHEME.length, ignoreCase = true) -> uri.substring(0, HY2_SCHEME.length)
        uri.regionMatches(0, HY2_ALIAS, 0, HY2_ALIAS.length, ignoreCase = true) -> uri.substring(0, HY2_ALIAS.length)
        else -> null
    }

    /** True if [line] (already trimmed) is a share link of a supported protocol. */
    fun isSupportedLink(line: String): Boolean =
        hasScheme(line, VLESS_SCHEME) || hysteria2Prefix(line) != null ||
            hasScheme(line, TROJAN_SCHEME) || hasScheme(line, SS_SCHEME)

    private val HY2_CONGESTIONS = setOf("bbr", "reno", "brutal")   // force-brutal needs `up` → not supported

    /**
     * Official Hysteria2 share link:
     * `hysteria2://AUTH@HOST:PORT/?sni=..&insecure=0|1&pinSHA256=..&obfs=salamander&obfs-password=..&alpn=..&mport=..#NAME`
     * (`hy2://` is an alias). Plus the Xray-style `fm` param (finalmask JSON) used by some
     * providers: `quicParams.{congestion,maxIdleTimeout,keepAlivePeriod}` and `udp` salamander masks.
     *
     * Rules (null = server skipped):
     *  - AUTH = the whole userinfo, percent-decoded ("user:pass" kept as one string); must be non-empty.
     *  - Port hopping is NOT supported: an authority port list/range ("443,5000-6000") → its FIRST
     *    port is used; `mport` is ignored. Port must be 1..65535 (absent → 443).
     *  - `obfs` other than salamander, or salamander without a password → skipped (can't connect).
     *  - `pinSHA256`: colons stripped, lowercased; entries that aren't 32-byte hex are dropped
     *    (Xray would refuse the WHOLE config on a bad pin — in Auto that kills the balancer).
     *  - `insecure=1` is ignored: Xray 26.x refuses to start with `allowInsecure` after 2026-06-01.
     *    Such a server only works if its cert verifies (or via pinSHA256).
     */
    private fun parseHysteria2(uri: String): VlessConfig? = runCatching {
        val prefix = hysteria2Prefix(uri) ?: return null
        val fragmentIdx = uri.indexOf('#')
        val name = if (fragmentIdx >= 0) percentDecode(uri.substring(fragmentIdx + 1)) else ""
        val withoutScheme = (if (fragmentIdx >= 0) uri.substring(0, fragmentIdx) else uri).substring(prefix.length)

        val queryIdx = withoutScheme.indexOf('?')
        val beforeQuery = if (queryIdx >= 0) withoutScheme.substring(0, queryIdx) else withoutScheme
        val queryString = if (queryIdx >= 0) withoutScheme.substring(queryIdx + 1) else ""

        // userinfo may itself contain an (unencoded) '@' → split at the LAST '@' before the query.
        val atIdx = beforeQuery.lastIndexOf('@')
        if (atIdx <= 0) return null
        val auth = percentDecode(beforeQuery.substring(0, atIdx)).trim()
        if (auth.isEmpty()) return null
        val authority = beforeQuery.substring(atIdx + 1).substringBefore('/')
        val (rawAddress, port) = parseHostPort(firstHopPort(authority)) ?: return null
        val address = XrayParamValidators.serverAddress(rawAddress) ?: return null

        val params = parseQueryParams(queryString)

        val obfs = params["obfs"].orEmpty().trim().lowercase()
        var obfsPassword = ""
        if (obfs.isNotEmpty() && obfs != "none") {
            if (obfs != "salamander") return null
            obfsPassword = params["obfs-password"].orEmpty()
            if (obfsPassword.isEmpty()) return null
        }

        var congestion = ""
        var maxIdle = 0
        var keepAlive = 0
        var obfsPacketSize = ""
        params["fm"]?.takeIf { it.isNotBlank() }?.let { raw ->
            val fm = XrayJsonSanitizer.parseJsonObject(raw)
                ?: XrayJsonSanitizer.parseJsonObject(raw.replace('+', ' '))
                ?: return@let
            fm.optJSONObject("quicParams")?.let { q ->
                congestion = q.optString("congestion").trim().lowercase().takeIf { it in HY2_CONGESTIONS }.orEmpty()
                // Same bounds Xray's HysteriaConfig.Build enforces — out-of-range = refused config.
                maxIdle = q.optInt("maxIdleTimeout", 0).takeIf { it in 4..120 } ?: 0
                keepAlive = q.optInt("keepAlivePeriod", 0).takeIf { it in 2..60 } ?: 0
            }
            // udp masks: same rules as XrayJsonSanitizer.finalMask — a server-paired / unknown
            // mask we can't pass → the server is dropped (it would never answer); a salamander
            // keeps its gecko `packetSize`; client-only masks are dropped.
            val salamander = when (val r = XrayJsonSanitizer.hysteriaUdpMasks(fm.optJSONArray("udp"))) {
                is XrayJsonSanitizer.MaskResult.Unsupported -> return null
                is XrayJsonSanitizer.MaskResult.Ok -> r.finalmask
            }
            if (obfsPassword.isEmpty() && salamander != null) {
                obfsPassword = salamander.getString("password")
                obfsPacketSize = salamander.opt("packetSize")?.toString().orEmpty()
            }
        }

        // `pcs` = the Xray share-link name of the same pin list (some generators use it for hy2 too).
        val pins = XrayParamValidators.certPins(params["pinSHA256"] ?: params["pcs"])

        VlessConfig(
            uuid = "",
            address = address,
            port = port,
            security = "tls",
            sni = (params["sni"] ?: params["peer"]).orEmpty().trim().ifEmpty { address },
            transport = "hysteria",
            fingerprint = "",
            name = name,
            alpn = XrayParamValidators.alpn(params["alpn"]).ifEmpty { listOf("h3") },
            protocol = VlessConfig.PROTOCOL_HYSTERIA2,
            hyAuth = auth,
            hyPinSha256 = pins,
            hyObfsPassword = obfsPassword,
            hyObfsPacketSize = obfsPacketSize,
            hyCongestion = congestion,
            hyMaxIdleTimeout = maxIdle,
            hyKeepAlivePeriod = keepAlive,
        )
    }.getOrNull()

    /** "host:443,5000-6000" / "[v6]:20000-30000" → the authority with only the first port. */
    private fun firstHopPort(authority: String): String {
        val m = HOP_PORTS.matchEntire(authority) ?: return authority
        return m.groupValues[1] + m.groupValues[2]
    }
    private val HOP_PORTS = Regex("""^(.*:)(\d+)[,\-].*$""")

    // ── Trojan ──────────────────────────────────────────────────────────────────

    /**
     * `trojan://PASSWORD@HOST:PORT?security=tls|reality|none&type=tcp|ws|grpc|xhttp|…&sni&fp&alpn
     * &path&host&serviceName&pbk&sid&pcs&vcn&ech&fm…#NAME` → Xray `trojan` outbound with the SAME
     * streamSettings (and validation, [sanitizeForXray]) as VLESS.
     *
     * Trojan-specific rules (null = server skipped):
     *  - PASSWORD = the whole userinfo, percent-decoded (split at the LAST '@'); must be non-empty.
     *  - `security` absent → "tls" (trojan is TLS by definition; every client defaults to it).
     *    `none` to a public address → skipped: Xray 26.11.9 validateOutboundTransportSecurity refuses
     *    "trojan without TLS" exactly like plaintext VLESS.
     *  - `flow` ignored (Xray refuses ANY trojan flow: "Flow for Trojan" removed feature).
     *  - Param keys are matched case-insensitively (real lists carry `Host=`); `peer` = legacy `sni`;
     *    no `sni` → first `host` (what v2rayN sends as the TLS server name).
     *  - `allowInsecure` / `insecure` ignored (removed from Xray), as for VLESS.
     */
    private fun parseTrojan(uri: String, rejectPlaintext: Boolean = true): VlessConfig? = runCatching {
        if (!hasScheme(uri, TROJAN_SCHEME)) return null
        val fragmentIdx = uri.indexOf('#')
        val name = if (fragmentIdx >= 0) percentDecode(uri.substring(fragmentIdx + 1)) else ""
        val withoutScheme = (if (fragmentIdx >= 0) uri.substring(0, fragmentIdx) else uri).substring(TROJAN_SCHEME.length)

        val queryIdx = withoutScheme.indexOf('?')
        val beforeQuery = if (queryIdx >= 0) withoutScheme.substring(0, queryIdx) else withoutScheme
        val queryString = if (queryIdx >= 0) withoutScheme.substring(queryIdx + 1) else ""

        val atIdx = beforeQuery.lastIndexOf('@')
        if (atIdx <= 0) return null
        val password = percentDecode(beforeQuery.substring(0, atIdx))
        if (password.isEmpty()) return null
        val (address, port) = parseHostPort(beforeQuery.substring(atIdx + 1).substringBefore('/')) ?: return null

        val raw = parseQueryParams(queryString)
        val p = { key: String -> raw[key] ?: raw.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value }

        val security = p("security")?.trim()?.lowercase()?.ifEmpty { null } ?: "tls"
        val host = p("host").orEmpty()
        val sni = (p("sni") ?: p("peer")).orEmpty().trim().ifEmpty {
            if (security == "tls") host.split(',').firstOrNull()?.trim().orEmpty() else ""
        }

        VlessConfig(
            uuid = "",
            address = address,
            port = port,
            security = security,
            sni = sni,
            publicKey = p("pbk").orEmpty(),
            shortId = p("sid").orEmpty(),
            transport = p("type")?.ifEmpty { null } ?: "tcp",
            fingerprint = p("fp") ?: "chrome",
            wsPath = p("path") ?: "/",
            grpcServiceName = p("serviceName").orEmpty(),
            name = name,
            host = host,
            alpn = XrayParamValidators.alpn(p("alpn")),
            spiderX = p("spx").orEmpty(),
            headerType = p("headerType").orEmpty(),
            xhttpMode = p("mode").orEmpty(),
            xhttpExtra = p("extra").orEmpty(),
            pinnedPeerCertSha256 = p("pcs").orEmpty(),
            verifyPeerCertByName = p("vcn").orEmpty(),
            echConfigList = p("ech").orEmpty(),
            mldsa65Verify = p("pqv").orEmpty(),
            grpcAuthority = p("authority").orEmpty(),
            kcpMtu = p("mtu")?.let { XrayParamValidators.kcpMtu(it) } ?: 0,
            kcpTti = p("tti")?.let { XrayParamValidators.kcpTti(it) } ?: 0,
            kcpSeed = p("seed").orEmpty(),
            finalMask = p("fm").orEmpty(),
            protocol = VlessConfig.PROTOCOL_TROJAN,
            password = password,
        ).let { sanitizeForXray(it, rejectPlaintext) }
    }.getOrNull()

    // ── Shadowsocks ─────────────────────────────────────────────────────────────

    /** ss:// link split into its parts (nothing validated yet). */
    private data class SsParts(
        val method: String, val password: String, val address: String, val port: Int,
        val plugin: String, val name: String, val query: String,
    )

    /**
     * Shadowsocks share links → Xray `shadowsocks` outbound (plain TCP/UDP, no streamSettings):
     *  - SIP002: `ss://BASE64URL(method:password)@HOST:PORT/?plugin=…#NAME`, or the userinfo in plain
     *    percent-encoded form `ss://method:password@…` (what SIP002 mandates for 2022-blake3).
     *  - Legacy: `ss://BASE64(method:password@host:port)#NAME`.
     *
     * Rules (null = server skipped):
     *  - `plugin` other than empty / "none" → skipped: Xray has no SIP003 plugins (v2ray-plugin's
     *    mux sits OUTSIDE the ss encryption, obfs-local rewrites the stream) — such a server can't
     *    be reached. ([unsupportedReason] tells the user.)
     *  - method / password per [ShadowsocksMethods] (Xray 26.11.9's cipher list, 2022 key lengths,
     *    multi-user "iPSK:uPSK"). Anything else would make Xray refuse the WHOLE config.
     *  - Xray prints a deprecation warning for Shadowsocks ("no Forward Secrecy") but still runs it.
     */
    private fun parseShadowsocks(uri: String): VlessConfig? = runCatching {
        val s = ssParts(uri) ?: return null
        if (s.plugin.isNotEmpty()) return null
        val method = ShadowsocksMethods.method(s.method) ?: return null
        val password = ShadowsocksMethods.password(method, s.password) ?: return null
        VlessConfig(
            uuid = "",
            address = XrayParamValidators.serverAddress(s.address) ?: return null,
            port = s.port,
            security = "none",
            transport = "tcp",
            fingerprint = "",
            wsPath = "",
            name = s.name,
            protocol = VlessConfig.PROTOCOL_SHADOWSOCKS,
            password = password,
            ssMethod = method,
        )
    }.getOrNull()

    private fun ssParts(uri: String): SsParts? = runCatching {
        if (!hasScheme(uri, SS_SCHEME)) return null
        val fragmentIdx = uri.indexOf('#')
        val name = if (fragmentIdx >= 0) percentDecode(uri.substring(fragmentIdx + 1)) else ""
        val withoutScheme = (if (fragmentIdx >= 0) uri.substring(0, fragmentIdx) else uri).substring(SS_SCHEME.length)

        val queryIdx = withoutScheme.indexOf('?')
        val beforeQuery = if (queryIdx >= 0) withoutScheme.substring(0, queryIdx) else withoutScheme
        val queryString = if (queryIdx >= 0) withoutScheme.substring(queryIdx + 1) else ""

        val atIdx = beforeQuery.lastIndexOf('@')
        val userInfo: String      // "method:password", decoded
        val authority: String
        if (atIdx > 0) {
            val rawInfo = beforeQuery.substring(0, atIdx)
            val decodedInfo = percentDecode(rawInfo)
            // base64 never contains ':' → a ':' means the plain (percent-encoded) SIP002 form.
            userInfo = if (decodedInfo.contains(':')) decodedInfo else (base64Text(decodedInfo) ?: return null)
            authority = beforeQuery.substring(atIdx + 1).substringBefore('/')
        } else {
            val decoded = base64Text(percentDecode(beforeQuery.trimEnd('/'))) ?: return null
            val at = decoded.lastIndexOf('@')
            if (at <= 0) return null
            userInfo = decoded.substring(0, at)
            authority = decoded.substring(at + 1).trim()
        }
        val colon = userInfo.indexOf(':')
        if (colon <= 0) return null
        val (address, port) = parseHostPort(authority) ?: return null
        val plugin = parseQueryParams(queryString)["plugin"].orEmpty().trim()
            .takeUnless { it.isEmpty() || it.equals("none", ignoreCase = true) || it.startsWith("none;", ignoreCase = true) }
            .orEmpty()
        SsParts(
            method = userInfo.substring(0, colon).trim(),
            password = userInfo.substring(colon + 1),
            address = address, port = port, plugin = plugin, name = name, query = queryString,
        )
    }.getOrNull()

    /** Lenient base64 (standard or URL-safe, padding optional) → UTF-8 text with a ':'; else null. */
    private fun base64Text(s: String): String? {
        val cleaned = s.filterNot { it.isWhitespace() }.replace('-', '+').replace('_', '/').trimEnd('=')
        if (cleaned.isEmpty() || cleaned.length % 4 == 1) return null
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        val bytes = runCatching { java.util.Base64.getDecoder().decode(padded) }.getOrNull() ?: return null
        val text = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        }.getOrNull() ?: return null
        return text.takeIf { it.contains(':') }
    }

    // ── VLESS ───────────────────────────────────────────────────────────────────

    /**
     * Why a link [parse] returns null for can't be used, when that reason is worth telling the
     * user (manual connect / pin): currently only a plaintext VLESS server, which Xray 26.11.9
     * refuses. null = parses fine, or not a known reason (generic "can't parse" is enough).
     */
    fun unsupportedReason(uri: String): String? {
        if (parse(uri) != null) return null
        if (hasScheme(uri, SS_SCHEME)) {
            return if (ssParts(uri)?.plugin?.isNotEmpty() == true) SS_PLUGIN_ERROR else null
        }
        val trojan = hasScheme(uri, TROJAN_SCHEME)
        val raw = (if (trojan) parseTrojan(uri, rejectPlaintext = false) else parseVless(uri, rejectPlaintext = false))
            ?: return null
        if (!XrayConfigBuilder.isRejectedPlaintextVless(raw)) return null
        return if (trojan) XrayConfigBuilder.PLAINTEXT_TROJAN_ERROR else XrayConfigBuilder.PLAINTEXT_VLESS_ERROR
    }

    const val SS_PLUGIN_ERROR =
        "Shadowsocks с плагином (v2ray-plugin / obfs) — ядро Xray плагины не поддерживает"

    private fun parseVless(uri: String, rejectPlaintext: Boolean = true): VlessConfig? = runCatching {
        if (!hasScheme(uri, VLESS_SCHEME)) return null

        // Split off the fragment (#name) first
        val fragmentIdx = uri.indexOf('#')
        val name = if (fragmentIdx >= 0) {
            percentDecode(uri.substring(fragmentIdx + 1))
        } else ""
        val uriWithoutFragment = if (fragmentIdx >= 0) uri.substring(0, fragmentIdx) else uri

        // Remove scheme
        val withoutScheme = uriWithoutFragment.substring(VLESS_SCHEME.length)

        // Split user@host:port?query
        val atIdx = withoutScheme.indexOf('@')
        if (atIdx <= 0) return null                      // no '@' or empty UUID
        // Same id rule as the Xray-JSON importer: a UUID or 1..30 bytes, else Xray refuses the config.
        val uuid = XrayParamValidators.userId(withoutScheme.substring(0, atIdx)) ?: return null
        val rest = withoutScheme.substring(atIdx + 1)

        // Split host:port from query. The authority ends at the first '/' or '?'
        // (e.g. "host:8443/?type=ws" → "host:8443").
        val queryIdx = rest.indexOf('?')
        val slashIdx = rest.indexOf('/')
        val authorityEnd = listOf(queryIdx, slashIdx).filter { it >= 0 }.minOrNull() ?: rest.length
        val hostPort = rest.substring(0, authorityEnd)
        val queryString = if (queryIdx >= 0) rest.substring(queryIdx + 1) else ""

        // Parse host:port — handle IPv6 [::1]:port. Null → malformed/invalid port → skip server.
        val (address, port) = parseHostPort(hostPort) ?: return null

        // Parse query params (values are percent-decoded exactly once here)
        val params = parseQueryParams(queryString)

        VlessConfig(
            uuid = uuid,
            address = address,
            port = port,
            security = params["security"] ?: "none",
            sni = params["sni"] ?: "",
            publicKey = params["pbk"] ?: "",
            shortId = params["sid"] ?: "",
            flow = params["flow"] ?: "",
            transport = params["type"] ?: "tcp",
            fingerprint = params["fp"] ?: "chrome",
            wsPath = params["path"] ?: "/",
            grpcServiceName = params["serviceName"] ?: "",
            name = name,
            host = params["host"] ?: "",
            alpn = XrayParamValidators.alpn(params["alpn"]),
            spiderX = params["spx"] ?: "",
            headerType = params["headerType"] ?: "",
            xhttpMode = params["mode"] ?: "",
            xhttpExtra = params["extra"] ?: "",
            // Raw values here; validated / normalised (or the server dropped) in sanitizeForXray.
            encryption = params["encryption"] ?: "none",
            pinnedPeerCertSha256 = params["pcs"] ?: "",
            verifyPeerCertByName = params["vcn"] ?: "",
            echConfigList = params["ech"] ?: "",
            mldsa65Verify = params["pqv"] ?: "",
            grpcAuthority = params["authority"] ?: "",
            kcpMtu = params["mtu"]?.let { XrayParamValidators.kcpMtu(it) } ?: 0,
            kcpTti = params["tti"]?.let { XrayParamValidators.kcpTti(it) } ?: 0,
            kcpSeed = params["seed"] ?: "",
            finalMask = params["fm"] ?: "",
        ).let { sanitizeForXray(it, rejectPlaintext) }
    }.getOrNull()

    // Xray-core (v25+) refuses to START on removed transports / unknown flow / reality without
    // a key — and in Auto mode ONE such server inside the balancer config kills the whole pool.
    // So unsupported servers are dropped here (parse → null), at the single entry point.
    private val SUPPORTED_TRANSPORTS = setOf("tcp", "raw", "ws", "grpc", "httpupgrade", "xhttp", "splithttp", "kcp")
    private val SUPPORTED_SECURITY = setOf("none", "tls", "reality")
    private val SUPPORTED_FLOWS = setOf("", "xtls-rprx-vision", "xtls-rprx-vision-udp443")
    // infra/conf StreamConfig.Build: "REALITY only supports RAW, XHTTP and gRPC for now."
    private val REALITY_TRANSPORTS = setOf("tcp", "raw", "xhttp", "splithttp", "grpc")

    /**
     * Validates / normalises every value that reaches Xray JSON (null = drop the server). Rules,
     * per Xray v26.11.9 infra/conf (one bad value there = the WHOLE config refused):
     *  - transport / security / flow from the supported sets; REALITY only on raw / xhttp / gRPC,
     *    with a 32-byte base64url `pbk` and a hex `sid` (≤ 16, even length); `spx` that Go's
     *    url.Parse could reject → "/" (XrayParamValidators.realitySpiderX: Xray PANICS on it).
     *  - address: host name / IPv4 / IPv6 / IDN→punycode only (XrayParamValidators.serverAddress;
     *    no `env:NAME`); `alpn`: only h3 / h2 / http/1.1 (XrayParamValidators.alpn).
     *  - `encryption`: "none" or a valid `mlkem768x25519plus.…` (XrayParamValidators.vlessEncryption).
     *  - TLS: `pcs` → pinnedPeerCertSha256, `vcn` → verifyPeerCertByName, `ech` → echConfigList
     *    (invalid → just not set). `allowInsecure` / `insecure` are IGNORED: removed from Xray (it
     *    refuses the config); a self-signed server only works when the link also carries `pcs`.
     *  - REALITY: `pqv` → mldsa65Verify (invalid → not set).
     *  - VLESS `id`: a UUID or 1..30 bytes (XrayParamValidators.userId) else dropped; xhttp `mode`
     *    outside auto/packet-up/stream-up/stream-one → "" (Xray's default) — same as the JSON importer.
     *  - gRPC: `authority`; `mode=guna` (custom codec Xray doesn't implement) → dropped.
     *  - mKCP: unknown `headerType` → dropped (packets undecodable); `mtu` / `tti` out of range → default.
     *  - `fm`: whitelist-sanitized (XrayJsonSanitizer.finalMask); a server-paired mask we can't pass → dropped.
     */
    internal fun sanitizeForXray(c: VlessConfig, rejectPlaintext: Boolean = true): VlessConfig? {
        val transport = c.transport.lowercase()
        val security = c.security.lowercase().ifEmpty { "none" }
        if (transport !in SUPPORTED_TRANSPORTS) return null
        if (security !in SUPPORTED_SECURITY) return null
        if (c.flow !in SUPPORTED_FLOWS) return null
        val encryption = XrayParamValidators.vlessEncryption(c.encryption) ?: return null
        // Unknown fingerprint is not worth losing the server over — fall back to chrome.
        val fp = c.fingerprint.lowercase().takeIf { it in XrayParamValidators.KNOWN_FINGERPRINTS } ?: "chrome"
        val address = XrayParamValidators.serverAddress(c.address) ?: return null
        var out = c.copy(
            address = address,
            transport = transport, security = security, fingerprint = fp, encryption = encryption,
            alpn = XrayParamValidators.alpn(c.alpn),
            pinnedPeerCertSha256 = "", verifyPeerCertByName = "", echConfigList = "", mldsa65Verify = "",
            grpcAuthority = "", kcpSeed = "", finalMask = "",
        )
        when (security) {
            "reality" -> {
                if (transport !in REALITY_TRANSPORTS) return null
                out = out.copy(
                    publicKey = XrayParamValidators.realityPublicKey(c.publicKey) ?: return null,
                    shortId = XrayParamValidators.realityShortId(c.shortId) ?: return null,
                    spiderX = if (c.spiderX.isEmpty()) "" else XrayParamValidators.realitySpiderX(c.spiderX),
                    mldsa65Verify = XrayParamValidators.mldsa65Verify(c.mldsa65Verify),
                )
            }
            "tls" -> out = out.copy(
                pinnedPeerCertSha256 = XrayParamValidators.certPins(c.pinnedPeerCertSha256),
                verifyPeerCertByName = XrayParamValidators.peerNames(c.verifyPeerCertByName),
                echConfigList = XrayParamValidators.echConfigList(c.echConfigList, c.sni),
            )
        }
        when (transport) {
            // Unknown xhttp mode → Xray's default (as the JSON importer does), not a refused config.
            "xhttp", "splithttp" -> out = out.copy(xhttpMode = XrayParamValidators.xhttpMode(c.xhttpMode))
            "grpc" -> {
                XrayParamValidators.grpcMultiMode(c.xhttpMode) ?: return null
                out = out.copy(grpcAuthority = XrayParamValidators.grpcAuthority(c.grpcAuthority))
            }
            "kcp" -> {
                XrayParamValidators.kcpHeader(c.headerType) ?: return null
                out = out.copy(kcpSeed = c.kcpSeed)
            }
        }
        if (c.finalMask.isNotBlank()) {
            val raw = XrayJsonSanitizer.parseJsonObject(c.finalMask)
                // Some generators form-encode the JSON ('+' for spaces) — retry before giving up.
                ?: XrayJsonSanitizer.parseJsonObject(c.finalMask.replace('+', ' '))
            if (raw != null) {
                when (val r = XrayJsonSanitizer.finalMask(raw, transport)) {
                    is XrayJsonSanitizer.MaskResult.Unsupported -> return null
                    is XrayJsonSanitizer.MaskResult.Ok -> out = out.copy(finalMask = r.finalmask?.toString().orEmpty())
                }
            }
        }
        // Xray 26.11.9 refuses the WHOLE config for VLESS without TLS/REALITY and without VLESS
        // Encryption to a public address — so such servers never enter the list / pool.
        if (rejectPlaintext && XrayConfigBuilder.isRejectedPlaintextVless(out)) return null
        return out
    }

    /**
     * Convert VlessConfig to ServerProfile.
     */
    fun toServerProfile(config: VlessConfig, rawUri: String): ServerProfile {
        val (flag, country) = extractFlagAndCountry(config.name)
        return ServerProfile(
            id = stableId(rawUri),
            name = config.name.ifEmpty { "${config.address}:${config.port}" },
            flag = flag,
            country = country,
            address = config.address,
            port = config.port,
            vlessUri = rawUri,
            transport = config.transport,
            security = config.security,
            protocol = config.protocol,
        )
    }

    /**
     * Parse list of share links (vless://, hysteria2://, hy2://, trojan://, ss://) from subscription
     * text (one per line), or an Xray-JSON body (XrayJsonImporter).
     * If the text contains no such links, try decoding it as base64 first — many third-party
     * subscriptions ship the whole list as a single base64 blob.
     */
    fun parseSubscription(text: String): List<Pair<VlessConfig, String>> {
        // Xray JSON (what Remnawave / Marzban serve to Happ / v2rayNG): array of full configs, one
        // config or one outbound. The String of each pair is then the sanitized outbound JSON.
        if (XrayJsonImporter.looksLikeJson(text)) {
            XrayJsonImporter.parseSubscription(text).takeIf { it.isNotEmpty() }?.let { return it }
        }
        val effective = if (containsLink(text)) text else (decodeBase64(text) ?: text)
        return effective.lines()
            .map { it.trim() }
            .filter { isSupportedLink(it) }
            .mapNotNull { uri ->
                parse(uri)?.let { config -> config to uri }
            }
    }

    /** Best-effort base64 decode of a whole subscription body; null if it isn't valid base64. */
    private fun decodeBase64(text: String): String? {
        val cleaned = text.filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) return null
        // Tolerate missing '=' padding (a remainder of 1 is never valid base64 — leave as is).
        val rem = cleaned.length % 4
        val padded = if (rem == 2 || rem == 3) cleaned + "=".repeat(4 - rem) else cleaned
        // Standard alphabet first, then URL-safe ('-' / '_') as a fallback.
        val flagsToTry = intArrayOf(
            android.util.Base64.DEFAULT,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP,
        )
        for (flags in flagsToTry) {
            val decoded = runCatching { android.util.Base64.decode(padded, flags) }.getOrNull() ?: continue
            val s = String(decoded, Charsets.UTF_8)
            if (containsLink(s)) return s
        }
        return null
    }

    /** Text holds at least one supported share link (literal, not base64). */
    private fun containsLink(text: String): Boolean =
        text.contains(VLESS_SCHEME, ignoreCase = true) ||
            text.contains(HY2_SCHEME, ignoreCase = true) || text.contains(HY2_ALIAS, ignoreCase = true) ||
            // ':' is not in the base64 alphabet, so a base64 body never matches these.
            text.contains(TROJAN_SCHEME, ignoreCase = true) || text.contains(SS_SCHEME, ignoreCase = true)

    // ── Stable identity ──────────────────────────────────────────────────────────

    private val UUID_REGEX =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /**
     * Stable server id: md5 of the normalized identity ([identityKey]) — independent of the
     * `#name` fragment, query-param order, percent-encoding and host case, so a source that renames
     * or reorders entries keeps the same id (stats + pin survive refreshes, no duplicates).
     * Falls back to md5(raw URI) only for URIs that can't be normalized.
     */
    fun stableId(rawUri: String): String = md5(identityKey(rawUri) ?: rawUri.trim())

    /**
     * `vless://<uuid>@<host>:<port>?<k=v sorted by key, decoded then re-encoded>` — fragment
     * excluded. uuid lowercased only when it is a real UUID (non-UUID ids are case-sensitive in
     * Xray); host lowercased; IPv6 literals canonicalised (RFC 5952) and bracketed; absent port → 443.
     */
    internal fun identityKey(uri: String): String? = runCatching {
        val trimmed = uri.trim()
        if (XrayJsonImporter.isStoredOutbound(trimmed)) return XrayJsonImporter.identityKey(trimmed)
        if (hysteria2Prefix(trimmed) != null) return hysteria2IdentityKey(trimmed)
        if (hasScheme(trimmed, TROJAN_SCHEME)) return trojanIdentityKey(trimmed)
        if (hasScheme(trimmed, SS_SCHEME)) return shadowsocksIdentityKey(trimmed)
        if (!trimmed.regionMatches(0, "vless://", 0, 8, ignoreCase = true)) return null
        val withoutScheme = trimmed.substringBefore('#').substring(8)

        val atIdx = withoutScheme.indexOf('@')
        if (atIdx <= 0) return null
        val rawUuid = withoutScheme.substring(0, atIdx).trim()
        if (rawUuid.isEmpty()) return null
        val uuid = if (UUID_REGEX.matches(rawUuid)) rawUuid.lowercase() else rawUuid
        val rest = withoutScheme.substring(atIdx + 1)

        val queryIdx = rest.indexOf('?')
        val slashIdx = rest.indexOf('/')
        val authorityEnd = listOf(queryIdx, slashIdx).filter { it >= 0 }.minOrNull() ?: rest.length
        val (host, port) = parseHostPort(rest.substring(0, authorityEnd)) ?: return null
        val queryString = if (queryIdx >= 0) rest.substring(queryIdx + 1) else ""

        val lowerHost = host.lowercase()
        val normHost = if (lowerHost.contains(':')) {
            "[" + (IpLiteral.canonicalIpv6(lowerHost) ?: lowerHost) + "]"
        } else lowerHost.trimEnd('.')

        val query = parseQueryList(queryString)
            .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
            .joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }

        "vless://$uuid@$normHost:$port?$query"
    }.getOrNull()

    /**
     * `hysteria2://<auth, decoded then re-encoded>@<host>:<first port>?<sorted k=v>` — the `hy2://`
     * alias maps to the same key (same server listed under both schemes = one row). Host / port /
     * query normalised exactly like VLESS. (A separate key space from VLESS: VLESS ids unchanged.)
     */
    private fun hysteria2IdentityKey(trimmed: String): String? = runCatching {
        val prefix = hysteria2Prefix(trimmed) ?: return null
        val withoutScheme = trimmed.substringBefore('#').substring(prefix.length)
        val queryIdx = withoutScheme.indexOf('?')
        val beforeQuery = if (queryIdx >= 0) withoutScheme.substring(0, queryIdx) else withoutScheme
        val queryString = if (queryIdx >= 0) withoutScheme.substring(queryIdx + 1) else ""

        val atIdx = beforeQuery.lastIndexOf('@')
        if (atIdx <= 0) return null
        val auth = percentDecode(beforeQuery.substring(0, atIdx)).trim()
        if (auth.isEmpty()) return null
        val authority = beforeQuery.substring(atIdx + 1).substringBefore('/')
        val (host, port) = parseHostPort(firstHopPort(authority)) ?: return null

        val lowerHost = host.lowercase()
        val normHost = if (lowerHost.contains(':')) {
            "[" + (IpLiteral.canonicalIpv6(lowerHost) ?: lowerHost) + "]"
        } else lowerHost.trimEnd('.')

        val query = parseQueryList(queryString)
            .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
            .joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }

        "hysteria2://${encode(auth)}@$normHost:$port?$query"
    }.getOrNull()

    /**
     * `trojan://<password, decoded then re-encoded>@<host>:<port>?<sorted k=v>` — own key space;
     * host / port / query normalised exactly like VLESS.
     */
    private fun trojanIdentityKey(trimmed: String): String? = runCatching {
        val withoutScheme = trimmed.substringBefore('#').substring(TROJAN_SCHEME.length)
        val queryIdx = withoutScheme.indexOf('?')
        val beforeQuery = if (queryIdx >= 0) withoutScheme.substring(0, queryIdx) else withoutScheme
        val queryString = if (queryIdx >= 0) withoutScheme.substring(queryIdx + 1) else ""
        val atIdx = beforeQuery.lastIndexOf('@')
        if (atIdx <= 0) return null
        val password = percentDecode(beforeQuery.substring(0, atIdx))
        if (password.isEmpty()) return null
        val (host, port) = parseHostPort(beforeQuery.substring(atIdx + 1).substringBefore('/')) ?: return null
        "trojan://${encode(password)}@${normalizeHost(host)}:$port?${sortedQuery(queryString)}"
    }.getOrNull()

    /**
     * `ss://<method lowercased>:<password>@<host>:<port>?<sorted k=v>` from the DECODED link, so
     * the SIP002 base64 / plain / padded-or-not and legacy whole-base64 spellings of one server are
     * one row.
     */
    private fun shadowsocksIdentityKey(trimmed: String): String? {
        val s = ssParts(trimmed) ?: return null
        return "ss://${encode(s.method.lowercase())}:${encode(s.password)}@${normalizeHost(s.address)}:${s.port}" +
            "?${sortedQuery(s.query)}"
    }

    private fun normalizeHost(host: String): String {
        val lowerHost = host.lowercase()
        return if (lowerHost.contains(':')) {
            "[" + (IpLiteral.canonicalIpv6(lowerHost) ?: lowerHost) + "]"
        } else lowerHost.trimEnd('.')
    }

    private fun sortedQuery(queryString: String): String =
        parseQueryList(queryString)
            .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
            .joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }

    /** All params as decoded (key, value) pairs, keeping duplicates and dropping empty segments. */
    private fun parseQueryList(query: String): List<Pair<String, String>> {
        if (query.isEmpty()) return emptyList()
        return query.split("&").filter { it.isNotEmpty() }.map { param ->
            val eqIdx = param.indexOf('=')
            if (eqIdx >= 0) {
                percentDecode(param.substring(0, eqIdx)) to percentDecode(param.substring(eqIdx + 1))
            } else {
                percentDecode(param) to ""
            }
        }
    }

    private fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    // ── Helpers ────────────────────────────────────────────────────────────────

    /**
     * Split an authority "host:port" / "[v6]:port" / "host" / "[v6]".
     * Port defaults to 443 ONLY when absent; a present-but-invalid port (non-numeric or outside
     * 1..65535) or an empty/malformed host → null (server is skipped instead of silently
     * connecting to the wrong port).
     */
    private fun parseHostPort(hostPort: String): Pair<String, Int>? {
        val host: String
        val portStr: String?
        if (hostPort.startsWith("[")) {
            // IPv6: [::1]:443 or [::1]
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket < 0) return null              // malformed (unclosed bracket)
            host = hostPort.substring(1, closeBracket)
            val after = hostPort.substring(closeBracket + 1)
            portStr = when {
                after.isEmpty() -> null
                after.startsWith(":") -> after.substring(1)
                else -> return null                        // garbage after ']'
            }
        } else {
            val colonIdx = hostPort.lastIndexOf(':')
            if (colonIdx >= 0) {
                host = hostPort.substring(0, colonIdx)
                portStr = hostPort.substring(colonIdx + 1)
            } else {
                host = hostPort
                portStr = null
            }
        }
        if (host.isBlank()) return null
        val port = if (portStr.isNullOrEmpty()) {
            443                                            // port genuinely absent
        } else {
            portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        }
        return host to port
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        return query.split("&").associate { param ->
            val eqIdx = param.indexOf('=')
            if (eqIdx >= 0) {
                val key = param.substring(0, eqIdx)
                val value = percentDecode(param.substring(eqIdx + 1))
                key to value
            } else {
                param to ""
            }
        }
    }

    /**
     * Lenient percent-decoder: decodes valid %XX runs that form valid UTF-8, leaves a stray or
     * invalid '%' (e.g. "100% fast") untouched, and does NOT turn '+' into a space (URI, not
     * form-encoding). Never throws.
     */
    private fun percentDecode(s: String): String {
        if (s.indexOf('%') < 0) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '%' && isHex(s, i + 1)) {
                // Collect a run of consecutive %XX escapes and decode them together (multi-byte UTF-8).
                val start = i
                val bytes = java.io.ByteArrayOutputStream()
                while (i < s.length && s[i] == '%' && isHex(s, i + 1)) {
                    bytes.write(s.substring(i + 1, i + 3).toInt(16))
                    i += 3
                }
                val decoded = runCatching {
                    Charsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray()))
                        .toString()
                }.getOrNull()
                out.append(decoded ?: s.substring(start, i))   // invalid UTF-8 → keep raw text
            } else {
                out.append(s[i])
                i++
            }
        }
        return out.toString()
    }

    private fun isHex(s: String, idx: Int): Boolean =
        idx + 1 < s.length && s[idx].isHexDigitChar() && s[idx + 1].isHexDigitChar()

    private fun Char.isHexDigitChar(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    // Country code to (flag, displayName) mapping
    private val countryMap: Map<String, Pair<String, String>> = mapOf(
        "RU" to ("🇷🇺" to "Russia"),
        "DE" to ("🇩🇪" to "Germany"),
        "AL" to ("🇦🇱" to "Albania"),
        "AT" to ("🇦🇹" to "Austria"),
        "UA" to ("🇺🇦" to "Ukraine"),
        "BY" to ("🇧🇾" to "Belarus"),
        "BG" to ("🇧🇬" to "Bulgaria"),
        "AU" to ("🇦🇺" to "Australia"),
        "BR" to ("🇧🇷" to "Brazil"),
        "US" to ("🇺🇸" to "USA"),
        "NL" to ("🇳🇱" to "Netherlands"),
        "GB" to ("🇬🇧" to "UK"),
        "UK" to ("🇬🇧" to "UK"),
        "FR" to ("🇫🇷" to "France"),
        "FI" to ("🇫🇮" to "Finland"),
        "SE" to ("🇸🇪" to "Sweden"),
        "NO" to ("🇳🇴" to "Norway"),
        "CH" to ("🇨🇭" to "Switzerland"),
        "PL" to ("🇵🇱" to "Poland"),
        "CZ" to ("🇨🇿" to "Czech Rep."),
        "HU" to ("🇭🇺" to "Hungary"),
        "RO" to ("🇷🇴" to "Romania"),
        "MD" to ("🇲🇩" to "Moldova"),
        "LT" to ("🇱🇹" to "Lithuania"),
        "LV" to ("🇱🇻" to "Latvia"),
        "EE" to ("🇪🇪" to "Estonia"),
        "KZ" to ("🇰🇿" to "Kazakhstan"),
        "TR" to ("🇹🇷" to "Turkey"),
        "IL" to ("🇮🇱" to "Israel"),
        "JP" to ("🇯🇵" to "Japan"),
        "KR" to ("🇰🇷" to "South Korea"),
        "SG" to ("🇸🇬" to "Singapore"),
        "HK" to ("🇭🇰" to "Hong Kong"),
        "CA" to ("🇨🇦" to "Canada"),
        "IN" to ("🇮🇳" to "India"),
        "IR" to ("🇮🇷" to "Iran"),
        "IE" to ("🇮🇪" to "Ireland"),
        "IT" to ("🇮🇹" to "Italy"),
        "ES" to ("🇪🇸" to "Spain"),
        "PT" to ("🇵🇹" to "Portugal"),
        "DK" to ("🇩🇰" to "Denmark"),
        "GR" to ("🇬🇷" to "Greece"),
        "RS" to ("🇷🇸" to "Serbia"),
        "HR" to ("🇭🇷" to "Croatia"),
        "SK" to ("🇸🇰" to "Slovakia"),
        "SI" to ("🇸🇮" to "Slovenia"),
        "TW" to ("🇹🇼" to "Taiwan"),
        "ID" to ("🇮🇩" to "Indonesia"),
        "MY" to ("🇲🇾" to "Malaysia"),
        "TH" to ("🇹🇭" to "Thailand"),
        "VN" to ("🇻🇳" to "Vietnam"),
        "PH" to ("🇵🇭" to "Philippines"),
        "AE" to ("🇦🇪" to "UAE"),
        "ZA" to ("🇿🇦" to "South Africa"),
        "MX" to ("🇲🇽" to "Mexico"),
        "AR" to ("🇦🇷" to "Argentina"),
        "CL" to ("🇨🇱" to "Chile"),
        "CO" to ("🇨🇴" to "Colombia"),
        "AM" to ("🇦🇲" to "Armenia"),
        "GE" to ("🇬🇪" to "Georgia"),
        "AZ" to ("🇦🇿" to "Azerbaijan"),
        "UZ" to ("🇺🇿" to "Uzbekistan"),
    )

    // Full country name → code lookup for names like "United States", "Germany", etc.
    private val nameToCode: Map<String, String> = mapOf(
        "russia" to "RU", "germany" to "DE", "albania" to "AL", "austria" to "AT",
        "ukraine" to "UA", "belarus" to "BY", "bulgaria" to "BG", "australia" to "AU",
        "brazil" to "BR", "united states" to "US", "usa" to "US", "netherlands" to "NL",
        "holland" to "NL", "united kingdom" to "GB", "france" to "FR", "finland" to "FI",
        "sweden" to "SE", "norway" to "NO", "switzerland" to "CH", "poland" to "PL",
        "czech" to "CZ", "hungary" to "HU", "romania" to "RO", "moldova" to "MD",
        "lithuania" to "LT", "latvia" to "LV", "estonia" to "EE", "kazakhstan" to "KZ",
        "turkey" to "TR", "turkiye" to "TR", "israel" to "IL", "japan" to "JP",
        "korea" to "KR", "singapore" to "SG", "hong kong" to "HK", "canada" to "CA",
        "india" to "IN", "iran" to "IR", "ireland" to "IE", "italy" to "IT",
        "spain" to "ES", "portugal" to "PT", "denmark" to "DK", "greece" to "GR",
        "serbia" to "RS", "croatia" to "HR", "slovakia" to "SK", "slovenia" to "SI",
        "taiwan" to "TW", "indonesia" to "ID", "malaysia" to "MY", "thailand" to "TH",
        "vietnam" to "VN", "philippines" to "PH", "emirates" to "AE", "uae" to "AE",
        "south africa" to "ZA", "mexico" to "MX", "argentina" to "AR", "chile" to "CL",
        "colombia" to "CO", "armenia" to "AM", "georgia" to "GE", "azerbaijan" to "AZ",
        "uzbekistan" to "UZ",
    )

    // Precompiled once: 2-letter code → whole-token matcher, in countryMap iteration order.
    private val countryCodeRegexes: List<Pair<Regex, Pair<String, String>>> =
        countryMap.map { (code, pair) ->
            Regex("(?<![A-Za-z])${Regex.escape(code)}(?![A-Za-z])", RegexOption.IGNORE_CASE) to pair
        }

    private fun extractFlagAndCountry(name: String): Pair<String, String> {
        val nameLower = name.lowercase()

        // 1. Check flag emoji at start (e.g. "🇩🇪 DE #12")
        for ((_, pair) in countryMap) {
            if (name.startsWith(pair.first)) {
                return pair.first to pair.second
            }
        }

        // 2. Check full country names (e.g. "United States #3", "Germany-vless-1")
        for ((fullName, code) in nameToCode) {
            if (nameLower.contains(fullName)) {
                val pair = countryMap[code] ?: continue
                return pair.first to pair.second
            }
        }

        // 3. Check 2-letter codes with word boundary (e.g. "DE-1", "US #3")
        // Match codes that appear as whole tokens, not substrings of other words
        for ((regex, pair) in countryCodeRegexes) {
            if (regex.containsMatchIn(name)) {
                return pair.first to pair.second
            }
        }

        return "🌐" to "Unknown"
    }

    private fun md5(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        val bytes = md.digest(input.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
