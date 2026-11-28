package com.myappvpn.service

/**
 * Decides whether one Xray log line is evidence that the PINNED (or only) proxy outbound is
 * failing — the watchdog's `xrayErrors` counter ([XrayManager.errorRate]).
 *
 * Checked against Xray-core 26.11.9, run at `loglevel: warning`. Line shape:
 * `2026/11/28 12:00:02.123456 [Error] [1234567] app/dns: failed to … > inner error`
 * (the `[session id]` is optional; the component is the Go package that logged it).
 *
 * Error lines do NOT carry the outbound tag (only the session id), except the burst
 * observatory's `error ping <url> with <tag>: <err>`. So:
 *  - observatory lines count only when they name [pinnedTag] (other members' probes and
 *    "network is down" are not about the pinned route);
 *  - proxy-outbound lines (vless/vmess/trojan/shadowsocks/hysteria/… "failed to find an
 *    available destination", "pre-connect failed", "failed to process outbound traffic > …"
 *    if the log level is ever raised) count;
 *  - transport/internet dial / TLS / REALITY failures count, but not its DNS lookups
 *    ("failed to resolve ip", SRV) and not finalmask per-packet drops;
 *  - everything else is noise for this purpose: app/dns (DoH timeouts through the proxy —
 *    seen on free servers for every lookup while TCP traffic works), app/dispatcher
 *    ("failed to pick route", sniffing), app/router, proxy/freedom (finalRules blackholing),
 *    proxy/dns, inbound-side lines.
 *
 * Transport/outbound lines still may come from another balancer member (observatory probes
 * dial it too), so the watchdog treats a high count as a reason to probe NOW, never as a
 * verdict on its own — see MyVpnService's watchdog.
 */
object XrayRouteErrorClassifier {

    // "[Warning] " / "[Error] ", optional "[12345] " session id, then "component: message".
    private val LINE = Regex("""\[(Warning|Error|Info)]\s+(?:\[\d+]\s+)?([A-Za-z0-9_./-]+):\s?(.*)""")
    private val OBSERVATORY_PING = Regex("""error ping \S+ with ([^\s:]+):""")

    private val OUTBOUND_PROXIES = listOf(
        "proxy/vless/outbound", "proxy/vmess/outbound", "proxy/trojan", "proxy/shadowsocks",
        "proxy/shadowsocks_2022", "proxy/hysteria", "proxy/wireguard",
    )
    private val TRANSPORT_FAIL_HINTS = listOf(
        "failed to dial", "dial tcp", "dial udp", "handshake", "reality", "tls:", "x509",
        "connection refused", "connection reset", "i/o timeout", "unreachable", "no route to host",
    )
    private val TRANSPORT_DNS_HINTS = listOf("failed to resolve ip", "lookup srv")

    /** True if [line] counts against the pinned route. [pinnedTag] is e.g. "proxy-3", null in single-server mode. */
    fun countsAgainstPinned(line: String, pinnedTag: String?): Boolean {
        val m = LINE.find(line) ?: return false
        val component = m.groupValues[2]
        val message = m.groupValues[3]
        val lower = message.lowercase()
        return when {
            component.startsWith("app/observatory") -> {
                val tag = OBSERVATORY_PING.find(message)?.groupValues?.get(1)
                tag != null && tag == pinnedTag
            }
            component == "app/proxyman/outbound" ->
                // "failed to process outbound traffic > proxy/vless/outbound: …" (Info level)
                OUTBOUND_PROXIES.any { lower.contains("> $it:") }
            OUTBOUND_PROXIES.any { component == it || component.startsWith("$it/") } -> true
            component.startsWith("transport/internet") -> {
                !component.startsWith("transport/internet/finalmask") &&
                    TRANSPORT_DNS_HINTS.none { lower.contains(it) } &&
                    TRANSPORT_FAIL_HINTS.any { lower.contains(it) }
            }
            else -> false
        }
    }
}
