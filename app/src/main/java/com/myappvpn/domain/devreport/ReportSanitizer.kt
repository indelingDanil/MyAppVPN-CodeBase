package com.myappvpn.domain.devreport

import java.security.MessageDigest

/**
 * Strips secrets from developer-report text (pure Kotlin, unit-tested).
 *
 * Never let through: UUIDs, passwords, keys (pbk/sid/…), share links, subscription URLs, long
 * tokens, or the hostnames/IPs of VPN servers. Server hosts become a stable short tag
 * ("a1b2…", first hex chars of SHA-256) so two reports can still be compared.
 */
object ReportSanitizer {

    /** Well-known public resolvers / probe targets — safe to show and useful in logs. */
    val SAFE_IPS: Set<String> = setOf(
        "1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4", "9.9.9.9", "149.112.112.112",
        "77.88.8.8", "77.88.8.1", "77.88.8.88", "77.88.8.2", "94.140.14.14", "94.140.15.15",
        "208.67.222.222", "208.67.220.220", "0.0.0.0", "255.255.255.255",
    )

    /** Hosts allowed verbatim inside URLs (DoH resolvers, probe targets). */
    val SAFE_URL_HOSTS: Set<String> = SAFE_IPS + setOf(
        "cloudflare-dns.com", "one.one.one.one", "dns.google", "dns.google.com",
        "common.dot.dns.yandex.net", "safe.dot.dns.yandex.net", "dns.adguard-dns.com",
        "dns.adguard.com", "dns.quad9.net", "api.telegram.org", "www.google.com", "google.com",
        "ya.ru", "www.gstatic.com", "connectivitycheck.gstatic.com", "cp.cloudflare.com",
    )

    private val UUID_RE = Regex("""\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""")
    private val PROXY_LINK_RE = Regex(
        """\b(?:vless|vmess|trojan|ss|ssr|hysteria2|hysteria|hy2|tuic|wireguard|wg|openflux|sub)://\S+""",
        RegexOption.IGNORE_CASE
    )
    private val HTTP_URL_RE = Regex("""\b(https?|wss?)://([^\s/?#"'<>]+)([^\s"'<>]*)""", RegexOption.IGNORE_CASE)
    private val URL_CREDS_RE = Regex("""(://)[^\s/:@]+:[^\s/@]+@""")
    private val KEY_VALUE_RE = Regex(
        """(?i)("?\b(?:pbk|sid|spx|password|passwd|pass|pwd|uuid|id|key|token|secret|auth|obfs-password|publickey|public_key|shortid|short_id|privatekey|private_key|user|username)\b"?)(\s*[=:]\s*)("?)([^\s&",;}\]]+)"""
    )
    private val LONG_TOKEN_RE = Regex("""[A-Za-z0-9+/_\-]{32,}={0,2}""")
    private val IPV4_RE = Regex("""(?<![\d.])(\d{1,3}(?:\.\d{1,3}){3})(?![\d.])""")
    private val IPV6_RE = Regex("""(?<![0-9A-Za-z:])(?=[0-9a-fA-F:]*[a-fA-F:]{2})(?:[0-9a-fA-F]{0,4}:){3,7}[0-9a-fA-F]{1,4}(?![0-9A-Za-z:])""")

    /** "a1b2…" — first 4 hex chars of SHA-256 of the lowercase host. */
    fun maskHost(host: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(host.trim().lowercase().toByteArray())
        return d.take(2).joinToString("") { "%02x".format(it) } + "…"
    }

    /** "IP a1b2…" / "domain a1b2…". */
    fun describeHost(host: String): String {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        val isIp = IPV4_RE.matches(h) || h.contains(':')
        return (if (isIp) "IP " else "domain ") + maskHost(h)
    }

    fun isPrivateOrLocalIpv4(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 || p[0] == 127 || (p[0] == 172 && p[1] in 16..31) ||
            (p[0] == 192 && p[1] == 168) || (p[0] == 169 && p[1] == 254) || (p[0] == 100 && p[1] in 64..127)
    }

    /**
     * @param text raw text (log lines etc.)
     * @param knownHosts server hostnames/IPs (replaced by their tag wherever they appear)
     * @param knownSecrets exact secret strings (uuid, passwords, keys, tokens, session creds) → "***"
     */
    fun sanitize(text: String, knownHosts: Collection<String> = emptyList(), knownSecrets: Collection<String> = emptyList()): String {
        var out = text
        // 1. Exact secrets, longest first (a key may be a substring of a link carrying it).
        knownSecrets.asSequence().map { it.trim() }.filter { it.length >= 4 }.distinct()
            .sortedByDescending { it.length }
            .forEach { out = out.replace(it, "***") }
        // 2. Proxy share links / credentials in URLs.
        out = PROXY_LINK_RE.replace(out) { m -> m.value.substringBefore("://") + "://<link>" }
        out = URL_CREDS_RE.replace(out, "$1***@")
        // 3. http(s)/ws URLs: keep safe hosts, otherwise only scheme + host tag (no path/query —
        //    subscription URLs and DoH paths may carry tokens).
        out = HTTP_URL_RE.replace(out) { m ->
            val scheme = m.groupValues[1]
            val hostPort = m.groupValues[2]
            val path = m.groupValues[3]
            val host = hostPort.substringBeforeLast(':').takeIf { hostPort.count { it == ':' } == 1 } ?: hostPort
            if (host.lowercase() in SAFE_URL_HOSTS) {
                val safePath = if (path.isEmpty() || path == "/" || path == "/dns-query" ||
                    path.startsWith("/cdn-cgi/trace") || path == "/generate_204") path else "/…"
                "$scheme://$hostPort$safePath"
            } else {
                "$scheme://<${maskHost(host)}>" + if (path.isEmpty()) "" else "/…"
            }
        }
        // 4. key=value / "key":"value" secrets.
        out = KEY_VALUE_RE.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + m.groupValues[3] + "***" }
        // 5. UUIDs and long opaque tokens (base64/hex keys).
        out = UUID_RE.replace(out, "<uuid>")
        out = LONG_TOKEN_RE.replace(out, "<redacted>")
        // 6. Known server hosts (exact, case-insensitive), longest first.
        knownHosts.asSequence().map { it.trim().removePrefix("[").removeSuffix("]") }
            .filter { it.length >= 3 }.distinct().sortedByDescending { it.length }
            .forEach { h -> out = out.replace(h, "<${maskHost(h)}>", ignoreCase = true) }
        // 7. Any other public IPv4/IPv6 (destinations in logs are mostly the server itself).
        out = IPV4_RE.replace(out) { m ->
            val ip = m.groupValues[1]
            val valid = ip.split('.').all { (it.toIntOrNull() ?: 999) <= 255 }
            if (!valid || ip in SAFE_IPS || isPrivateOrLocalIpv4(ip)) ip else "<${maskHost(ip)}>"
        }
        out = IPV6_RE.replace(out) { m ->
            val ip = m.value
            val lower = ip.lowercase()
            if (lower.startsWith("fdfe:dcba:9876:") || lower.startsWith("fe80:")) ip else "<${maskHost(ip)}>"
        }
        return out
    }
}
