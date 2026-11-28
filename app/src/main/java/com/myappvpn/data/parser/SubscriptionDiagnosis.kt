package com.myappvpn.data.parser

import com.myappvpn.data.model.EmptySubscriptionReason
import com.myappvpn.data.model.EmptySubscriptionReason.Kind
import com.myappvpn.data.model.EmptySubscriptionReason.Rejection
import com.myappvpn.util.XrayConfigBuilder

/**
 * Explains a subscription that yielded zero servers (pure, unit-tested). Uses the parser's own
 * per-link reasons ([VlessUriParser.unsupportedReason]: plaintext VLESS / Trojan, ss plugins) so
 * the user sees "all servers are unencrypted (Xray forbids them)" instead of a silent empty list.
 */
object SubscriptionDiagnosis {

    /** Proxy link schemes we recognise but don't support (counted as "other protocol"). */
    private val OTHER_PROXY_SCHEMES = setOf(
        "vmess", "tuic", "wireguard", "wg", "socks", "socks4", "socks5", "ssr", "hysteria", "hy",
        "juicity", "snell", "anytls", "naive+https", "naive+quic", "mieru", "shadowtls", "brook",
    )
    private val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]{0,20})://")

    /**
     * The most useful explanation for a failed fetch: a body we got (most specific first), else
     * the last HTTP error, else "unreachable".
     */
    fun forFailure(bodies: List<String>, lastHttpCode: Int?): EmptySubscriptionReason {
        val fromBodies = bodies.map { diagnose(it) }.maxByOrNull { rank(it.kind) }
        if (fromBodies != null && (lastHttpCode == null || rank(fromBodies.kind) >= rank(Kind.HTML_PAGE))) return fromBodies
        if (lastHttpCode != null) return EmptySubscriptionReason(Kind.HTTP_ERROR, httpCode = lastHttpCode)
        return fromBodies ?: EmptySubscriptionReason(Kind.UNREACHABLE)
    }

    /** Link-level reasons beat format guesses: they say what exactly is wrong with the servers. */
    private fun rank(k: Kind): Int = when (k) {
        Kind.UNREACHABLE -> 0
        Kind.EMPTY_BODY -> 1
        Kind.HTTP_ERROR -> 2
        Kind.UNSUPPORTED_FORMAT -> 3
        Kind.HTML_PAGE -> 4
        Kind.ALL_FILTERED -> 4
        Kind.XRAY_JSON_NO_SERVERS -> 5
        Kind.ALL_INVALID -> 5
        Kind.UNSUPPORTED_PROTOCOLS -> 6
        Kind.SS_PLUGINS -> 7
        Kind.ALL_PLAINTEXT -> 8
    }

    /** Why [text] (a 2xx body) gives no servers. */
    fun diagnose(text: String): EmptySubscriptionReason {
        val t = text.trim { it.isWhitespace() || it == '﻿' }
        if (t.isEmpty()) return EmptySubscriptionReason(Kind.EMPTY_BODY)
        val head = t.take(2048).lowercase()
        if (head.startsWith("<!doctype html") || head.startsWith("<html") || head.contains("<html") ||
            (head.startsWith("<") && (head.contains("<head") || head.contains("<body")))
        ) return EmptySubscriptionReason(Kind.HTML_PAGE)
        val lines = linkLines(t) ?: return if (XrayJsonImporter.looksLikeJson(t)) diagnoseJson(t)
            else EmptySubscriptionReason(Kind.UNSUPPORTED_FORMAT)

        val counts = LinkedHashMap<Rejection, Int>()
        val schemes = LinkedHashSet<String>()
        for (line in lines) {
            val r = if (VlessUriParser.isSupportedLink(line) || line.startsWith("vless://", ignoreCase = true)) {
                if (VlessUriParser.parse(line) != null) continue
                when (VlessUriParser.unsupportedReason(line)) {
                    XrayConfigBuilder.PLAINTEXT_VLESS_ERROR, XrayConfigBuilder.PLAINTEXT_TROJAN_ERROR -> Rejection.PLAINTEXT
                    VlessUriParser.SS_PLUGIN_ERROR -> Rejection.SS_PLUGIN
                    else -> Rejection.INVALID
                }
            } else {
                schemes += SCHEME.find(line)!!.groupValues[1].lowercase()
                Rejection.UNSUPPORTED_PROTOCOL
            }
            counts[r] = (counts[r] ?: 0) + 1
        }
        if (counts.isEmpty()) return EmptySubscriptionReason(Kind.UNSUPPORTED_FORMAT)
        val kind = when (counts.keys.singleOrNull()) {
            Rejection.PLAINTEXT -> Kind.ALL_PLAINTEXT
            Rejection.SS_PLUGIN -> Kind.SS_PLUGINS
            Rejection.UNSUPPORTED_PROTOCOL -> Kind.UNSUPPORTED_PROTOCOLS
            else -> Kind.ALL_INVALID
        }
        return EmptySubscriptionReason(kind, counts = counts, schemes = schemes.toList())
    }

    /**
     * A JSON body without share links: an Xray-JSON subscription (Remnawave / Marzban for Happ /
     * v2rayNG UAs) whose outbounds were all rejected → per-outbound reasons; otherwise (error JSON,
     * sing-box…) the format is unsupported.
     */
    private fun diagnoseJson(t: String): EmptySubscriptionReason {
        val r = XrayJsonImporter.rejections(t)
        if (r.counts.isEmpty()) return EmptySubscriptionReason(Kind.UNSUPPORTED_FORMAT)
        return EmptySubscriptionReason(Kind.XRAY_JSON_NO_SERVERS, counts = r.counts, schemes = r.protocols)
    }

    /**
     * Proxy share-link lines of [t] (literal, or inside a base64 body); null = no link at all
     * (JSON, YAML, plain text…).
     */
    private fun linkLines(t: String): List<String>? {
        fun links(s: String) = s.lines().map { it.trim() }.filter { isProxyLink(it) }
        links(t).takeIf { it.isNotEmpty() }?.let { return it }
        val decoded = decodeBase64(t) ?: return null
        return links(decoded).takeIf { it.isNotEmpty() }
    }

    private fun isProxyLink(line: String): Boolean {
        if (VlessUriParser.isSupportedLink(line) || line.startsWith("vless://", ignoreCase = true)) return true
        val scheme = SCHEME.find(line)?.groupValues?.get(1)?.lowercase() ?: return false
        return scheme in OTHER_PROXY_SCHEMES
    }

    private fun decodeBase64(text: String): String? {
        val cleaned = text.filterNot { it.isWhitespace() }.replace('-', '+').replace('_', '/').trimEnd('=')
        if (cleaned.isEmpty() || cleaned.length % 4 == 1) return null
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        val bytes = runCatching { java.util.Base64.getDecoder().decode(padded) }.getOrNull() ?: return null
        return String(bytes, Charsets.UTF_8)
    }
}
