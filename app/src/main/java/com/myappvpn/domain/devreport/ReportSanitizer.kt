package com.myappvpn.domain.devreport

import java.security.MessageDigest

/**
 * Strips secrets from developer-report text (pure Kotlin, unit-tested).
 *
 * Never let through: UUIDs, passwords, keys (pbk/sid/…), share links, subscription URLs, long
 * tokens, the hostnames/IPs of VPN servers, or the domains / public IPs the user connects to.
 * They become a stable short tag ("a1b2…", first hex chars of SHA-256) so two reports can still
 * be compared.
 */
object ReportSanitizer {

    /** Well-known public resolvers / probe targets — safe to show and useful in logs. */
    val SAFE_IPS: Set<String> = setOf(
        "1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4", "9.9.9.9", "149.112.112.112",
        "77.88.8.8", "77.88.8.1", "77.88.8.88", "77.88.8.2", "94.140.14.14", "94.140.15.15",
        "208.67.222.222", "208.67.220.220", "0.0.0.0", "255.255.255.255",
    )

    /** IPv6 twins of [SAFE_IPS] (Cloudflare, Google, Quad9, Yandex, AdGuard, OpenDNS). */
    val SAFE_IPV6: Set<String> = setOf(
        "2606:4700:4700::1111", "2606:4700:4700::1001", "2001:4860:4860::8888", "2001:4860:4860::8844",
        "2620:fe::fe", "2620:fe::9", "2a02:6b8::feed:0ff", "2a02:6b8:0:1::feed:0ff",
        "2a10:50c0::ad1:ff", "2a10:50c0::ad2:ff", "2620:119:35::35", "2620:119:53::53",
    )

    /**
     * Shared public DoH / DoT resolver names: they say nothing about the user. A name that is NOT
     * here may be a personal resolver (self-hosted, or a provider profile — [PROFILE_DNS_SUFFIXES]).
     */
    val PUBLIC_DNS_HOSTS: Set<String> = setOf(
        "cloudflare-dns.com", "one.one.one.one", "1dot1dot1dot1.cloudflare-dns.com",
        "security.cloudflare-dns.com", "family.cloudflare-dns.com",
        "dns.google", "dns.google.com",
        "common.dot.dns.yandex.net", "safe.dot.dns.yandex.net", "family.dot.dns.yandex.net",
        "dns.adguard-dns.com", "unfiltered.adguard-dns.com", "family.adguard-dns.com", "dns.adguard.com",
        "dns-unfiltered.adguard.com", "dns-family.adguard.com",
        "dns.quad9.net", "dns9.quad9.net", "dns10.quad9.net", "dns11.quad9.net",
        "dns.comss.one", "router.comss.one", "dns.nextdns.io", "dns.mullvad.net", "adblock.dns.mullvad.net",
        "base.dns.mullvad.net", "dns.opendns.com", "doh.opendns.com", "freedns.controld.com",
        "doh.dns.sb", "dot.sb", "dns.alidns.com", "dns.pub", "doh.pub", "dot.pub", "dns0.eu", "xbox-dns.ru",
        "dns.malw.link", "localhost",
    )

    /** Providers that put the account / profile ID in the leftmost label ("abc123.dns.nextdns.io"). */
    val PROFILE_DNS_SUFFIXES: List<String> = listOf(
        "dns.nextdns.io", "dns1.nextdns.io", "dns2.nextdns.io", "d.adguard-dns.com", "dns.controld.com",
        "cloudflare-gateway.com",
    )

    /** Hosts allowed verbatim inside URLs (DoH resolvers, probe targets). */
    val SAFE_URL_HOSTS: Set<String> = SAFE_IPS + PUBLIC_DNS_HOSTS + setOf(
        "api.telegram.org", "www.google.com", "google.com",
        "ya.ru", "www.gstatic.com", "connectivitycheck.gstatic.com", "cp.cloudflare.com",
    )

    /**
     * Domains left readable in log text: our probe targets, DoH resolvers and the geo / list
     * mirrors. Any other domain in a log line may be a site the user visited — Xray 26 logs at
     * "warning" e.g. "domain X will use the first DNS", "failed to retrieve response for X",
     * "failed to pick route for tcp:X:443", "target blocked by a finalrule: tcp:X:443" — so it
     * becomes a tag.
     */
    val SAFE_DOMAINS: Set<String> = SAFE_URL_HOSTS + setOf(
        "www.cloudflare.com", "cloudflare.com", "t.me", "telegram.org", "yandex.ru", "www.yandex.ru",
        "github.com", "raw.githubusercontent.com", "cdn.jsdelivr.net", "fastly.jsdelivr.net",
        "testingcf.jsdelivr.net",
    )

    /** AppPathProbe.freshName: "c-<12 [a-z0-9]>.google.com" / ".microsoft.com" (random, uncached). */
    private val FRESH_PROBE_RE = Regex("""c-[a-z0-9]{12}\.(?:google|microsoft)\.com""")

    /** "geosite.dat", "config.json"… — file names, not domains (none of these is a real TLD). */
    private val NOT_TLDS = setOf(
        "dat", "json", "kt", "java", "txt", "log", "mmdb", "srs", "db", "xml", "yaml", "yml", "toml",
        "conf", "apk", "bin", "tmp", "pem", "go", "proto", "cfg", "ini", "htm", "js", "css",
    )

    /** First labels of Java/Android package and class names ("java.net.SocketTimeoutException"). */
    private val CODE_ROOTS = setOf(
        "com", "org", "java", "javax", "kotlin", "kotlinx", "android", "androidx", "dalvik", "libcore", "sun",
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

    /**
     * IPv6 candidates, validated by [parseIpv6]: 2–7 "group:" runs plus an optional last group,
     * so the full 8-group form, "a::b" and "a:b::" all match. May start right after "tcp:" /
     * "udp:" (a colon after a word), never inside a word or after a dot.
     */
    private val IPV6_CANDIDATE_RE =
        Regex("""(?<![0-9A-Za-z.])(?:[0-9A-Fa-f]{0,4}:){2,7}[0-9A-Fa-f]{0,4}(?![0-9A-Za-z:])""")

    private const val LABEL = """[\p{L}\d_](?:[\p{L}\d_-]{0,61}[\p{L}\d_])?"""

    /** Host names: ≥ 2 labels and an alphabetic (or punycode) TLD, not part of a longer token. */
    private val DOMAIN_RE =
        Regex("""(?<![\p{L}\d_.\-])((?:$LABEL\.)+(?:\p{L}{2,63}|xn--[A-Za-z\d-]{1,59}))(?![\p{L}\d_\-])(?!\.[\p{L}\d_\-])""")

    /** "SocketTimeoutException", "OpError": a lowercase→uppercase hump = a code identifier. */
    private val CAMEL_RE = Regex("""\p{Ll}\p{Lu}""")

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
     * Strict IPv6 text parser (no IPv4 tail, no zone): the 8 groups, or null if [s] is not an IPv6
     * address. At most one "::" (standing for ≥ 1 zero group); without it exactly 8 groups.
     */
    fun parseIpv6(s: String): IntArray? {
        if (s.length !in 2..39) return null
        val dbl = s.indexOf("::")
        if (dbl >= 0 && s.indexOf("::", dbl + 1) >= 0) return null
        fun groups(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            return part.split(':').map { g ->
                if (g.length !in 1..4 || !g.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                g.toInt(16)
            }
        }
        if (dbl < 0) return groups(s)?.takeIf { it.size == 8 }?.toIntArray()
        val head = groups(s.substring(0, dbl)) ?: return null
        val tail = groups(s.substring(dbl + 2)) ?: return null
        if (head.size + tail.size > 7) return null
        return (head + List(8 - head.size - tail.size) { 0 } + tail).toIntArray()
    }

    private val SAFE_IPV6_KEYS: Set<String> by lazy { SAFE_IPV6.mapNotNull { parseIpv6(it)?.joinToString(":") }.toSet() }

    /**
     * IPv6 that identifies nobody: unspecified, loopback, ULA fc00::/7 (incl. our TUN
     * fdfe:dcba:9876::/64), link-local fe80::/10, multicast, or a [SAFE_IPV6] resolver.
     */
    fun isReadableIpv6(g: IntArray): Boolean =
        g.all { it == 0 } ||
            ((0 until 7).all { g[it] == 0 } && g[7] == 1) ||
            (g[0] and 0xfe00) == 0xfc00 ||
            (g[0] and 0xffc0) == 0xfe80 ||
            (g[0] and 0xff00) == 0xff00 ||
            g.joinToString(":") in SAFE_IPV6_KEYS

    /**
     * One IP for the report: private / local / well-known resolvers as-is; any other address (a
     * home router's global IPv6, the ISP's resolver…) or a non-IP → "<a1b2…>".
     */
    fun maskIp(ip: String): String {
        val a = ip.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        if (IPV4_RE.matches(a)) {
            val valid = a.split('.').all { (it.toIntOrNull() ?: 999) <= 255 }
            return if (valid && (a in SAFE_IPS || isPrivateOrLocalIpv4(a))) a else "<${maskHost(a)}>"
        }
        val g = parseIpv6(a)
        return if (g != null && isReadableIpv6(g)) a else "<${maskHost(a)}>"
    }

    /**
     * A resolver host name (Private DNS, DoT / DoH): shared public names as-is, a provider profile
     * keeps only the provider ("*.dns.nextdns.io"), anything else (self-hosted…) → "domain a1b2…".
     */
    fun describeDnsHostname(host: String): String {
        val h = host.trim().trimEnd('.').lowercase()
        if (h.isEmpty()) return host
        if (IPV4_RE.matches(h) || h.contains(':')) return maskIp(h)
        if (h in PUBLIC_DNS_HOSTS) return h
        PROFILE_DNS_SUFFIXES.firstOrNull { h.endsWith(".$it") }?.let { return "*.$it" }
        return describeHost(h)
    }

    private fun isSafeDomain(domain: String): Boolean {
        val lower = domain.lowercase()
        val tld = domain.substringAfterLast('.')
        return lower in SAFE_DOMAINS ||
            FRESH_PROBE_RE.matches(lower) ||
            tld.lowercase() in NOT_TLDS ||
            CAMEL_RE.containsMatchIn(tld) ||
            lower.substringBefore('.') in CODE_ROOTS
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
        // 7. Any other public IPv4/IPv6 (destinations, the user's own address).
        out = IPV4_RE.replace(out) { m ->
            val ip = m.groupValues[1]
            val valid = ip.split('.').all { (it.toIntOrNull() ?: 999) <= 255 }
            if (!valid || ip in SAFE_IPS || isPrivateOrLocalIpv4(ip)) ip else "<${maskHost(ip)}>"
        }
        out = IPV6_CANDIDATE_RE.replace(out) { m ->
            val g = parseIpv6(m.value)
            if (g == null || isReadableIpv6(g)) m.value else "<${maskHost(m.value)}>"
        }
        // 8. Any other domain name: sites the user opens show up in Xray's DNS / routing lines.
        out = DOMAIN_RE.replace(out) { m ->
            val d = m.groupValues[1]
            if (isSafeDomain(d)) d else "<${maskHost(d)}>"
        }
        return out
    }
}
