package com.myappvpn.util

import java.math.BigInteger
import java.util.Base64

/**
 * Validators for single share-link values (XTLS/Xray-core discussion #716) that end up in Xray JSON.
 *
 * Xray 26.11.9 refuses the WHOLE config — and in Auto mode that is every balancer outbound — on one
 * malformed value, so each value is checked here against what infra/conf (tag v26.11.9) accepts.
 * Protocol-neutral on purpose: the TLS/REALITY helpers are meant to be reused by other share-link
 * parsers (trojan / ss) and by the Xray-JSON import.
 *
 * Convention: `null` = the value is unusable and the SERVER must be dropped (it can't work without
 * it); `""` = the value is optional, invalid/absent → simply not emitted.
 */
object XrayParamValidators {

    /** uTLS fingerprints Xray knows (transport/internet/tls PresetFingerprints); others → "chrome". */
    val KNOWN_FINGERPRINTS = setOf(
        "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq",
        "random", "randomized", "randomizednoalpn",
    )

    // ── VLESS encryption (infra/conf/vless.go VLessOutboundConfig.Build) ──────────────────────

    private const val MLKEM_PREFIX = "mlkem768x25519plus"

    /**
     * `encryption` → users[].encryption. Absent/blank/"none" → "none". A
     * `mlkem768x25519plus.<native|xorpub|random>.<1rtt|0rtt>.[padding.…]key[.key…]` value is
     * returned unchanged when Xray would accept it AND its client handshake would initialise
     * (proxy/vless/encryption ClientInstance.Init — that runs at core start, so a bad key would
     * kill the whole config): padding segments (< 20 chars) come first and parse like
     * ParsePadding; every key is base64url (no padding) of an X25519 public key (32 bytes) or a
     * valid ML-KEM-768 encapsulation key (1184 bytes). Anything else → null (drop the server: it
     * can't be reached with "none").
     */
    fun vlessEncryption(raw: String?): String? {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty() || v == "none") return "none"
        val s = v.split('.')
        if (s.size < 4 || s[0] != MLKEM_PREFIX) return null
        if (s[1] !in setOf("native", "xorpub", "random")) return null
        if (s[2] !in setOf("1rtt", "0rtt")) return null
        val rest = s.drop(3)
        val padding = rest.takeWhile { it.length < 20 }
        val keys = rest.drop(padding.size)
        if (keys.isEmpty() || keys.any { it.length < 20 }) return null   // padding must precede keys
        if (!validEncryptionPadding(padding)) return null
        for (k in keys) {
            val b = b64Url(k) ?: return null
            when (b.size) {
                32 -> Unit
                1184 -> if (!validMlkem768EncapsulationKey(b)) return null
                else -> return null
            }
        }
        return v
    }

    /** proxy/vless/encryption ParsePadding: "a-b-c" items; the first one ≥ 100-35-35; total ≤ 65553. */
    private fun validEncryptionPadding(items: List<String>): Boolean {
        var maxLen = 0L
        items.forEachIndexed { i, item ->
            val x = item.split('-')
            if (x.size < 3) return false
            val y = x.take(3).map { p -> if (p.length in 1..9 && p.all(Char::isDigit)) p.toLong() else return false }
            if (i == 0 && (y[0] < 100 || y[1] < 35 || y[2] < 35)) return false
            if (i % 2 == 0) maxLen += maxOf(y[1], y[2])
        }
        return maxLen <= 18 + 65535
    }

    /** FIPS 203 ByteDecode12 modulus check (what Go's mlkem.NewEncapsulationKey768 enforces). */
    internal fun validMlkem768EncapsulationKey(b: ByteArray): Boolean {
        if (b.size != 1184) return false
        var i = 0
        while (i < 1152) {
            val b0 = b[i].toInt() and 0xff
            val b1 = b[i + 1].toInt() and 0xff
            val b2 = b[i + 2].toInt() and 0xff
            val d1 = b0 or ((b1 and 0x0f) shl 8)
            val d2 = (b1 shr 4) or (b2 shl 4)
            if (d1 >= 3329 || d2 >= 3329) return false
            i += 3
        }
        return true
    }

    // ── VLESS / VMess user id (common/uuid ParseString) ───────────────────────────────────────

    private val UUID_FORM = Regex("^[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}$")

    /**
     * VLESS / VMess `id` as Xray accepts it: a UUID (hyphens optional), or 1..30 bytes of any text
     * (hashed into a UUID). Anything else (empty, 31 bytes, a malformed 32..36-char "UUID"…) makes
     * Xray refuse the whole config → null (drop the server).
     */
    fun userId(raw: String?): String? {
        val id = raw?.trim().orEmpty()
        return when {
            UUID_FORM.matches(id) -> id
            id.toByteArray(Charsets.UTF_8).size in 1..30 -> id
            else -> null
        }
    }

    // ── TLS (infra/conf/transport_security.go TLSConfig.Build) ────────────────────────────────

    private val HEX64 = Regex("^[0-9a-f]{64}$")

    /**
     * `pcs` / `pinSHA256` → pinnedPeerCertSha256: colons stripped, lowercased, entries that are not
     * 32-byte hex dropped (Xray refuses the whole config on one), re-joined with ','. "" = none.
     */
    fun certPins(raw: String?): String = raw.orEmpty().split(',')
        .map { it.replace(":", "").trim().lowercase() }
        .filter { HEX64.matches(it) }
        .distinct()
        .joinToString(",")

    private val PEER_NAME = Regex("^[A-Za-z0-9*]([A-Za-z0-9.*_-]{0,252})$")

    /** `vcn` → verifyPeerCertByName: comma list of DNS names (wildcards allowed). "" = none. */
    fun peerNames(raw: String?): String = raw.orEmpty().split(',')
        .map { it.trim().trimEnd('.') }
        .filter { PEER_NAME.matches(it) }
        .distinct()
        .joinToString(",")

    // ech.go dnsQuery understands https:// / h2c:// (DoH) and udp:// only.
    private val ECH_DNS = Regex("""^(?:([A-Za-z0-9.-]+)\+)?((?:https|h2c|udp)://[^\s+]+)$""")

    /**
     * `ech` → echConfigList (transport/internet/tls/ech.go). Since Xray #6032 a set echConfigList
     * FORCES ECH (no fallback), so it is only ever emitted when the link carries it. Accepted:
     *  - a base64 (standard alphabet) ECHConfigList → re-encoded with padding (Go StdEncoding is strict);
     *  - a DNS source "[name+]scheme://server" (Xray queries the HTTPS record itself); without
     *    "name+" Xray needs a serverName → [sni] must be non-empty.
     * Anything else → "" (ignored; ECH is optional for the server).
     */
    fun echConfigList(raw: String?, sni: String): String {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return ""
        if (v.contains("://")) {
            val m = ECH_DNS.matchEntire(v) ?: return ""
            if (m.groupValues[1].isEmpty() && sni.isBlank()) return ""
            return v
        }
        val bytes = runCatching { Base64.getDecoder().decode(v.replace('-', '+').replace('_', '/')) }.getOrNull()
            ?: return ""
        if (bytes.size < 8) return ""
        return Base64.getEncoder().encodeToString(bytes)
    }

    // ── REALITY (transport_security.go REALITYConfig.Build, client branch) ────────────────────

    /** `pbk` → password/publicKey: base64url of 32 bytes, else null (Xray refuses the config). */
    fun realityPublicKey(raw: String?): String? {
        val v = raw?.trim().orEmpty()
        return v.takeIf { b64Url(it)?.size == 32 }
    }

    private val SHORT_ID = Regex("^[0-9a-fA-F]{0,16}$")

    /** `sid` → shortId: hex, ≤ 16 chars, even length (hex.Decode), else null. */
    fun realityShortId(raw: String?): String? {
        val v = raw?.trim().orEmpty()
        return v.takeIf { SHORT_ID.matches(it) && it.length % 2 == 0 }
    }

    /** `spx` → spiderX: must start with '/' (else Xray refuses); invalid → "/". */
    fun realitySpiderX(raw: String?): String {
        val v = raw?.trim().orEmpty()
        return if (v.startsWith("/")) v else "/"
    }

    /** `pqv` → mldsa65Verify: base64url of 1952 bytes; invalid → "" (optional extra check). */
    fun mldsa65Verify(raw: String?): String {
        val v = raw?.trim().orEmpty()
        return if (b64Url(v)?.size == 1952) v else ""
    }

    // ── Transports ────────────────────────────────────────────────────────────────────────────

    private val AUTHORITY = Regex("""^[A-Za-z0-9.\-\[\]:_]{1,255}$""")

    /** XHTTP modes Xray accepts (SplitHTTPConfig.Build; "" = its default "auto"). */
    val XHTTP_MODES = setOf("auto", "packet-up", "stream-up", "stream-one")

    /** xhttp `mode`: one of [XHTTP_MODES], else "" (Xray's default "auto") — an unknown mode would make Xray refuse the config. */
    fun xhttpMode(raw: String?): String = raw?.trim().orEmpty().takeIf { it in XHTTP_MODES }.orEmpty()

    /** `authority` → grpcSettings.authority (an HTTP/2 :authority); invalid → "". */
    fun grpcAuthority(raw: String?): String = raw?.trim().orEmpty().takeIf { AUTHORITY.matches(it) }.orEmpty()

    /** gRPC `mode`: null = unsupported ("guna": a custom codec Xray can't speak) → drop the server. */
    fun grpcMultiMode(raw: String?): Boolean? = when (raw?.trim()?.lowercase().orEmpty()) {
        "", "gun" -> false
        "multi" -> true
        "guna" -> null
        else -> false
    }

    /** `mtu` (mKCP): Xray needs ≥ 21; the share-link spec range is 576..1460. 0 = not set. */
    fun kcpMtu(raw: String?): Int = raw?.trim()?.toIntOrNull()?.takeIf { it in 576..1460 } ?: 0

    /** `tti` (mKCP): Xray accepts 10..1000 ms. 0 = not set. */
    fun kcpTti(raw: String?): Int = raw?.trim()?.toIntOrNull()?.takeIf { it in 10..1000 } ?: 0

    /**
     * mKCP `headerType` → finalmask udp `mkcp-legacy` header (infra/conf MkcpLegacy):
     * "" / "none" → "" (no header); known types mapped; anything else → null (drop: the server's
     * packets can't be decoded without the right header).
     */
    fun kcpHeader(raw: String?): String? = when (raw?.trim()?.lowercase().orEmpty()) {
        "", "none" -> ""
        "srtp" -> "srtp"
        "utp" -> "utp"
        "wechat-video", "wechat" -> "wechat"
        "dtls" -> "dtls"
        "wireguard" -> "wireguard"
        "dns" -> "dns"
        else -> null
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────

    /** Go base64.RawURLEncoding (no padding, URL alphabet). */
    internal fun b64Url(s: String): ByteArray? {
        if (s.isEmpty() || s.contains('=') || s.any { !(it.isLetterOrDigit() && it.code < 128) && it != '-' && it != '_' }) return null
        return runCatching { Base64.getUrlDecoder().decode(s) }.getOrNull()
    }

    /** Number of distinct session ids a table/length range can produce (XHTTP roomSize). */
    internal fun roomSize(tableSize: Int, min: Int, max: Int): BigInteger {
        require(max - min <= 256 && max <= 4096)
        var sum = BigInteger.ZERO
        val base = BigInteger.valueOf(tableSize.toLong())
        for (k in min..max) sum = sum.add(base.pow(k))
        return sum
    }
}
